package dev.mcoo.irisaddon.vector;

import com.google.gson.Gson;
import com.moulberry.flashback.Flashback;
import dev.mcoo.irisaddon.EditorOptics;
import dev.mcoo.irisaddon.IrisAddonConfig;
import dev.mcoo.irisaddon.VolumetricBeam;
import imgui.moulberry90.ImGui;
import imgui.moulberry90.flag.ImGuiCond;
import imgui.moulberry90.type.ImBoolean;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import ml.mypals.vectorthree.core.light.Light;
import net.fabricmc.loader.api.FabricLoader;
import org.joml.Vector3f;
import org.slf4j.LoggerFactory;

/** Runs on the render thread. Never modifies the project's tracks or parent transforms. */
public final class EditorLights {
    private static final String ID = "clair_vector_lighting";
    private static final String TITLE = "Clair 光线追踪";
    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("clair_vector_lighting.json");
    private static final ImBoolean visible = new ImBoolean();
    private static final Gson GSON = new Gson();
    private static Settings settings = load();
    private static boolean focus, dirty;

    private static final class Settings {
        boolean enabled;
        boolean reflections = true;
        boolean refraction = true;
        float indirect = .35f;
        int bounces = 6;
        float softness = .35f;
        float scatter = 1f;
        float gain = .5f;
        float spread = 1f;
        int preview = 2;
        int export = 4;
    }

    private static Settings load() {
        try {
            if (Files.exists(FILE)) {
                Settings s = GSON.fromJson(Files.readString(FILE), Settings.class);
                if (s != null && Float.isFinite(s.softness + s.scatter + s.gain + s.spread + s.indirect)) {
                    s.softness = Math.clamp(s.softness, 0f, 1f);
                    s.scatter = Math.clamp(s.scatter, 0f, 2f);
                    s.gain = Math.clamp(s.gain, 0f, 2f);
                    s.spread = Math.clamp(s.spread, 0f, 1f);
                    s.indirect = Math.clamp(s.indirect, 0f, 1f);
                    s.bounces = Math.clamp(s.bounces, 1, 12);
                    s.preview = Math.clamp(s.preview, 1, 4);
                    s.export = Math.clamp(s.export, 1, 8);
                    return s;
                }
            }
        } catch (IOException | RuntimeException e) {
            LoggerFactory.getLogger(ID).warn("Cannot load editor lighting", e);
        }
        return new Settings();
    }

    private static void save() {
        if (!dirty) return;
        dirty = false;
        try {
            Files.writeString(FILE, GSON.toJson(settings));
        } catch (IOException e) {
            LoggerFactory.getLogger(ID).warn("Cannot save editor lighting", e);
        }
    }

    private static boolean active() {
        return settings.enabled && EditorShaders.compatible() && Flashback.isInReplay() && Flashback.getReplayServer() != null;
    }

    private static boolean water, clip, early, rendered;

    public static boolean capturing() { return early; }
    public static boolean skipDuplicate() {
        if (!rendered || early) return false;
        rendered = false;
        return true;
    }

    // One Mcoo's linear shutter closes before Vector3 normally draws the lights.
    // Draw them once now, retaining Vector3's normal timing on all other frames.
    public static void capture() {
        rendered = false;
        if (!active() || !ml.mypals.vectorthree.mc.light.LightRenderer.hasLights()) return;
        var renderer = net.minecraft.client.Minecraft.getInstance().gameRenderer;
        var camera = renderer.gameRenderState().levelRenderState.cameraRenderState;
        if (camera == null || !renderer.mainCamera().isInitialized()) return;
        early = true;
        try {
            ml.mypals.vectorthree.mc.vfx.ScreenVFXRenderer.captureDepth(
                    dev.mcoo.irisaddon.IrisPipelineAccess.projection(), camera.projectionMatrix);
            if (!ml.mypals.vectorthree.mc.vfx.effects.DepthOfFieldEffect.hasCapturedDepth()) return;
            ml.mypals.vectorthree.mc.light.LightRenderer.render(renderer.mainRenderTarget(), null);
            rendered = true;
        } finally {
            early = false;
            ml.mypals.vectorthree.mc.vfx.effects.DepthOfFieldEffect.endFrame();
        }
    }

    public static void prepare() {
        boolean needed = active() && settings.refraction && IrisAddonConfig.beamEnabled()
                && dev.mcoo.irisaddon.IrisCompat.shadersActive();
        if (needed != water) {
            water = needed;
            ml.mypals.vectorthree.mc.light.VoxelWorld.clear();
        }
        clip = false;
    }

    public static boolean waterPalette() { return water; }

    public static void select(Light light) {
        clip = water && light != null && EditorOptics.replacesTransmission(light);
    }

    public static float clipTransmission() { return clip ? 1 : 0; }

    public static float samples() {
        return !active() ? 0 : Flashback.isExporting() ? settings.export : settings.preview;
    }

    public static float spread() { return active() ? settings.spread : 0; }

    public static Light adjust(Light l) {
        if (!active() || l.type() != Light.Type.SPOT) return l;
        // Preserve the outer cone and animate the original inner cone in slope space.
        float inner = (float)Math.toDegrees(Math.atan(Math.tan(Math.toRadians(l.innerAngle()))
                * (1 - settings.softness)));
        return new Light(l.position(), l.red(), l.green(), l.blue(), l.intensity(), l.radius(),
                Math.min(2f, l.volume() * settings.scatter), l.shadow(), l.type(), l.direction(),
                l.areaWidth(), l.areaHeight(), inner, l.outerAngle(), l.areaReach(), l.parent());
    }

    public static List<EditorOptics.Emitter> emitters(Supplier<List<Light>> lights) {
        if (!active() || !IrisAddonConfig.beamEnabled()) return List.of();
        float reflection = settings.reflections ? settings.gain : 0f;
        if (reflection == 0 && !settings.refraction && settings.indirect == 0) return List.of();
        var result = new ArrayList<EditorOptics.Emitter>();
        var active = lights.get();
        int quality = (int)samples();
        int budget = Math.min(1024, 128 * (quality + 1));
        for (Light l : active) {
            var p = l.position();
            var d = l.direction();
            boolean spot = l.type() == Light.Type.SPOT;
            boolean area = l.type() == Light.Type.AREA;
            float edge = spot ? (float)(Math.tan(Math.toRadians(l.innerAngle())) /
                    Math.tan(Math.toRadians(l.outerAngle()))) : 0;
            float reach = area ? l.areaReach() : l.radius();
            float tangent = area ? l.radius()/reach : spot ? (float)Math.tan(Math.toRadians(l.outerAngle())) : 2f;
            if (!Float.isFinite(edge + tangent + reach + l.intensity()) || reach <= 0) continue;
            var beam = new VolumetricBeam(p.x, p.y, p.z, new Vector3f((float)d.x, (float)d.y, (float)d.z),
                    reach, (float)Math.toDegrees(2 * Math.atan(tangent)), 0,
                    l.red(), l.green(), l.blue(), l.intensity(), null);
            boolean bend = settings.refraction && l.shadow() > .001f && IrisAddonConfig.beamSurfaceLightEnabled();
            int rays = Math.min(budget, 3072 / Math.max(1, Math.min(8, active.size())));
            result.add(new EditorOptics.Emitter(l, beam, EditorOptics.Kind.valueOf(l.type().name()),
                    Math.clamp(edge, 0f, .999f), area ? l.areaWidth() : 0, area ? l.areaHeight() : 0,
                    l.volume(), reflection, bend, settings.indirect, rays, settings.bounces));
            if (result.size() == 8) break;
        }
        return result;
    }

    private static void open(boolean show) {
        var config = Flashback.getConfig();
        if (show) config.internal.openedWindows.add(ID);
        else config.internal.openedWindows.remove(ID);
        focus = show;
        config.delayedSaveToDefaultFolder();
    }

    public static void menu() {
        boolean shown = Flashback.getConfig().internal.openedWindows.contains(ID);
        if (ImGui.menuItem(TITLE, "", shown)) open(!shown);
    }

    private static float slider(String name, float value, float max) {
        float[] a = {value};
        dirty |= ImGui.sliderFloat(name, a, 0f, max, "%.2f");
        return Math.clamp(a[0], 0f, max);
    }

    private static int count(String name, int value, int max) {
        int[] a = {value};
        dirty |= ImGui.sliderInt(name, a, 1, max);
        return Math.clamp(a[0], 1, max);
    }

    public static void draw() {
        if (Flashback.isExporting() || Flashback.getReplayServer() == null
                || !Flashback.getConfig().internal.openedWindows.contains(ID)) return;
        float em = ImGui.getFontSize();
        ImGui.setNextWindowSize(26 * em, 30 * em, ImGuiCond.FirstUseEver);
        if (focus) { ImGui.setNextWindowFocus(); focus = false; }
        visible.set(true);
        boolean expanded = ImGui.begin(TITLE + "###" + ID, visible);
        try {
            if (!expanded) return;
            if (!EditorShaders.compatible()) {
                ImGui.textWrapped("着色器接口不匹配，已恢复原生灯光。请检查资源包后重启游戏。");
                return;
            }
            Settings s = settings;
            if (ImGui.checkbox("接管 Vector3 灯光渲染", s.enabled)) { s.enabled = !s.enabled; dirty = true; }
            if (!s.enabled) { ImGui.text("使用 Vector3 原生灯光"); return; }
            ImGui.separator();
            ImGui.text("聚光灯");
            s.softness = slider("边缘柔化", s.softness, 1);
            s.scatter = slider("散射倍率", s.scatter, 2);
            ImGui.separator();
            ImGui.text("三种灯光的次级光路");
            if (ImGui.checkbox("镜面反射", s.reflections)) { s.reflections = !s.reflections; dirty = true; }
            if (s.reflections) {
                s.gain = slider("反射增益", s.gain, 2);

            }
            ImGui.separator();
            if (ImGui.checkbox("折射与全反射", s.refraction)) { s.refraction = !s.refraction; dirty = true; }
            s.bounces = count("光路深度", s.bounces, 12);
            s.indirect = slider("漫反射间接光", s.indirect, 1);
            ImGui.textWrapped("次级光需 Iris 光影和 Clair 光束，限前 8 盏灯。折射需开启灯光阴影与表面光。");
            ImGui.separator();
            ImGui.text("阴影与采样");
            s.spread = slider("阴影柔度", s.spread, 1);
            s.preview = count("预览采样", s.preview, 4);
            s.export = count("导出采样", s.export, 8);
            if (ImGui.button("恢复默认值")) { settings = new Settings(); dirty = true; }
        } finally {
            ImGui.end();
            if (!visible.get()) open(false);
            if (!visible.get() || !ImGui.isAnyItemActive()) save();
        }
    }

    private EditorLights() {}
}
