package dev.mcoo.irisaddon.vector;

import com.google.gson.Gson;
import com.moulberry.flashback.Flashback;
import dev.mcoo.irisaddon.BeamBrightness;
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
import com.mojang.blaze3d.opengl.GlBuffer;
import ml.mypals.vectorthree.mc.light.VoxelWorld;
import net.minecraft.client.Minecraft;
import ml.mypals.vectorthree.core.light.Light;
import net.fabricmc.loader.api.FabricLoader;
import org.joml.Vector3f;
import net.minecraft.world.phys.Vec3;
import ml.mypals.vectorthree.core.light.VoxelLayout;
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
        boolean dispersion = true;
        float indirect = .35f;
        int bounces = 6;
        float softness = .35f;
        float scatter = 1f;
        // Older files inherit both global values until a slider is edited.
        BeamBrightness brightness;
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
        return settings.enabled && Flashback.isInReplay() && Flashback.getReplayServer() != null;
    }

    private static boolean water, plants;

    // Anchor the voxel cache at the lights, retaining offscreen emitters during a pan.
    private static Vec3 shadowCenter(Vec3 eye, List<Light> lights) {
        if (!active() || lights.isEmpty()) return eye;
        Vec3 low = lights.getFirst().position(), high = low;
        Vec3 focus = Vec3.ZERO;
        for (Light l : lights) {
            Vec3 p = l.position();
            low = new Vec3(Math.min(low.x,p.x),Math.min(low.y,p.y),Math.min(low.z,p.z));
            high = new Vec3(Math.max(high.x,p.x),Math.max(high.y,p.y),Math.max(high.z,p.z));
            if (l.type() != Light.Type.POINT) {
                double reach = l.type() == Light.Type.AREA ? l.areaReach() : l.radius();
                p = p.add(l.direction().scale(reach * 0.5));
            }
            focus = focus.add(p);
        }
        focus = focus.scale(1.0 / lights.size());
        return new Vec3(anchor(eye.x, focus.x, low.x, high.x, VoxelLayout.GX),
                anchor(eye.y, focus.y, low.y, high.y, VoxelLayout.GY),
                anchor(eye.z, focus.z, low.z, high.z, VoxelLayout.GZ));
    }

    private static double anchor(double eye, double focus, double low, double high, int sections) {
        // Allow for section rounding and the edges of a 64-block emitter.
        double margin = sections * 8 - 48;
        if (high - low > margin * 2) return eye;
        return Math.clamp(focus, high - margin, low + margin);
    }

    public static void prepare(boolean enabled) {
        boolean needed = enabled && settings.refraction;
        if (needed != water || enabled != plants) {
            plants = enabled;
            water = needed;
            VoxelWorld.clear();
        }
    }

    public static boolean plantPalette() { return plants; }
    public static boolean waterPalette() { return water; }

    private static EditorOptics.Grid grid(List<Light> lights) {
        var mc = Minecraft.getInstance();
        var camera = mc.gameRenderer.mainCamera();
        if (!VoxelWorld.update(mc.level, shadowCenter(camera.position(), lights), lights,
                camera.isDetached() ? null : camera.entity())) return null;
        return new EditorOptics.Grid(VoxelWorld.minX(),VoxelWorld.minY(),VoxelWorld.minZ(),
                VoxelLayout.GX,VoxelLayout.GY,VoxelLayout.GZ,
                IrisAddonConfig.beamEntityOcclusionEnabled() ? VoxelWorld.boxCount() : 0,
                new int[]{((GlBuffer)VoxelWorld.tags()).handle(), ((GlBuffer)VoxelWorld.bits()).handle(),
                        ((GlBuffer)VoxelWorld.pages()).handle(), ((GlBuffer)VoxelWorld.shapes()).handle(),
                        ((GlBuffer)VoxelWorld.boxes()).handle()});
    }

    // Both primary and secondary rays must see the exact same sub-frame time.
    public static float replaySeconds() {
        var job = Flashback.EXPORT_JOB;
        double tick = Flashback.isExporting() && job != null
                ? job.getSettings().startTick() + job.getCurrentTickDouble()
                : Flashback.getReplayServer().getPartialReplayTick();
        return (float)(tick / 20.0);
    }

    public static float samples() {
        return !active() ? 0 : Flashback.isExporting() ? settings.export : settings.preview;
    }

    private static Light adjust(Light l) {
        if (l.type() != Light.Type.SPOT) return l;
        // Preserve the outer cone and animate the original inner cone in slope space.
        float inner = (float)Math.toDegrees(Math.atan(Math.tan(Math.toRadians(l.innerAngle()))
                * (1 - settings.softness)));
        return new Light(l.position(), l.red(), l.green(), l.blue(), l.intensity(), l.radius(),
                Math.min(2f, l.volume() * settings.scatter), l.shadow(), l.type(), l.direction(),
                l.areaWidth(), l.areaHeight(), inner, l.outerAngle(), l.areaReach(), l.parent());
    }

    public static BeamBrightness brightness() {
        return settings.brightness == null ? BeamBrightness.current() : settings.brightness;
    }

    public static EditorOptics.Frame emitters(Supplier<List<Light>> lights) {
        if (!active() || !IrisAddonConfig.beamEnabled()) return EditorOptics.EMPTY;
        float seconds = replaySeconds();
        float reflection = settings.reflections ? settings.gain : 0f;
        var result = new ArrayList<EditorOptics.Emitter>();
        var active = lights.get();
        if (active.isEmpty()) return new EditorOptics.Frame(List.of(), null, seconds);
        int quality = (int)samples();
        int budget = Math.min(1024, 128 * (quality + 1));
        var occluded = active.stream().filter(l -> l.shadow() > 0).toList();
        if (!occluded.isEmpty()) prepare(true);
        var world = occluded.isEmpty() ? null : grid(occluded);
        if (!occluded.isEmpty() && world == null) return EditorOptics.EMPTY;
        BeamBrightness brightness = brightness();
        for (var requested : active) {
            Light l = adjust(requested);
            var p = l.position();
            var d = l.direction().lengthSqr() < 1e-10 ? new Vec3(0,-1,0) : l.direction().normalize();
            boolean spot = l.type() == Light.Type.SPOT;
            boolean area = l.type() == Light.Type.AREA;
            float edge = spot ? (float)(Math.tan(Math.toRadians(l.innerAngle())) /
                    Math.tan(Math.toRadians(l.outerAngle()))) : 0;
            float reach = area ? l.areaReach() : l.radius();
            float tangent = area ? l.radius()/reach : spot ? (float)Math.tan(Math.toRadians(l.outerAngle())) : 1f;
            if (!Float.isFinite(edge + tangent + reach + l.intensity()) || reach <= 0) continue;
            var right = d.cross(new Vec3(0,1,0));
            Vector3f side = right.lengthSqr() < 1e-6 ? new Vector3f(1,0,0)
                    : new Vector3f((float)right.x,(float)right.y,(float)right.z).normalize();
            var beam = new VolumetricBeam(p.x, p.y, p.z, new Vector3f((float)d.x, (float)d.y, (float)d.z),
                    reach, (float)Math.toDegrees(2 * Math.atan(tangent)), 0,
                    l.red(), l.green(), l.blue(), l.intensity(), null, -1, false, null,
                    0, reach, 0, 1, area ? side : null, null, false);
            boolean bend = settings.refraction && l.shadow() > .001f && IrisAddonConfig.beamSurfaceLightEnabled();
            int rays = Math.min(budget, 3072 / Math.max(1, Math.min(8, active.size())));
            float height = area && bend ? WaterPlane.drop(net.minecraft.client.Minecraft.getInstance().level, l) : 0;
            if (result.size() >= 8) rays = 0;
            result.add(new EditorOptics.Emitter(beam, EditorOptics.Kind.valueOf(l.type().name()),
                    Math.clamp(edge, 0f, .999f), area ? l.areaWidth() : 0, area ? l.areaHeight() : 0,
                    l.volume(), reflection, bend, bend && settings.dispersion, settings.indirect, rays, settings.bounces, height,
                    l.shadow(),settings.spread,quality,true,brightness));
        }
        return new EditorOptics.Frame(result, world, seconds);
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
        ImGui.setNextWindowSize(26 * em, 36 * em, ImGuiCond.FirstUseEver);
        if (focus) { ImGui.setNextWindowFocus(); focus = false; }
        visible.set(true);
        boolean expanded = ImGui.begin(TITLE + "###" + ID, visible);
        try {
            if (!expanded) return;
            Settings s = settings;
            if (ImGui.checkbox("接管 Vector3 灯光渲染", s.enabled)) { s.enabled = !s.enabled; dirty = true; }
            if (!s.enabled) { ImGui.text("使用 Vector3 原生灯光"); return; }
            ImGui.separator();
            ImGui.textWrapped(!IrisAddonConfig.beamEnabled() || !dev.mcoo.irisaddon.IrisCompat.shadersActive()
                    ? "请开启 Iris 光影与 Clair 光束。当前使用 Vector3 原生灯光。"
                    : "Clair 原生光束 · 焦散跟随回放时间");
            ImGui.text("回放灯光亮度 · 1.00 = 100%");
            BeamBrightness levels = brightness();
            float beam = slider("光束亮度", levels.beam(), 3);
            float surface = slider("光斑亮度", levels.surface(), 3);
            if (beam != levels.beam() || surface != levels.surface()) {
                s.brightness = new BeamBrightness(beam, surface);
            }
            if (s.brightness == null) ImGui.text("跟随 Clair 设置，调整后单独保存");
            else if (ImGui.button("恢复跟随 Clair 亮度")) { s.brightness = null; dirty = true; }
            if (!IrisAddonConfig.beamSurfaceLightEnabled()) ImGui.text("请在 Clair 中开启表面光斑");
            ImGui.separator();
            ImGui.textWrapped("面光源的半径控制扩散宽度，照射距离由射程控制。点光源和聚光灯用半径控制距离。");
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
            if (s.refraction && ImGui.checkbox("玻璃色散", s.dispersion)) { s.dispersion = !s.dispersion; dirty = true; }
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
