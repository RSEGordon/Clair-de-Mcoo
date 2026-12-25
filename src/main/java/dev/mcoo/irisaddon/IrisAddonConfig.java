package dev.mcoo.irisaddon;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import dev.mcoo.irisaddon.config.ConfigValues;
import static dev.mcoo.irisaddon.config.ConfigValues.*;

import net.fabricmc.loader.api.FabricLoader;

/**
 * Iris 附加模组配置（{@code config/clair_de_mcoo.properties}）。
 *
 * <p>本类是<b>纯客户端、零 Iris 依赖</b>的：只读写一个 properties 文件，Iris 缺席时也能安全加载。
 * 光束（Round 1）、Block Display Bloom（Phase 3 迁移）、以及 Round 2 的飞机探照灯共用同一份配置。</p>
 *
 * <p><b>Round 3 的 HiOre 面板会实时调用 setter + {@link #save()}</b>，因此：</p>
 * <ul>
 *   <li>所有字段 {@code volatile}：渲染线程每帧读，配置线程/面板线程写；</li>
 *   <li>每个参数都有 public setter，写值前按各自范围 clamp；</li>
 *   <li>{@link #save()} 把所有当前值一次性写回文件（原子替换），并刷新 mtime，
 *       避免热重载把自己刚写的内容又读一遍；</li>
 *   <li>{@link #reloadIfChanged()} 保留 1 秒节流的文件 mtime 热重载（手动改 properties 无需重启）。</li>
 * </ul>
 */
public final class IrisAddonConfig {
    private static final String FILE_NAME = "clair_de_mcoo.properties";
    private static final long RELOAD_CHECK_INTERVAL_NANOS = 1_000_000_000L;

    public static final int[] GRID_OPTIONS = {16, 32, 64, 128};
    public static final int DEFAULT_GRID_SIZE = 64;
    /** v1.12.0: Vogel-spiral per-ray dynamic optical engine ray counts (64 / 144 / 256). */
    public static final int[] OPTICAL_RAY_OPTIONS = {64, 144, 256};
    public static final int DEFAULT_OPTICAL_RAYS = 144;
    /** 合法光圈叶片数（星芒页的 6 档分段按钮）。 */
    public static final int[] APERTURE_BLADES = {4, 5, 6, 7, 8, 9};
    public static final int DEFAULT_APERTURE_BLADES = 6;

    private static final String KEY_BEAM_ENABLED = "beam.enabled";
    private static final String KEY_BEAM_OCCLUSION_MODE = "beam.occlusionMode";
    private static final String KEY_BEAM_GRID_SIZE = "beam.gridSize";
    private static final String KEY_BEAM_INTENSITY = "beam.intensity";
    private static final String KEY_BEAM_EDGE_SHARPNESS = "beam.edgeSharpness";
    private static final String KEY_BEAM_MAX_OPACITY = "beam.maxOpacity";
    private static final String KEY_BEAM_SURFACE_LIGHT_ENABLED = "beam.surfaceLightEnabled";
    private static final String KEY_BEAM_SURFACE_LIGHT_INTENSITY = "beam.surfaceLightIntensity";
    private static final String KEY_BEAM_ENTITY_OCCLUSION = "beam.entityOcclusionEnabled";
    private static final String KEY_BEAM_REFRACTION_ENABLED = "beam.refractionEnabled";
    private static final String KEY_BEAM_WATER_SCATTER_BOOST = "beam.waterScatterBoost";
    private static final String KEY_BEAM_OPTICAL_RAYS = "beam.opticalRays";
    private static final String KEY_STARBURST_ENABLED = "starburst.enabled";
    private static final String KEY_STARBURST_APERTURE_BLADES = "starburst.apertureBlades";
    private static final String KEY_STARBURST_INTENSITY = "starburst.intensity";
    private static final String KEY_STARBURST_LENGTH = "starburst.length";
    private static final String KEY_STARBURST_MIN_BRIGHTNESS = "starburst.minBrightness";
    private static final String KEY_STARBURST_MAX_WORLD_RADIUS = "starburst.maxWorldRadius";
    private static final String KEY_STARBURST_MAX_SCREEN_PX = "starburst.maxScreenPx";
    private static final String KEY_STARBURST_WORLD_BLOCKS = "starburst.worldBlocksEnabled";
    private static final String KEY_BLOOM_ENABLED = "bloom.enabled";
    private static final String KEY_LASER_CORE = "beam.laserCoreIntensity";
    private static final float DEFAULT_LASER_CORE = 1.5f;
    private static final String KEY_BLOOM_LASER_HALO = "bloom.laserHaloEnabled";
    private static final String KEY_BLOOM_WORLD_BLOCK_HALO = "bloom.worldBlockHaloEnabled";
    private static final String KEY_FIREWORK_HALO = "fireworks.haloEnabled";
    private static final String KEY_FIREWORK_STARS = "fireworks.starburstEnabled";
    private static final String KEY_BLOOM_MIN_BRIGHTNESS = "bloom.minBrightness";
    private static final String KEY_BLOOM_STRENGTH = "bloom.strength";
    private static final String KEY_BLOOM_RADIUS = "bloom.radius";
    private static final String KEY_BLOOM_GAMMA = "bloom.gamma";
    private static final String KEY_BLOOM_RESOLUTION_SCALE = "bloom.resolutionScale";
    private static final String KEY_FLYME_ENABLED = "flyme.enabled";
    private static final String KEY_FLYME_BEAM_INTENSITY = "flyme.beamIntensity";
    private static final String KEY_FLYME_FLARE_INTENSITY = "flyme.flareIntensity";
    private static final String KEY_FLYME_FLARE_SCALE = "flyme.flareScale";
    private static final String KEY_PRESET_ACTIVE = "preset.active";
    private static final String KEY_FLYME_TRAIL_ENABLED = "flyme.trailEnabled";
    private static final String KEY_FLYME_GROUND_EFFECTS_ENABLED = "flyme.groundEffectsEnabled";
    private static final String KEY_HEADLIGHT_STEERING = "flyme.headlightSteering";
    private static final String KEY_HEADLIGHT_STEERING_ANGLE = "flyme.headlightSteeringAngle";
    private static final String KEY_HEADLIGHT_INTENSITY = "flyme.headlightIntensity";
    private static final String KEY_HEADLIGHT_SPREAD = "flyme.headlightSpread";
    private static final float DEFAULT_HEADLIGHT_ANGLE = 8f;
    private static final float DEFAULT_HEADLIGHT_INTENSITY = 1.0f;
    private static final float DEFAULT_HEADLIGHT_SPREAD = 1.0f;
    public static final float MAX_HEADLIGHT_ANGLE = 20f;
    public static final float MAX_UNDERGLOW_INTENSITY = 4.0f;
    private static final String KEY_FLYME_SKID_ENABLED = "flyme.skidMarksEnabled";
    private static final String KEY_FLYME_TRACKS_ENABLED = "flyme.tireTracksEnabled";
    private static final String KEY_FLYME_SKID_INTENSITY = "flyme.skidIntensity";
    private static final String KEY_UNDERGLOW_SPREAD = "flyme.underglowSpread";
    private static final String KEY_UNDERGLOW_INTENSITY = "flyme.underglowIntensity";
    private static final float DEFAULT_UNDERGLOW_SPREAD = .65f;
    private static final float DEFAULT_UNDERGLOW_INTENSITY = 1.50f;
    private static final String KEY_FLYME_SKID_LIFETIME = "flyme.skidLifetimeSec";
    private static final String KEY_FLYME_TIRE_SMOKE_INTENSITY = "flyme.tireSmokeIntensity";
    private static final String KEY_FLYME_TIRE_SMOKE_SPREAD = "flyme.tireSmokeSpread";
    private static final String KEY_FLYME_ROAD_DUST_INTENSITY = "flyme.roadDustIntensity";
    private static final String KEY_FLYME_TAILLIGHT_TRAIL = "flyme.taillightTrailEnabled";
    private static final String KEY_FLYME_TAILLIGHT_TRAIL_INTENSITY = "flyme.taillightTrailIntensity";
    private static final String KEY_FLYME_TAILLIGHT_TRAIL_LENGTH = "flyme.taillightTrailLength";
    private static final String KEY_FLYME_TRAIL_INTENSITY = "flyme.trailIntensity";
    private static final String KEY_FLYME_TRAIL_WIDTH = "flyme.trailWidth";
    private static final String KEY_FLYME_TRAIL_LENGTH = "flyme.trailLength";
    private static final String KEY_FLYME_CONTRAIL_AMOUNT = "flyme.contrailAmount";
    private static final String KEY_FLYME_JET_FLAME_ENABLED = "flyme.jetFlameEnabled";
    private static final String KEY_FLYME_JET_FLAME_INTENSITY = "flyme.jetFlameIntensity";
    private static final String KEY_FLYME_JET_FLAME_LENGTH = "flyme.jetFlameLength";

    // ---- Round 1: volumetric searchlight beam ----
    private static volatile boolean beamEnabled = true;
    /** 遮挡后端：{@code gpu}（GPU 3D 体素 DDA）或 {@code cpu}（ConeOcclusion2D 兼容开关）。 */
    private static volatile boolean beamOcclusionGpu = true;
    private static volatile int beamGridSize = DEFAULT_GRID_SIZE;
    private static volatile float beamIntensity = 1.0f;
    private static volatile float beamSoftness = .38f;
    private static volatile float beamFocus = 1f;
    private static volatile float beamEdgeSharpness = 0.72f;
    private static volatile float beamMaxOpacity = 0.68f;

    // ---- Round 2A: deferred spotlight surface illumination ----
    private static volatile boolean beamSurfaceLightEnabled = true;
    private static volatile float beamSurfaceLightIntensity = 1.0f;
    /** Round 4: analytic entity (player/mob/vehicle) ray occlusion for beams (GPU + CPU). */
    private static volatile boolean beamEntityOcclusionEnabled = true;
    // ---- v1.10.0: water/glass Snell refraction + underwater volumetric scattering/caustics ----
    private static volatile boolean reflection = true;
    private static volatile boolean pbr = true;
    private static volatile boolean forceLab = false;
    private static volatile boolean normals = true;
    private static volatile float normalStrength = 1.0f;
    private static volatile boolean roughness = true;
    private static volatile boolean beamMirror = true;
    private static volatile boolean metalTint = true;
    private static volatile boolean fresnel = true;
    private static volatile boolean height = false;
    private static volatile boolean fallback = true;
    private static volatile boolean beamRefractionEnabled = true;
    private static volatile float beamWaterScatterBoost = 1.65f;
    /** v1.12.0: per-ray dynamic optical engine ray count (64 / 144 / 256). */
    private static volatile int beamOpticalRays = DEFAULT_OPTICAL_RAYS;

    // ---- Round 4: camera starburst / aperture diffraction ----
    private static volatile boolean starburstEnabled = true;
    private static volatile int starburstApertureBlades = DEFAULT_APERTURE_BLADES;
    private static volatile float starburstIntensity = 0.85f;
    private static volatile float starburstLength = 1.00f;
    /** 触发星芒的最低亮度阈值（0..15；默认 12，仅高亮小灯触发）。 */
    private static volatile float starburstMinBrightness = 12.0f;
    /** BlockDisplay 触发星芒的最大世界包围半径（格；默认 0.48 过滤 1×1 大方块面板）。 */
    private static volatile float starburstMaxWorldRadius = 0.48f;
    /** BlockDisplay / 方块光源触发星芒的最大屏幕投影直径（像素；默认 26px，贴脸大灯不触发）。 */
    private static volatile float starburstMaxScreenPx = 26.0f;
    /** 是否为世界发光方块（火把、灯笼、末地烛、海晶灯等）启用星芒与柔和光晕（沿用同一套尺寸/亮度阈值）。 */
    private static volatile boolean starburstWorldBlocksEnabled = true;

    // ---- Migrated Phase 3: Block Display HDR bloom ----
    private static volatile boolean bloomEnabled = true;
    /** 是否为世界发光方块与 Voxy 远景小灯启用独立柔和光学光晕（与星芒开关分离）。 */
    private static volatile boolean laserReflection = true;
    private static volatile boolean laserRefraction = true;
    private static volatile int laserMaxReflections = 12;
    private static volatile float laserSpread = 1f;
    private static volatile float laserHaloStrength = 1f;
    private static volatile float laserCoreIntensity = DEFAULT_LASER_CORE;
    private static volatile boolean bloomLaserHaloEnabled = true;
    private static volatile boolean bloomWorldBlockHaloEnabled = true;
    private static volatile boolean fireworkHaloEnabled = true;
    private static volatile boolean fireworkStarsEnabled = true;
    private static volatile float bloomMinBrightness = 8.0f;
    private static volatile float bloomStrength = 1.0f;
    private static volatile float bloomRadius = 1.0f;
    private static volatile float bloomGamma = 1.5f;
    private static volatile float bloomResolutionScale = 0.5f;

    // ---- Reserved for Round 2/3: flymetothemcoo plane searchlight ----
    private static volatile boolean flymeEnabled = true;
    private static volatile float flymeBeamIntensity = 1.0f;
    private static volatile float flymeFlareIntensity = 1.0f;
    private static volatile float flymeFlareScale = 1.0f;
    // ---- v1.6.0 / v1.7.0: GPU volumetric wingtip vortex -> billowing contrail cloud ----
    private static volatile boolean wingVapor = true;
    public static boolean wingVapor() { return wingVapor; }
    public static void setWingVapor(boolean value) { wingVapor = value; }
    public enum Preset {
        POTATO("Potato"),
        LOW("Low"),
        MEDIUM("Med"),
        HIGH("High"),
        ULTRA("Ultra"),
        CUSTOM("自定义");

        public final String label;

        Preset(String label) {
            this.label = label;
        }

        public static Preset parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return HIGH;
            }
            for (Preset p : values()) {
                if (p.name().equalsIgnoreCase(raw.trim())) {
                    return p;
                }
            }
            return HIGH;
        }
    }

    private static volatile Preset activePreset = Preset.HIGH;
    private static volatile boolean flymeTrailEnabled = true;
    /** 是否启用地面载具真实车轮特效（刹车印/漂移印、沙砾/沙子/混凝土粉末扬尘、后轮体积烧胎烟）。 */
    private static volatile boolean flymeGroundEffectsEnabled = true;
    private static volatile boolean headlightSteering;
    private static volatile float headlightSteeringAngle = DEFAULT_HEADLIGHT_ANGLE;
    private static volatile float headlightIntensity = DEFAULT_HEADLIGHT_INTENSITY;
    private static volatile float headlightSpread = DEFAULT_HEADLIGHT_SPREAD;
    private static volatile float underglowSpread = DEFAULT_UNDERGLOW_SPREAD;
    private static volatile float underglowIntensity = DEFAULT_UNDERGLOW_INTENSITY;
    private static volatile boolean flymeSkidMarksEnabled = true;
    private static volatile boolean flymeTireTracksEnabled = true;
    private static volatile float flymeSkidIntensity = 1.0f;
    private static volatile float flymeSkidLifetimeSec = 34.0f;
    private static volatile float flymeTireSmokeIntensity = 1.0f;
    private static volatile float flymeTireSmokeSpread = 1.0f;
    private static volatile float flymeRoadDustIntensity = 1.0f;
    /** 地面载具高速（>= 27 m/s）尾灯流光拖尾开关、亮度与长度倍率。 */
    private static volatile boolean flymeTaillightTrailEnabled = true;
    private static volatile float flymeTaillightTrailIntensity = 1.0f;
    private static volatile float flymeTaillightTrailLength = 1.0f;
    private static volatile float flymeTrailIntensity = 1.0f;
    private static volatile float flymeTrailWidth = 1.0f;
    private static volatile float flymeTrailLength = 1.25f;
    /** 翼尖涡流向膨胀尾迹云渐变的程度（0 = 纯紧致涡流丝，1 = 标准尾迹云，2 = 航展/高空浓厚尾迹云）。 */
    private static volatile float flymeContrailAmount = 1.0f;
    /** 喷气式飞机 3D 体积喷口尾焰与超音速马赫环开关。 */
    private static volatile boolean flymeJetFlameEnabled = true;
    private static volatile float flymeJetFlameIntensity = 1.0f;
    private static volatile float flymeJetFlameLength = 1.0f;

    private static long lastModified = Long.MIN_VALUE;
    private static long lastCheckNanos;
    private static boolean loaded;
    private static boolean failureLogged;

    private IrisAddonConfig() {
    }

    /** 启动时加载（缺文件自动生成默认配置）。 */
    public static synchronized void load() {
        Path path = configFile();
        try {
            if (!Files.isRegularFile(path)) {
                writeDefaults();
                writeFile(path);
                lastModified = Files.getLastModifiedTime(path).toMillis();
                loaded = true;
                McooLightIrisAddon.LOGGER.info("附加模组配置已生成：{}（beam.enabled={}, gridSize={}, bloom.enabled={}）",
                        path, beamEnabled, beamGridSize, bloomEnabled);
                return;
            }
            read(path);
            loaded = true;
            McooLightIrisAddon.LOGGER.info("附加模组配置已读取：beam.enabled={}, beam.occlusionMode={}, beam.gridSize={}, "
                            + "beam.intensity={}, beam.edgeSharpness={}, beam.maxOpacity={}, "
                            + "beam.surfaceLightEnabled={}, beam.surfaceLightIntensity={}, bloom.enabled={}, "
                            + "bloom.minBrightness={}, bloom.strength={}, bloom.radius={}, bloom.gamma={}, "
                            + "bloom.resolutionScale={}, flyme.enabled={}, flyme.beamIntensity={}, "
                            + "flyme.flareIntensity={}, flyme.flareScale={}, beam.entityOcclusionEnabled={}, "
                            + "starburst.enabled={}, starburst.apertureBlades={} (spikes={}), "
                            + "starburst.intensity={}, starburst.length={}",
                    beamEnabled, beamOcclusionGpu ? "gpu" : "cpu", beamGridSize,
                    beamIntensity, beamEdgeSharpness, beamMaxOpacity,
                    beamSurfaceLightEnabled, beamSurfaceLightIntensity,
                    bloomEnabled, bloomMinBrightness, bloomStrength, bloomRadius, bloomGamma,
                    bloomResolutionScale, flymeEnabled, flymeBeamIntensity, flymeFlareIntensity,
                    flymeFlareScale, beamEntityOcclusionEnabled, starburstEnabled,
                    starburstApertureBlades, starburstSpikeCount(), starburstIntensity, starburstLength);
        } catch (Throwable throwable) {
            logFailure("读取", throwable);
        }
    }

    /**
     * 热重载：最多每秒检查一次文件 mtime，变化才重新读取。
     * 文件被删掉时重新生成默认配置。由 Iris 阶段钩子（每帧）调用。
     */
    public static synchronized void reloadIfChanged() {
        long now = System.nanoTime();
        if (now - lastCheckNanos < RELOAD_CHECK_INTERVAL_NANOS) {
            return;
        }
        lastCheckNanos = now;
        Path path = configFile();
        try {
            if (!Files.isRegularFile(path)) {
                writeDefaults();
                writeFile(path);
                lastModified = Files.getLastModifiedTime(path).toMillis();
                loaded = true;
                McooLightIrisAddon.LOGGER.info("附加模组配置被删除，已重新生成默认配置：{}", path);
                return;
            }
            long modified = Files.getLastModifiedTime(path).toMillis();
            if (loaded && modified == lastModified) {
                return;
            }
            read(path);
            lastModified = modified;
            loaded = true;
            McooLightIrisAddon.LOGGER.info("附加模组配置已热重载：beam.enabled={}, beam.occlusionMode={}, beam.gridSize={}, "
                            + "beam.surfaceLightEnabled={}, beam.entityOcclusionEnabled={}, bloom.enabled={}, "
                            + "starburst.enabled={}, starburst.apertureBlades={} (spikes={}), "
                            + "starburst.intensity={}, starburst.length={}",
                    beamEnabled, beamOcclusionGpu ? "gpu" : "cpu", beamGridSize,
                    beamSurfaceLightEnabled, beamEntityOcclusionEnabled, bloomEnabled,
                    starburstEnabled, starburstApertureBlades, starburstSpikeCount(),
                    starburstIntensity, starburstLength);
        } catch (Throwable throwable) {
            logFailure("热重载", throwable);
        }
    }

    /** 把所有当前值写回 {@code config/clair_de_mcoo.properties}（Round 3 面板用）。 */
    public static synchronized void save() {
        Path path = configFile();
        try {
            writeFile(path);
            lastModified = Files.getLastModifiedTime(path).toMillis();
            loaded = true;
            McooLightIrisAddon.LOGGER.info("附加模组配置已保存：{}（beam.enabled={}, gridSize={}, intensity={}, "
                            + "edgeSharpness={}, maxOpacity={}, bloom.enabled={}, strength={}, "
                            + "entityOcclusion={}, starburst={}, blades={}, spikes={}, starburstIntensity={}, "
                            + "starburstLength={}）",
                    path, beamEnabled, beamGridSize, beamIntensity, beamEdgeSharpness, beamMaxOpacity,
                    bloomEnabled, bloomStrength, beamEntityOcclusionEnabled, starburstEnabled,
                    starburstApertureBlades, starburstSpikeCount(), starburstIntensity, starburstLength);
        } catch (Throwable throwable) {
            logFailure("保存", throwable);
        }
    }

    /** 面板「恢复默认」：把所有运行时值恢复出厂值；调用方需再调用 {@link #save()} 落盘。 */
    public static synchronized void resetDefaults() {
        writeDefaults();
    }

    // ------------------------------------------------------------------
    // Getters
    // ------------------------------------------------------------------

    public static boolean beamEnabled() {
        return beamEnabled;
    }

    /** {@code true} = GPU 3D 体素 DDA；{@code false} = CPU {@code ConeOcclusion2D} 兼容路径。 */
    public static boolean beamOcclusionGpu() {
        return beamOcclusionGpu;
    }

    public static int beamGridSize() {
        return beamGridSize;
    }

    public static float beamIntensity() {
        return beamIntensity;
    }

    public static float beamSoftness() { return beamSoftness; }
    public static void setBeamSoftness(float value) { beamSoftness = clamp(value, 0f, 1f, .38f); }
    public static float beamFocus() { return beamFocus; }
    public static void setBeamFocus(float value) { beamFocus = clamp(value, 0f, 2f, 1f); }
    static BeamProfile beamProfile(float aperture) {
        return BeamProfile.of(beamEdgeSharpness, beamSoftness, beamFocus, aperture);
    }

    public static float beamEdgeSharpness() {
        return beamEdgeSharpness;
    }

    public static float beamMaxOpacity() {
        return beamMaxOpacity;
    }

    public static boolean beamSurfaceLightEnabled() {
        return beamSurfaceLightEnabled;
    }

    public static float beamSurfaceLightIntensity() {
        return beamSurfaceLightIntensity;
    }

    /** Round 4: 实体（玩家/生物/载具）射线遮挡是否启用；GPU DDA 与 CPU 2D 两条路径都生效。 */
    public static boolean beamEntityOcclusionEnabled() {
        return beamEntityOcclusionEnabled;
    }

    /** v1.10.0: 水体 / 玻璃斯涅尔折射与菲涅尔反射是否启用。 */
    public static boolean reflection() { return reflection; }
    public static void setReflection(boolean value) { reflection = value; }
    public static boolean pbr() { return pbr; }
    public static void setPbr(boolean value) { pbr = value; }
    public static boolean forceLab() { return forceLab; }
    public static void setForceLab(boolean value) { forceLab = value; }
    public static boolean normals() { return normals; }
    public static void setNormals(boolean value) { normals = value; }
    public static float normalStrength() { return normalStrength; }
    public static void setNormalStrength(float value) { normalStrength = clamp(value,0f,2f,1f); }
    public static boolean roughness() { return roughness; }
    public static boolean beamMirror() { return beamMirror; }
    public static void setRoughness(boolean value) { roughness = value; }
    public static void setBeamMirror(boolean value) { beamMirror = value; }
    public static boolean metalTint() { return metalTint; }
    public static void setMetalTint(boolean value) { metalTint = value; }
    public static boolean fresnel() { return fresnel; }
    public static void setFresnel(boolean value) { fresnel = value; }
    public static boolean height() { return height; }
    public static void setHeight(boolean value) { height = value; }
    public static boolean fallback() { return fallback; }
    public static void setFallback(boolean value) { fallback = value; }
    public static boolean beamRefractionEnabled() {
        return beamRefractionEnabled;
    }

    /** v1.10.0: 水下体积散射强度倍率（1.0 .. 5.0，默认 2.6）。 */
    public static float beamWaterScatterBoost() {
        return beamWaterScatterBoost;
    }

    /** v1.12.0: 动态逐射线光学引擎的 Vogel 螺旋射线数（64 / 144 / 256，默认 144）。 */
    public static int beamOpticalRays() {
        return beamOpticalRays;
    }

    public static boolean bloomEnabled() {
        return bloomEnabled;
    }

    public static boolean fireworkHaloEnabled() { return fireworkHaloEnabled; }
    public static boolean fireworkStarsEnabled() { return fireworkStarsEnabled; }
    public static void setFireworkHaloEnabled(boolean value) { fireworkHaloEnabled = value; }
    public static void setFireworkStarsEnabled(boolean value) { fireworkStarsEnabled = value; }
    public static boolean fireworksEnabled() { return fireworkHaloEnabled || fireworkStarsEnabled; }

    public static boolean laserReflection() { return laserReflection; }
    public static void setLaserReflection(boolean value) { laserReflection = value; }
    public static boolean laserRefraction() { return laserRefraction; }
    public static void setLaserRefraction(boolean value) { laserRefraction = value; }
    public static int laserMaxReflections() { return laserMaxReflections; }
    public static void setLaserMaxReflections(int value) { laserMaxReflections = Math.clamp(value, 0, 64); }
    public static float laserSpread() { return laserSpread; }
    public static void setLaserSpread(float value) { laserSpread = clamp(value, 0f, 3f, 1f); }
    public static float laserHaloStrength() { return laserHaloStrength; }
    public static void setLaserHaloStrength(float value) { laserHaloStrength = clamp(value, .1f, 3f, 1f); }

    public static float laserCoreIntensity() {
        return laserCoreIntensity;
    }

    public static void setLaserCoreIntensity(float value) {
        laserCoreIntensity = clamp(value, 0.1f, 3f, DEFAULT_LASER_CORE);
    }

    public static boolean bloomLaserHaloEnabled() {
        return bloomLaserHaloEnabled;
    }

    public static void setBloomLaserHaloEnabled(boolean value) {
        bloomLaserHaloEnabled = value;
    }

    public static boolean bloomWorldBlockHaloEnabled() {
        return bloomWorldBlockHaloEnabled;
    }

    public static float bloomMinBrightness() {
        return bloomMinBrightness;
    }

    public static float bloomStrength() {
        return bloomStrength;
    }

    public static float bloomRadius() {
        return bloomRadius;
    }

    public static float bloomGamma() {
        return bloomGamma;
    }

    public static float bloomResolutionScale() {
        return bloomResolutionScale;
    }

    public static boolean flymeEnabled() {
        return flymeEnabled;
    }

    public static float flymeBeamIntensity() {
        return flymeBeamIntensity;
    }

    public static float flymeFlareIntensity() {
        return flymeFlareIntensity;
    }

    public static float flymeFlareScale() {
        return flymeFlareScale;
    }

    public static boolean flymeTrailEnabled() {
        return flymeTrailEnabled;
    }

    public static Preset activePreset() {
        return activePreset;
    }

    public static boolean hasCustomPreset() {
        try {
            return Files.isRegularFile(customPresetPath());
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void saveCustomPreset() {
        activePreset = Preset.CUSTOM;
        try {
            Path custom = customPresetPath();
            Files.createDirectories(custom.getParent());
            writeFile(custom);
            save();
        } catch (Throwable throwable) {
            McooLightIrisAddon.LOGGER.warn("保存自定义预设失败", throwable);
        }
    }

    public static void applyPreset(Preset preset) {
        if (preset == null) {
            return;
        }
        if (preset == Preset.CUSTOM) {
            activePreset = Preset.CUSTOM;
            Path custom = customPresetPath();
            if (Files.isRegularFile(custom)) {
                try {
                    read(custom);
                    activePreset = Preset.CUSTOM;
                } catch (Throwable throwable) {
                    McooLightIrisAddon.LOGGER.warn("读取自定义预设失败", throwable);
                }
            }
            return;
        }
        activePreset = preset;
        switch (preset) {
            case POTATO -> {
                beamEnabled = true;
                beamOcclusionGpu = true;
                beamGridSize = 16;
                beamEntityOcclusionEnabled = false;
                beamSurfaceLightEnabled = false;
                beamRefractionEnabled = false;
                beamOpticalRays = 64;
                reflection = false;
                pbr = false;
                forceLab = false;
                normals = false;
                roughness = false;
                beamMirror = false;
                metalTint = false;
                fresnel = false;
                height = false;
                fallback = false;
                bloomEnabled = true;
                bloomWorldBlockHaloEnabled = false;
                bloomResolutionScale = 0.25f;
                starburstEnabled = false;
                starburstWorldBlocksEnabled = false;
                flymeEnabled = true;
                flymeTrailEnabled = false;
                wingVapor = false;
                flymeContrailAmount = 0.0f;
                flymeJetFlameEnabled = false;
                flymeGroundEffectsEnabled = false;
                flymeTaillightTrailEnabled = false;
            }
            case LOW -> {
                beamEnabled = true;
                beamOcclusionGpu = true;
                beamGridSize = 32;
                beamEntityOcclusionEnabled = true;
                beamSurfaceLightEnabled = true;
                beamRefractionEnabled = true;
                beamOpticalRays = 64;
                reflection = false;
                pbr = false;
                forceLab = false;
                normals = false;
                roughness = false;
                beamMirror = false;
                metalTint = false;
                fresnel = false;
                height = false;
                fallback = true;
                bloomEnabled = true;
                bloomWorldBlockHaloEnabled = true;
                bloomResolutionScale = 0.25f;
                starburstEnabled = true;
                starburstWorldBlocksEnabled = false;
                flymeEnabled = true;
                flymeTrailEnabled = true;
                wingVapor = false;
                flymeContrailAmount = 0.6f;
                flymeJetFlameEnabled = true;
                flymeGroundEffectsEnabled = true;
                flymeSkidMarksEnabled = flymeTireTracksEnabled = true;
                flymeSkidLifetimeSec = 20.0f;
                flymeTireSmokeIntensity = 0.70f;
                flymeRoadDustIntensity = 0.70f;
                flymeTaillightTrailEnabled = true;
            }
            case MEDIUM -> {
                beamEnabled = true;
                beamOcclusionGpu = true;
                beamGridSize = 64;
                beamEntityOcclusionEnabled = true;
                beamSurfaceLightEnabled = true;
                beamRefractionEnabled = true;
                beamOpticalRays = 64;
                reflection = true;
                pbr = true;
                forceLab = false;
                normals = false;
                roughness = true;
                beamMirror = true;
                metalTint = true;
                fresnel = true;
                height = false;
                fallback = true;
                bloomEnabled = true;
                bloomWorldBlockHaloEnabled = true;
                bloomResolutionScale = 0.50f;
                starburstEnabled = true;
                starburstWorldBlocksEnabled = true;
                flymeEnabled = true;
                flymeTrailEnabled = true;
                wingVapor = true;
                flymeContrailAmount = 0.9f;
                flymeJetFlameEnabled = true;
                flymeGroundEffectsEnabled = true;
                flymeSkidMarksEnabled = flymeTireTracksEnabled = true;
                flymeSkidLifetimeSec = 28.0f;
                flymeTireSmokeIntensity = 0.90f;
                flymeRoadDustIntensity = 0.90f;
                flymeTaillightTrailEnabled = true;
            }
            case HIGH -> {
                beamEnabled = true;
                beamOcclusionGpu = true;
                beamGridSize = 64;
                beamEntityOcclusionEnabled = true;
                beamSurfaceLightEnabled = true;
                beamRefractionEnabled = true;
                beamOpticalRays = 144;
                reflection = true;
                pbr = true;
                forceLab = false;
                normals = true;
                normalStrength = 1.0f;
                roughness = true;
                beamMirror = true;
                metalTint = true;
                fresnel = true;
                height = false;
                fallback = true;
                bloomEnabled = true;
                bloomWorldBlockHaloEnabled = true;
                bloomResolutionScale = 0.50f;
                starburstEnabled = true;
                starburstWorldBlocksEnabled = true;
                flymeEnabled = true;
                flymeTrailEnabled = true;
                wingVapor = true;
                flymeContrailAmount = 1.0f;
                flymeJetFlameEnabled = true;
                flymeJetFlameIntensity = 1.0f;
                flymeJetFlameLength = 1.0f;
                flymeGroundEffectsEnabled = true;
                flymeSkidMarksEnabled = flymeTireTracksEnabled = true;
                flymeSkidIntensity = 1.0f;
                flymeSkidLifetimeSec = 34.0f;
                flymeTireSmokeIntensity = 1.0f;
                flymeTireSmokeSpread = 1.0f;
                flymeRoadDustIntensity = 1.0f;
                flymeTaillightTrailEnabled = true;
                flymeTaillightTrailIntensity = 1.0f;
                flymeTaillightTrailLength = 1.0f;
            }
            case ULTRA -> {
                beamEnabled = true;
                beamOcclusionGpu = true;
                beamGridSize = 128;
                beamEntityOcclusionEnabled = true;
                beamSurfaceLightEnabled = true;
                beamRefractionEnabled = true;
                beamOpticalRays = 256;
                reflection = true;
                pbr = true;
                forceLab = true;
                normals = true;
                normalStrength = 1.15f;
                roughness = true;
                beamMirror = true;
                metalTint = true;
                fresnel = true;
                height = true;
                fallback = true;
                bloomEnabled = true;
                bloomWorldBlockHaloEnabled = true;
                bloomResolutionScale = 1.00f;
                starburstEnabled = true;
                starburstWorldBlocksEnabled = true;
                flymeEnabled = true;
                flymeTrailEnabled = true;
                wingVapor = true;
                flymeContrailAmount = 1.35f;
                flymeJetFlameEnabled = true;
                flymeJetFlameIntensity = 1.15f;
                flymeJetFlameLength = 1.05f;
                flymeGroundEffectsEnabled = true;
                flymeSkidMarksEnabled = flymeTireTracksEnabled = true;
                flymeSkidIntensity = 1.15f;
                flymeSkidLifetimeSec = 48.0f;
                flymeTireSmokeIntensity = 1.25f;
                flymeTireSmokeSpread = 1.20f;
                flymeRoadDustIntensity = 1.25f;
                flymeTaillightTrailEnabled = true;
                flymeTaillightTrailIntensity = 1.15f;
                flymeTaillightTrailLength = 1.15f;
            }
            default -> {
            }
        }
    }

    private static Path customPresetPath() {
        Path main = configFile();
        return main.getParent().resolve("mcoo_radiance_custom_preset.properties");
    }

    public static boolean flymeGroundEffectsEnabled() {
        return flymeGroundEffectsEnabled;
    }

    public static boolean headlightSteering() { return headlightSteering; }
    public static void setHeadlightSteering(boolean enabled) { headlightSteering = enabled; }
    public static float headlightSteeringAngle() { return headlightSteeringAngle; }
    public static void setHeadlightSteeringAngle(float degrees) {
        headlightSteeringAngle = clamp(degrees, 0f, MAX_HEADLIGHT_ANGLE, DEFAULT_HEADLIGHT_ANGLE);
    }
    public static float headlightIntensity() { return headlightIntensity; }
    public static void setHeadlightIntensity(float value) {
        headlightIntensity = clamp(value, 0f, 3f, DEFAULT_HEADLIGHT_INTENSITY);
    }
    public static float headlightSpread() { return headlightSpread; }
    public static void setHeadlightSpread(float value) {
        headlightSpread = clamp(value, .25f, 2.5f, DEFAULT_HEADLIGHT_SPREAD);
    }

    public static float underglowSpread() { return underglowSpread; }
    public static float underglowIntensity() { return underglowIntensity; }

    public static void setUnderglowSpread(float value) {
        underglowSpread = clamp(value, .30f, 1.50f, DEFAULT_UNDERGLOW_SPREAD);
    }

    public static void setUnderglowIntensity(float value) {
        underglowIntensity = clamp(value, 0f, MAX_UNDERGLOW_INTENSITY, DEFAULT_UNDERGLOW_INTENSITY);
    }

    public static boolean flymeSkidMarksEnabled() {
        return flymeSkidMarksEnabled;
    }

    public static boolean flymeTireTracksEnabled() {
        return flymeTireTracksEnabled;
    }

    public static void setFlymeTireTracksEnabled(boolean value) {
        flymeTireTracksEnabled = value;
    }

    public static float flymeSkidIntensity() {
        return flymeSkidIntensity;
    }

    public static float flymeSkidLifetimeSec() {
        return flymeSkidLifetimeSec;
    }

    public static float flymeTireSmokeIntensity() {
        return flymeTireSmokeIntensity;
    }

    public static float flymeTireSmokeSpread() {
        return flymeTireSmokeSpread;
    }

    public static float flymeRoadDustIntensity() {
        return flymeRoadDustIntensity;
    }

    public static boolean flymeTaillightTrailEnabled() {
        return flymeTaillightTrailEnabled;
    }

    public static float flymeTaillightTrailIntensity() {
        return flymeTaillightTrailIntensity;
    }

    public static float flymeTaillightTrailLength() {
        return flymeTaillightTrailLength;
    }

    public static float flymeTrailIntensity() {
        return flymeTrailIntensity;
    }

    public static float flymeTrailWidth() {
        return flymeTrailWidth;
    }

    public static float flymeTrailLength() {
        return flymeTrailLength;
    }

    public static float flymeContrailAmount() {
        return flymeContrailAmount;
    }

    public static boolean flymeJetFlameEnabled() {
        return flymeJetFlameEnabled;
    }

    public static float flymeJetFlameIntensity() {
        return flymeJetFlameIntensity;
    }

    public static float flymeJetFlameLength() {
        return flymeJetFlameLength;
    }

    public static boolean starburstEnabled() {
        return starburstEnabled;
    }

    public static int starburstApertureBlades() {
        return starburstApertureBlades;
    }

    /**
     * 真实摄影光学规则：偶数叶片 → {@code blades} 道芒；奇数叶片 → {@code 2 * blades} 道芒
     * （奇数光圈每片叶片两侧都产生一条衍射芒，天然翻倍）。
     */
    public static int starburstSpikeCount() {
        int blades = starburstApertureBlades;
        return (blades & 1) == 0 ? blades : blades * 2;
    }

    public static float starburstIntensity() {
        return starburstIntensity;
    }

    public static float starburstLength() {
        return starburstLength;
    }

    public static float starburstMinBrightness() {
        return starburstMinBrightness;
    }

    public static float starburstMaxWorldRadius() {
        return starburstMaxWorldRadius;
    }

    public static float starburstMaxScreenPx() {
        return starburstMaxScreenPx;
    }

    public static boolean starburstWorldBlocksEnabled() {
        return starburstWorldBlocksEnabled;
    }

    // ------------------------------------------------------------------
    // Setters (clamped; call save() to persist)
    // ------------------------------------------------------------------

    public static void setBeamEnabled(boolean value) {
        beamEnabled = value;
    }

    /** {@code "gpu"} / {@code "cpu"}（大小写不敏感）；其它值保持默认 GPU。 */
    public static void setBeamOcclusionMode(String value) {
        beamOcclusionGpu = parseOcclusionMode(value, true);
    }

    /** 只接受 {@link #GRID_OPTIONS} 里的值；非法值按默认 64 处理。 */
    public static void setBeamGridSize(int value) {
        beamGridSize = sanitizeGridSize(value);
    }

    public static void setBeamSurfaceLightEnabled(boolean value) {
        beamSurfaceLightEnabled = value;
    }

    public static void setBeamSurfaceLightIntensity(float value) {
        beamSurfaceLightIntensity = clamp(value, 0.0f, 3.0f, 1.0f);
    }

    public static void setBeamEntityOcclusionEnabled(boolean value) {
        beamEntityOcclusionEnabled = value;
    }

    public static void setBeamRefractionEnabled(boolean value) {
        beamRefractionEnabled = value;
    }

    public static void setBeamWaterScatterBoost(float value) {
        beamWaterScatterBoost = clamp(value, 1.0f, 3.5f, 1.65f);
    }

    /** v1.12.0: 只接受 {@link #OPTICAL_RAY_OPTIONS} 里的值；非法值回退默认 144。 */
    public static void setBeamOpticalRays(int value) {
        beamOpticalRays = sanitizeOpticalRays(value);
    }

    public static void setBeamIntensity(float value) {
        beamIntensity = clamp(value, 0.1f, 3.0f, 1.0f);
    }

    public static void setBeamEdgeSharpness(float value) {
        beamEdgeSharpness = clamp(value, 0.30f, 0.92f, 0.72f);
    }

    public static void setBeamMaxOpacity(float value) {
        beamMaxOpacity = clamp(value, 0.20f, 0.90f, 0.68f);
    }

    public static void setBloomEnabled(boolean value) {
        bloomEnabled = value;
    }

    public static void setBloomWorldBlockHaloEnabled(boolean value) {
        bloomWorldBlockHaloEnabled = value;
    }

    public static void setBloomMinBrightness(float value) {
        bloomMinBrightness = clamp(value, 0.0f, 15.0f, 8.0f);
    }

    public static void setBloomStrength(float value) {
        bloomStrength = clamp(value, 0.0f, 8.0f, 1.0f);
    }

    public static void setBloomRadius(float value) {
        bloomRadius = clamp(value, 0.0f, 8.0f, 1.0f);
    }

    public static void setBloomGamma(float value) {
        bloomGamma = clamp(value, 0.1f, 8.0f, 1.5f);
    }

    public static void setBloomResolutionScale(float value) {
        bloomResolutionScale = clamp(value, 0.125f, 1.0f, 0.5f);
    }

    public static void setFlymeEnabled(boolean value) {
        flymeEnabled = value;
    }

    public static void setFlymeBeamIntensity(float value) {
        flymeBeamIntensity = clamp(value, 0.0f, 8.0f, 1.0f);
    }

    public static void setFlymeFlareIntensity(float value) {
        flymeFlareIntensity = clamp(value, 0.0f, 8.0f, 1.0f);
    }

    public static void setFlymeFlareScale(float value) {
        flymeFlareScale = clamp(value, 0.25f, 4.0f, 1.0f);
    }

    public static void setFlymeTrailEnabled(boolean value) {
        flymeTrailEnabled = value;
    }

    public static void setFlymeGroundEffectsEnabled(boolean value) {
        flymeGroundEffectsEnabled = value;
    }

    public static void setFlymeSkidMarksEnabled(boolean value) {
        flymeSkidMarksEnabled = value;
    }

    public static void setFlymeSkidIntensity(float value) {
        flymeSkidIntensity = clamp(value, 0.20f, 2.00f, 1.0f);
    }

    public static void setFlymeSkidLifetimeSec(float value) {
        flymeSkidLifetimeSec = clamp(value, 10.0f, 60.0f, 34.0f);
    }

    public static void setFlymeTireSmokeIntensity(float value) {
        flymeTireSmokeIntensity = clamp(value, 0.00f, 2.00f, 1.0f);
    }

    public static void setFlymeTireSmokeSpread(float value) {
        flymeTireSmokeSpread = clamp(value, 0.50f, 2.00f, 1.0f);
    }

    public static void setFlymeRoadDustIntensity(float value) {
        flymeRoadDustIntensity = clamp(value, 0.00f, 2.00f, 1.0f);
    }

    public static void setFlymeTaillightTrailEnabled(boolean value) {
        flymeTaillightTrailEnabled = value;
    }

    public static void setFlymeTaillightTrailIntensity(float value) {
        flymeTaillightTrailIntensity = clamp(value, 0.20f, 2.50f, 1.0f);
    }

    public static void setFlymeTaillightTrailLength(float value) {
        flymeTaillightTrailLength = clamp(value, 0.30f, 2.50f, 1.0f);
    }

    public static void setFlymeTrailIntensity(float value) {
        flymeTrailIntensity = clamp(value, 0.20f, 2.50f, 1.0f);
    }

    public static void setFlymeTrailWidth(float value) {
        flymeTrailWidth = clamp(value, 0.40f, 2.50f, 1.0f);
    }

    public static void setFlymeTrailLength(float value) {
        flymeTrailLength = clamp(value, 0.40f, 4.00f, 1.25f);
    }

    public static void setFlymeContrailAmount(float value) {
        flymeContrailAmount = clamp(value, 0.0f, 2.00f, 1.0f);
    }

    public static void setFlymeJetFlameEnabled(boolean value) {
        flymeJetFlameEnabled = value;
    }

    public static void setFlymeJetFlameIntensity(float value) {
        flymeJetFlameIntensity = clamp(value, 0.20f, 2.50f, 1.0f);
    }

    public static void setFlymeJetFlameLength(float value) {
        flymeJetFlameLength = clamp(value, 0.50f, 2.00f, 1.0f);
    }

    public static void setStarburstEnabled(boolean value) {
        starburstEnabled = value;
    }

    /** 只接受 {@link #APERTURE_BLADES} 里的值；非法值按默认 6 处理。 */
    public static void setStarburstApertureBlades(int value) {
        starburstApertureBlades = sanitizeBlades(value);
    }

    public static void setStarburstIntensity(float value) {
        starburstIntensity = clamp(value, 0.10f, 2.50f, 0.85f);
    }

    public static void setStarburstLength(float value) {
        starburstLength = clamp(value, 0.40f, 2.00f, 1.00f);
    }

    public static void setStarburstMinBrightness(float value) {
        starburstMinBrightness = clamp(value, 0.0f, 15.0f, 12.0f);
    }

    public static void setStarburstMaxWorldRadius(float value) {
        starburstMaxWorldRadius = clamp(value, 0.15f, 1.20f, 0.48f);
    }

    public static void setStarburstMaxScreenPx(float value) {
        starburstMaxScreenPx = clamp(value, 8.0f, 80.0f, 26.0f);
    }

    public static void setStarburstWorldBlocksEnabled(boolean value) {
        starburstWorldBlocksEnabled = value;
    }

    // ------------------------------------------------------------------
    // Persistence
    // ------------------------------------------------------------------

    static void read(Path path) throws IOException {
        applyValues(ConfigValues.read(path));
    }

    private static void writeDefaults() {
        applyValues(Map.of());
    }

    private static void applyValues(Map<String, String> values) {
        readBeams(values);
        readOptics(values);
        readStarburst(values);
        readBloomAndFireworks(values);
        readVehicles(values);
    }

    private static void readBeams(Map<String, String> values) {
        beamEnabled = parseBoolean(values.get(KEY_BEAM_ENABLED), true);
        beamOcclusionGpu = parseOcclusionMode(values.get(KEY_BEAM_OCCLUSION_MODE), true);
        beamGridSize = sanitizeGridSize((int) parseFloat(values.get(KEY_BEAM_GRID_SIZE), DEFAULT_GRID_SIZE));
        beamIntensity = clamp(parseFloat(values.get(KEY_BEAM_INTENSITY), 1.0f), 0.1f, 3.0f, 1.0f);
        setBeamSoftness(parseFloat(values.get("beam.softness"), .38f));
        setBeamFocus(parseFloat(values.get("beam.focus"), 1f));
        beamEdgeSharpness = clamp(parseFloat(values.get(KEY_BEAM_EDGE_SHARPNESS), 0.72f), 0.30f, 0.92f, 0.72f);
        beamMaxOpacity = clamp(parseFloat(values.get(KEY_BEAM_MAX_OPACITY), 0.68f), 0.20f, 0.90f, 0.68f);
        beamSurfaceLightEnabled = parseBoolean(values.get(KEY_BEAM_SURFACE_LIGHT_ENABLED), true);
        beamSurfaceLightIntensity = clamp(
                parseFloat(values.get(KEY_BEAM_SURFACE_LIGHT_INTENSITY), 1.0f), 0.0f, 3.0f, 1.0f);
        beamEntityOcclusionEnabled = parseBoolean(values.get(KEY_BEAM_ENTITY_OCCLUSION), true);
    }

    private static void readOptics(Map<String, String> values) {
        setReflection(parseBoolean(values.get("optics.reflection"), true));
        setPbr(parseBoolean(values.get("optics.pbr"), true));
        setForceLab(parseBoolean(values.get("optics.forceLab"), false));
        setNormals(parseBoolean(values.get("optics.normals"), true));
        setNormalStrength(parseFloat(values.get("optics.normalStrength"), 1.0f));
        setRoughness(parseBoolean(values.get("optics.roughness"), true));
        setBeamMirror(parseBoolean(values.get("optics.beamMirror"), true));
        setMetalTint(parseBoolean(values.get("optics.metalTint"), true));
        setFresnel(parseBoolean(values.get("optics.fresnel"), true));
        setHeight(parseBoolean(values.get("optics.height"), false));
        setFallback(parseBoolean(values.get("optics.fallback"), true));
        beamRefractionEnabled = parseBoolean(values.get(KEY_BEAM_REFRACTION_ENABLED), true);
        beamWaterScatterBoost = clamp(
                parseFloat(values.get(KEY_BEAM_WATER_SCATTER_BOOST), 1.65f), 1.0f, 3.5f, 1.65f);
        beamOpticalRays = sanitizeOpticalRays(
                (int) parseFloat(values.get(KEY_BEAM_OPTICAL_RAYS), DEFAULT_OPTICAL_RAYS));
    }

    private static void readStarburst(Map<String, String> values) {
        starburstEnabled = parseBoolean(values.get(KEY_STARBURST_ENABLED), true);
        starburstApertureBlades = sanitizeBlades(
                (int) parseFloat(values.get(KEY_STARBURST_APERTURE_BLADES), DEFAULT_APERTURE_BLADES));
        starburstIntensity = clamp(parseFloat(values.get(KEY_STARBURST_INTENSITY), 0.85f), 0.10f, 2.50f, 0.85f);
        starburstLength = clamp(parseFloat(values.get(KEY_STARBURST_LENGTH), 1.00f), 0.40f, 2.00f, 1.00f);
        starburstMinBrightness = clamp(parseFloat(values.get(KEY_STARBURST_MIN_BRIGHTNESS), 12.0f), 0.0f, 15.0f, 12.0f);
        starburstMaxWorldRadius = clamp(parseFloat(values.get(KEY_STARBURST_MAX_WORLD_RADIUS), 0.48f), 0.15f, 1.20f, 0.48f);
        starburstMaxScreenPx = clamp(parseFloat(values.get(KEY_STARBURST_MAX_SCREEN_PX), 26.0f), 8.0f, 80.0f, 26.0f);
        starburstWorldBlocksEnabled = parseBoolean(values.get(KEY_STARBURST_WORLD_BLOCKS), true);
    }

    private static void readBloomAndFireworks(Map<String, String> values) {
        bloomEnabled = parseBoolean(values.get(KEY_BLOOM_ENABLED), true);
        // Inherit the previous shared optics switches when upgrading a 4.0.10 config.
        setLaserReflection(parseBoolean(values.get("laser.reflection"), reflection));
        setLaserRefraction(parseBoolean(values.get("laser.refraction"), beamRefractionEnabled));
        setLaserMaxReflections(Math.round(clamp(parseFloat(values.get("laser.maxReflections"), 12f), 0f, 64f, 12f)));
        setLaserSpread(parseFloat(values.get("laser.spread"), 1f));
        setLaserHaloStrength(parseFloat(values.get("laser.haloStrength"), 1f));
        setLaserCoreIntensity(parseFloat(values.get(KEY_LASER_CORE), DEFAULT_LASER_CORE));
        bloomLaserHaloEnabled = parseBoolean(values.get(KEY_BLOOM_LASER_HALO), true);
        bloomWorldBlockHaloEnabled = parseBoolean(values.get(KEY_BLOOM_WORLD_BLOCK_HALO), true);
        boolean legacyFireworks = parseBoolean(values.get("fireworks.enabled"), true);
        fireworkHaloEnabled = parseBoolean(values.get(KEY_FIREWORK_HALO), legacyFireworks);
        fireworkStarsEnabled = parseBoolean(values.get(KEY_FIREWORK_STARS), legacyFireworks);
        bloomMinBrightness = clamp(parseFloat(values.get(KEY_BLOOM_MIN_BRIGHTNESS), 8.0f), 0.0f, 15.0f, 8.0f);
        bloomStrength = clamp(parseFloat(values.get(KEY_BLOOM_STRENGTH), 1.0f), 0.0f, 8.0f, 1.0f);
        bloomRadius = clamp(parseFloat(values.get(KEY_BLOOM_RADIUS), 1.0f), 0.0f, 8.0f, 1.0f);
        bloomGamma = clamp(parseFloat(values.get(KEY_BLOOM_GAMMA), 1.5f), 0.1f, 8.0f, 1.5f);
        bloomResolutionScale = clamp(parseFloat(values.get(KEY_BLOOM_RESOLUTION_SCALE), 0.5f), 0.125f, 1.0f, 0.5f);
    }

    private static void readVehicles(Map<String, String> values) {
        flymeEnabled = parseBoolean(values.get(KEY_FLYME_ENABLED), true);
        flymeBeamIntensity = clamp(parseFloat(values.get(KEY_FLYME_BEAM_INTENSITY), 1.0f), 0.0f, 8.0f, 1.0f);
        flymeFlareIntensity = clamp(parseFloat(values.get(KEY_FLYME_FLARE_INTENSITY), 1.0f), 0.0f, 8.0f, 1.0f);
        flymeFlareScale = clamp(parseFloat(values.get(KEY_FLYME_FLARE_SCALE), 1.0f), 0.25f, 4.0f, 1.0f);
        wingVapor = parseBoolean(values.get("flyme.wingVapor"), true);
        activePreset = Preset.parse(values.get(KEY_PRESET_ACTIVE));
        flymeTrailEnabled = parseBoolean(values.get(KEY_FLYME_TRAIL_ENABLED), true);
        flymeGroundEffectsEnabled = parseBoolean(values.get(KEY_FLYME_GROUND_EFFECTS_ENABLED), true);
        headlightSteering = parseBoolean(values.get(KEY_HEADLIGHT_STEERING), false);
        setHeadlightSteeringAngle(parseFloat(values.get(KEY_HEADLIGHT_STEERING_ANGLE), DEFAULT_HEADLIGHT_ANGLE));
        setUnderglowSpread(parseFloat(values.get(KEY_UNDERGLOW_SPREAD), DEFAULT_UNDERGLOW_SPREAD));
        setUnderglowIntensity(parseFloat(values.get(KEY_UNDERGLOW_INTENSITY), DEFAULT_UNDERGLOW_INTENSITY));
        setHeadlightIntensity(parseFloat(values.get(KEY_HEADLIGHT_INTENSITY), DEFAULT_HEADLIGHT_INTENSITY));
        setHeadlightSpread(parseFloat(values.get(KEY_HEADLIGHT_SPREAD), DEFAULT_HEADLIGHT_SPREAD));
        flymeSkidMarksEnabled = parseBoolean(values.get(KEY_FLYME_SKID_ENABLED), true);
        flymeTireTracksEnabled = parseBoolean(values.get(KEY_FLYME_TRACKS_ENABLED), flymeSkidMarksEnabled);
        flymeSkidIntensity = clamp(parseFloat(values.get(KEY_FLYME_SKID_INTENSITY), 1.0f), 0.20f, 2.00f, 1.0f);
        flymeSkidLifetimeSec = clamp(parseFloat(values.get(KEY_FLYME_SKID_LIFETIME), 34.0f), 10.0f, 60.0f, 34.0f);
        flymeTireSmokeIntensity = clamp(parseFloat(values.get(KEY_FLYME_TIRE_SMOKE_INTENSITY), 1.0f), 0.00f, 2.00f, 1.0f);
        flymeTireSmokeSpread = clamp(parseFloat(values.get(KEY_FLYME_TIRE_SMOKE_SPREAD), 1.0f), 0.50f, 2.00f, 1.0f);
        flymeRoadDustIntensity = clamp(parseFloat(values.get(KEY_FLYME_ROAD_DUST_INTENSITY), 1.0f), 0.00f, 2.00f, 1.0f);
        flymeTaillightTrailEnabled = parseBoolean(values.get(KEY_FLYME_TAILLIGHT_TRAIL), true);
        flymeTaillightTrailIntensity = clamp(parseFloat(values.get(KEY_FLYME_TAILLIGHT_TRAIL_INTENSITY), 1.0f), 0.20f, 2.50f, 1.0f);
        flymeTaillightTrailLength = clamp(parseFloat(values.get(KEY_FLYME_TAILLIGHT_TRAIL_LENGTH), 1.0f), 0.30f, 2.50f, 1.0f);
        flymeTrailIntensity = clamp(parseFloat(values.get(KEY_FLYME_TRAIL_INTENSITY), 1.0f), 0.20f, 2.50f, 1.0f);
        flymeTrailWidth = clamp(parseFloat(values.get(KEY_FLYME_TRAIL_WIDTH), 1.0f), 0.40f, 2.50f, 1.0f);
        flymeTrailLength = clamp(parseFloat(values.get(KEY_FLYME_TRAIL_LENGTH), 1.25f), 0.40f, 4.00f, 1.25f);
        flymeContrailAmount = clamp(parseFloat(values.get(KEY_FLYME_CONTRAIL_AMOUNT), 1.0f), 0.0f, 2.00f, 1.0f);
        flymeJetFlameEnabled = parseBoolean(values.get(KEY_FLYME_JET_FLAME_ENABLED), true);
        flymeJetFlameIntensity = clamp(parseFloat(values.get(KEY_FLYME_JET_FLAME_INTENSITY), 1.0f), 0.20f, 2.50f, 1.0f);
        flymeJetFlameLength = clamp(parseFloat(values.get(KEY_FLYME_JET_FLAME_LENGTH), 1.0f), 0.50f, 2.00f, 1.0f);
    }

    private static void writeFile(Path path) throws IOException {
        Files.createDirectories(path.getParent());
        StringBuilder out = new StringBuilder();
        out.append("# Clair de Mcoo configuration (client-only; edits hot-reload within 1s)\n")
                .append("# beam.enabled: master switch for the Iris volumetric searchlight beam path\n")
                .append("# beam.occlusionMode: gpu (3D voxel DDA, default) | cpu (legacy 2D disk rays)\n")
                .append("# beam.gridSize: disk ray grid per cone (16 / 32 / 64 / 128; 64 = default, 128 = 16384 rays)\n")
                .append("# beam.intensity: beam radiance multiplier (0.1 .. 3.0)\n")
                .append("# beam.softness: added feather inside beam boundary (0 .. 1)\n")
                .append("# beam.focus: center hotspot strength (0 .. 2); does not affect lasers\n")
                .append("# beam.edgeSharpness: rim start of the spotlight falloff (0.30 .. 0.92)\n")
                .append("# beam.maxOpacity: Beer-Lambert transmission cap (0.20 .. 0.90)\n")
                .append("# beam.surfaceLightEnabled: deferred spotlight pseudo-illumination on walls/ground\n")
                .append("# beam.surfaceLightIntensity: spot light strength (0.0 .. 3.0)\n")
                .append("# beam.entityOcclusionEnabled: analytic entity (player/mob/vehicle) ray occlusion,\n")
                .append("#   GPU 3D DDA and CPU 2D paths both honour it\n")
                .append("# beam.refractionEnabled: Snell refraction / Fresnel reflection in water & glass\n")
                .append("# beam.waterScatterBoost: underwater volumetric scattering multiplier (1.0 .. 3.5)\n")
                .append("# beam.opticalRays: base rays (64 fixed / 144 or 256 adapt up to 4x for wide beams)\n")
                .append("# starburst.enabled: camera aperture-diffraction starburst on point lights\n")
                .append("# starburst.apertureBlades: 4 / 5 / 6 / 7 / 8 / 9 (even -> N spikes, odd -> 2N spikes)\n")
                .append("# starburst.intensity: spike radiance (0.10 .. 2.50)\n")
                .append("# starburst.length: spike length multiplier (0.40 .. 2.00)\n")
                .append("# bloom.*: Block Display HDR bloom parameters\n")
                .append("# flyme.*: flymetothemcoo aircraft landing-light beam / point-light flare adaptation\n");
        out.append(KEY_BEAM_ENABLED).append('=').append(beamEnabled).append('\n');
        out.append(KEY_BEAM_OCCLUSION_MODE).append('=').append(beamOcclusionGpu ? "gpu" : "cpu").append('\n');
        out.append(KEY_BEAM_GRID_SIZE).append('=').append(beamGridSize).append('\n');
        out.append("laser.reflection=").append(laserReflection).append('\n');
        out.append("laser.refraction=").append(laserRefraction).append('\n');
        out.append("laser.maxReflections=").append(laserMaxReflections).append('\n');
        out.append("laser.spread=").append(laserSpread).append('\n');
        out.append("laser.haloStrength=").append(laserHaloStrength).append('\n');
        out.append(KEY_LASER_CORE).append('=').append(laserCoreIntensity).append('\n');
        out.append(KEY_BEAM_INTENSITY).append('=').append(beamIntensity).append('\n');
        out.append("beam.softness=").append(beamSoftness).append('\n');
        out.append("beam.focus=").append(beamFocus).append('\n');
        out.append(KEY_BEAM_EDGE_SHARPNESS).append('=').append(beamEdgeSharpness).append('\n');
        out.append(KEY_BEAM_MAX_OPACITY).append('=').append(beamMaxOpacity).append('\n');
        out.append(KEY_BEAM_SURFACE_LIGHT_ENABLED).append('=').append(beamSurfaceLightEnabled).append('\n');
        out.append(KEY_BEAM_SURFACE_LIGHT_INTENSITY).append('=').append(beamSurfaceLightIntensity).append('\n');
        out.append(KEY_BEAM_ENTITY_OCCLUSION).append('=').append(beamEntityOcclusionEnabled).append('\n');
        out.append("optics.reflection").append('=').append(reflection).append('\n');
        out.append("optics.pbr").append('=').append(pbr).append('\n');
        out.append("optics.forceLab").append('=').append(forceLab).append('\n');
        out.append("optics.normals").append('=').append(normals).append('\n');
        out.append("optics.normalStrength").append('=').append(normalStrength).append('\n');
        out.append("optics.roughness").append('=').append(roughness).append('\n');
        out.append("optics.beamMirror").append('=').append(beamMirror).append('\n');
        out.append("optics.metalTint").append('=').append(metalTint).append('\n');
        out.append("optics.fresnel").append('=').append(fresnel).append('\n');
        out.append("optics.height").append('=').append(height).append('\n');
        out.append("optics.fallback").append('=').append(fallback).append('\n');
        out.append(KEY_BEAM_REFRACTION_ENABLED).append('=').append(beamRefractionEnabled).append('\n');
        out.append(KEY_BEAM_WATER_SCATTER_BOOST).append('=').append(beamWaterScatterBoost).append('\n');
        out.append(KEY_BEAM_OPTICAL_RAYS).append('=').append(beamOpticalRays).append('\n');
        out.append(KEY_STARBURST_ENABLED).append('=').append(starburstEnabled).append('\n');
        out.append(KEY_STARBURST_APERTURE_BLADES).append('=').append(starburstApertureBlades).append('\n');
        out.append(KEY_STARBURST_INTENSITY).append('=').append(starburstIntensity).append('\n');
        out.append(KEY_STARBURST_LENGTH).append('=').append(starburstLength).append('\n');
        out.append(KEY_STARBURST_MIN_BRIGHTNESS).append('=').append(starburstMinBrightness).append('\n');
        out.append(KEY_STARBURST_MAX_WORLD_RADIUS).append('=').append(starburstMaxWorldRadius).append('\n');
        out.append(KEY_STARBURST_MAX_SCREEN_PX).append('=').append(starburstMaxScreenPx).append('\n');
        out.append(KEY_STARBURST_WORLD_BLOCKS).append('=').append(starburstWorldBlocksEnabled).append('\n');
        out.append(KEY_BLOOM_ENABLED).append('=').append(bloomEnabled).append('\n');
        out.append(KEY_BLOOM_LASER_HALO).append('=').append(bloomLaserHaloEnabled).append('\n');
        out.append(KEY_BLOOM_WORLD_BLOCK_HALO).append('=').append(bloomWorldBlockHaloEnabled).append('\n');
        out.append(KEY_FIREWORK_HALO).append('=').append(fireworkHaloEnabled).append('\n');
        out.append(KEY_FIREWORK_STARS).append('=').append(fireworkStarsEnabled).append('\n');
        out.append(KEY_BLOOM_MIN_BRIGHTNESS).append('=').append(bloomMinBrightness).append('\n');
        out.append(KEY_BLOOM_STRENGTH).append('=').append(bloomStrength).append('\n');
        out.append(KEY_BLOOM_RADIUS).append('=').append(bloomRadius).append('\n');
        out.append(KEY_BLOOM_GAMMA).append('=').append(bloomGamma).append('\n');
        out.append(KEY_BLOOM_RESOLUTION_SCALE).append('=').append(bloomResolutionScale).append('\n');
        out.append(KEY_FLYME_ENABLED).append('=').append(flymeEnabled).append('\n');
        out.append(KEY_FLYME_BEAM_INTENSITY).append('=').append(flymeBeamIntensity).append('\n');
        out.append(KEY_FLYME_FLARE_INTENSITY).append('=').append(flymeFlareIntensity).append('\n');
        out.append(KEY_FLYME_FLARE_SCALE).append('=').append(flymeFlareScale).append('\n');
        out.append("flyme.wingVapor=").append(wingVapor).append('\n');
        out.append(KEY_PRESET_ACTIVE).append('=').append(activePreset.name()).append('\n');
        out.append(KEY_FLYME_TRAIL_ENABLED).append('=').append(flymeTrailEnabled).append('\n');
        out.append(KEY_FLYME_GROUND_EFFECTS_ENABLED).append('=').append(flymeGroundEffectsEnabled).append('\n');
        out.append(KEY_HEADLIGHT_STEERING).append('=').append(headlightSteering).append('\n');
        out.append(KEY_HEADLIGHT_STEERING_ANGLE).append('=').append(headlightSteeringAngle).append('\n');
        out.append(KEY_HEADLIGHT_INTENSITY).append('=').append(headlightIntensity).append('\n');
        out.append(KEY_HEADLIGHT_SPREAD).append('=').append(headlightSpread).append('\n');
        out.append(KEY_UNDERGLOW_SPREAD).append('=').append(underglowSpread).append('\n');
        out.append(KEY_UNDERGLOW_INTENSITY).append('=').append(underglowIntensity).append('\n');
        out.append(KEY_FLYME_SKID_ENABLED).append('=').append(flymeSkidMarksEnabled).append('\n');
        out.append(KEY_FLYME_TRACKS_ENABLED).append('=').append(flymeTireTracksEnabled).append('\n');
        out.append(KEY_FLYME_SKID_INTENSITY).append('=').append(flymeSkidIntensity).append('\n');
        out.append(KEY_FLYME_SKID_LIFETIME).append('=').append(flymeSkidLifetimeSec).append('\n');
        out.append(KEY_FLYME_TIRE_SMOKE_INTENSITY).append('=').append(flymeTireSmokeIntensity).append('\n');
        out.append(KEY_FLYME_TIRE_SMOKE_SPREAD).append('=').append(flymeTireSmokeSpread).append('\n');
        out.append(KEY_FLYME_ROAD_DUST_INTENSITY).append('=').append(flymeRoadDustIntensity).append('\n');
        out.append(KEY_FLYME_TAILLIGHT_TRAIL).append('=').append(flymeTaillightTrailEnabled).append('\n');
        out.append(KEY_FLYME_TAILLIGHT_TRAIL_INTENSITY).append('=').append(flymeTaillightTrailIntensity).append('\n');
        out.append(KEY_FLYME_TAILLIGHT_TRAIL_LENGTH).append('=').append(flymeTaillightTrailLength).append('\n');
        out.append(KEY_FLYME_TRAIL_INTENSITY).append('=').append(flymeTrailIntensity).append('\n');
        out.append(KEY_FLYME_TRAIL_WIDTH).append('=').append(flymeTrailWidth).append('\n');
        out.append(KEY_FLYME_TRAIL_LENGTH).append('=').append(flymeTrailLength).append('\n');
        out.append(KEY_FLYME_CONTRAIL_AMOUNT).append('=').append(flymeContrailAmount).append('\n');
        out.append(KEY_FLYME_JET_FLAME_ENABLED).append('=').append(flymeJetFlameEnabled).append('\n');
        out.append(KEY_FLYME_JET_FLAME_INTENSITY).append('=').append(flymeJetFlameIntensity).append('\n');
        out.append(KEY_FLYME_JET_FLAME_LENGTH).append('=').append(flymeJetFlameLength).append('\n');
        Files.writeString(path, out.toString(), StandardCharsets.UTF_8);
    }

    private static int sanitizeGridSize(int value) {
        for (int option : GRID_OPTIONS) {
            if (option == value) {
                return value;
            }
        }
        return DEFAULT_GRID_SIZE;
    }

    private static int sanitizeOpticalRays(int value) {
        for (int option : OPTICAL_RAY_OPTIONS) {
            if (option == value) {
                return value;
            }
        }
        return DEFAULT_OPTICAL_RAYS;
    }

    private static int sanitizeBlades(int value) {
        for (int option : APERTURE_BLADES) {
            if (option == value) {
                return value;
            }
        }
        return DEFAULT_APERTURE_BLADES;
    }

    private static Path configFile() {
        return FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME);
    }

    private static void logFailure(String action, Throwable throwable) {
        if (failureLogged) {
            return;
        }
        failureLogged = true;
        McooLightIrisAddon.LOGGER.warn("附加模组配置{}失败，继续使用当前值（后续相同错误不再记录）", action, throwable);
    }
}
