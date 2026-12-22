package dev.mcoo.irisaddon;

import java.util.ArrayList;
import java.util.List;

/**
 * 本帧载具、方块、展示实体和烟花的点光源候选队列（无 Iris / FlyMe 依赖）。
 *
 * <p>{@code VehicleLightRenderer$LightPass#submitFlare} 在 Iris 光影开启时不再把灯画成
 * 3D 平面圆片（那个圆片会被机翼/机身/垂尾硬裁切，出现半月形硬边），而是由
 * {@code VehicleLightIrisMixin} 把每颗灯转成这里的候选；真正的屏幕空间光晕由
 * {@link IrisPointLightRenderer} 在 {@code IrisStageHooks#onAfterFinalPass} 里绘制。</p>
 *
 * <h2>坐标空间</h2>
 * <p>位置一律是<b>相机相对</b>坐标（相机在原点）。{@code flymetothemcoo} 的
 * {@code poseMatrix} 恰好就是“模型局部 → 相机相对”矩阵（其
 * {@code LightCameraAnchor.inverseOrigin} 用 {@code pose^-1} 求相机在局部空间的位置可以证明），
 * 所以这里直接保存 {@code pose * localPos}，绘制时无需再减去相机世界坐标，精度最好。</p>
 *
 * <h2>方向性衰减</h2>
 * <p>{@code axis} 是灯在<b>相机相对/世界</b>空间里的朝向（由 pose 的线性部分旋转得到）。
 * {@code submitFlare} 原逻辑是
 * {@code intensity = brightness * pow(dot(axis, towardCamera), 0.6) * (1 + 0.6 * darkness)}，
 * 只对朝向相机的一面可见：驾驶室仪表灯只朝驾驶室方向亮、尾灯朝后亮、全向灯 360° 可见。
 * 这个衰减在登记候选时按同一公式算好，避免逐帧重复。</p>
 */
public final class IrisPointLightCollector {
    /**
     * 一颗点光源。保留各版本构造器；内部调用用来源工厂明确指定光晕、星芒和尺寸策略。
     *
     * @param x,y,z          相机相对坐标（格）
     * @param axisX/Y/Z      世界空间朝向（单位向量，仅用于诊断与后续扩展）
     * @param halfWidth      世界空间水平半宽（格）——原版 flare 半宽 × {@code FLARE_SIZE_SCALE} × 配置缩放
     * @param halfHeight     世界空间垂直半高（格）
     * @param r,g,b          灯色（0..1）
     * @param intensity      已含方向性衰减与原版亮度曲线的强度（0..1）× 配置强度
     * @param starburstWeight 光圈星芒权重（0 = 不产生星芒；座舱微小指示灯为 0）
     * @param starburstOnly   {@code true} = 小发光 BlockDisplay：只叠星芒，光晕交给 Bloom
     */
    public record PointLight(float x, float y, float z,
                             float axisX, float axisY, float axisZ,
                             float halfWidth, float halfHeight,
                             float r, float g, float b, float intensity,
                             float starburstWeight, boolean starburstOnly,
                             boolean applySizeThreshold,
                              boolean areaLamp, long sourceId, boolean firework) {
        static PointLight firework(long id, float x, float y, float z, float radius,
                                   float r, float g, float b, float intensity, float star) {
            return new PointLight(x, y, z, 0, 0, 1, radius, radius, r, g, b, intensity,
                    star, false, false, false, id, true);
        }

        static PointLight display(long id, float x, float y, float z, float radius,
                                  float r, float g, float b, float intensity) {
            return new PointLight(x, y, z, 0, 0, 1, radius, radius, r, g, b, intensity,
                    1, true, true, false, id);
        }

        static PointLight world(long id, float x, float y, float z, float radius,
                                float r, float g, float b, float intensity, float star) {
            return new PointLight(x, y, z, 0, 1, 0, radius, radius, r, g, b, intensity,
                    star, false, true, false, id);
        }

        static PointLight vehicle(long id, float x, float y, float z, float axisX, float axisY, float axisZ,
                                  float halfWidth, float halfHeight, float r, float g, float b,
                                  float intensity, float star, boolean areaLamp) {
            return new PointLight(x, y, z, axisX, axisY, axisZ, halfWidth, halfHeight, r, g, b,
                    intensity, star, false, false, areaLamp, id);
        }

        ClairHdrApiV2.Kind kind() {
            if (firework) return ClairHdrApiV2.Kind.FIREWORK;
            if (starburstOnly) return ClairHdrApiV2.Kind.DISPLAY;
            return applySizeThreshold ? ClairHdrApiV2.Kind.WORLD : ClairHdrApiV2.Kind.VEHICLE;
        }

        public PointLight(float x, float y, float z, float axisX, float axisY, float axisZ,
                          float halfWidth, float halfHeight, float r, float g, float b, float intensity,
                          float starburstWeight, boolean starburstOnly, boolean applySizeThreshold,
                          boolean areaLamp, long sourceId) {
            this(x,y,z,axisX,axisY,axisZ,halfWidth,halfHeight,r,g,b,intensity,starburstWeight,
                    starburstOnly,applySizeThreshold,areaLamp,sourceId,false);
        }
        public PointLight(float x, float y, float z, float axisX, float axisY, float axisZ,
                          float halfWidth, float halfHeight, float r, float g, float b, float intensity,
                          float starburstWeight, boolean starburstOnly, boolean applySizeThreshold, boolean areaLamp) {
            this(x,y,z,axisX,axisY,axisZ,halfWidth,halfHeight,r,g,b,intensity,starburstWeight,
                    starburstOnly,applySizeThreshold,areaLamp,0L);
        }
        public PointLight(float x, float y, float z,
                          float axisX, float axisY, float axisZ,
                          float halfWidth, float halfHeight,
                          float r, float g, float b, float intensity,
                          float starburstWeight, boolean starburstOnly,
                          boolean applySizeThreshold) {
            this(x, y, z, axisX, axisY, axisZ, halfWidth, halfHeight, r, g, b,
                    intensity, starburstWeight, starburstOnly, applySizeThreshold, false);
        }

        public PointLight(float x, float y, float z,
                          float axisX, float axisY, float axisZ,
                          float halfWidth, float halfHeight,
                          float r, float g, float b, float intensity,
                          float starburstWeight, boolean starburstOnly) {
            this(x, y, z, axisX, axisY, axisZ, halfWidth, halfHeight, r, g, b,
                    intensity, starburstWeight, starburstOnly, starburstOnly, false);
        }
    }

    private static final List<PointLight> SCATTER = new ArrayList<>();
    private static final List<PointLight> CANDIDATES = new ArrayList<>();
    private static final List<PointLight> PHOTO_DISPLAYS = new ArrayList<>();
    private static volatile boolean stageReady;
    private static int frame;

    private IrisPointLightCollector() {
    }

    public static void setStageReady(boolean ready) {
        stageReady = ready;
    }

    public static boolean stageReady() {
        return stageReady;
    }

    public static void beginFrame() {
        clear();
        frame++;
    }

    static final int CAPACITY = 4096;
    static int remainingCapacity() { return Math.max(0, CAPACITY - CANDIDATES.size()); }

    // FireworkLights already bounds both lists. Append after world selection so a
    // full airport cannot starve fireworks or lose runway lights on each burst.
    static void appendFireworks(List<PointLight> flashes, List<PointLight> sparks) {
        for (var light : flashes) CANDIDATES.add(light);
        for (var light : sparks) CANDIDATES.add(light);
    }

    static void addDisplay(PointLight light) {
        if (IrisAddonConfig.starburstEnabled()) add(light);
        else if (PHOTO_DISPLAYS.size() < CAPACITY) PHOTO_DISPLAYS.add(light);
    }

    static List<PointLight> photoLights() {
        if (PHOTO_DISPLAYS.isEmpty()) return CANDIDATES;
        List<PointLight> combined = new ArrayList<>(CANDIDATES);
        combined.addAll(PHOTO_DISPLAYS.subList(0, Math.min(remainingCapacity(), PHOTO_DISPLAYS.size())));
        return combined;
    }

    public static void add(PointLight light) {
        if (light != null && remainingCapacity() > 0) {
            CANDIDATES.add(light);
            if (!light.areaLamp()) addScatter(light);
        }
    }

    static void addScatter(PointLight light) {
        if (SCATTER.size() < 4096) SCATTER.add(light);
    }

    static List<PointLight> scatterLights() {
        return SCATTER;
    }

    public static List<PointLight> candidates() {
        return CANDIDATES;
    }

    public static int size() {
        return CANDIDATES.size();
    }

    public static int frame() {
        return frame;
    }

    public static void clear() {
        CANDIDATES.clear();
        PHOTO_DISPLAYS.clear();
        SCATTER.clear();
    }
}
