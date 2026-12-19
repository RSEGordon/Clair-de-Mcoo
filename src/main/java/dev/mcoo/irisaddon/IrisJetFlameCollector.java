package dev.mcoo.irisaddon;

import java.util.ArrayList;
import java.util.List;

/**
 * 本帧喷气式飞机喷口尾焰 / 加力马赫环候选收集器（**无任何 Iris / flymetothemcoo 依赖**）。
 *
 * <p>在渲染线程由 {@link FlyMeLightBridge} 收集每架喷气机的精确动画喷口姿态
 * （相机相对坐标、排气轴向、正交截面轴、椭圆内径、油门与加力状态），供
 * {@link IrisJetFlameRenderer} 在 {@code afterFinalPass} 阶段进行真 3D 体积光线步进渲染。</p>
 */
public final class IrisJetFlameCollector {
    private static final int MAX_FLAMES = 64;

    private static final List<JetFlame> FLAMES = new ArrayList<>();
    private static volatile boolean stageReady;

    private IrisJetFlameCollector() {
    }

    public record JetFlame(
            float camX, float camY, float camZ,
            float axisX, float axisY, float axisZ,
            float rightX, float rightY, float rightZ,
            float upX, float upY, float upZ,
            float rx, float ry,
            float length,
            float throttle,
            float afterburner,
            float timeSeconds,
            float speedMps,
            float intensity,
            float seed,
            boolean spaceship, boolean heatOnly,
            float tintR, float tintG, float tintB
    ) {
        public JetFlame(
                float camX, float camY, float camZ,
                float axisX, float axisY, float axisZ,
                float rightX, float rightY, float rightZ,
                float upX, float upY, float upZ,
                float rx, float ry,
                float length,
                float throttle,
                float afterburner,
                float timeSeconds,
                float speedMps,
                float intensity,
                float seed) {
            this(camX, camY, camZ, axisX, axisY, axisZ,
                    rightX, rightY, rightZ, upX, upY, upZ,
                    rx, ry, length, throttle, afterburner,
                    timeSeconds, speedMps, intensity, seed,
                    false, false, 1.0F, 1.0F, 1.0F);
        }
    }

    /** One shared reheat envelope per aircraft. Time follows the interpolated game clock, including pause. */
    static final class Reheat {
        private double lastTick = Double.NaN;
        private float power;

        float update(double tick, float throttle, boolean active) {
            float target = active ? Math.clamp((throttle - 0.55F) / 0.45F, 0.0F, 1.0F) : 0.0F;
            return update(tick, target);
        }

        float update(double tick, float targetIntensity) {
            float target = Math.clamp(targetIntensity, 0.0F, 1.0F);
            double dt = tick - lastTick;
            lastTick = tick;
            if (!(dt >= 0.0 && dt < 10.0)) {
                // Newly visible aircraft, replay seek or a long gap in telemetry.
                power = target;
            } else {
                float change = (float) dt / (target > power ? 4.0F : 2.0F);
                power += Math.clamp(target - power, -change, change);
            }
            return power;
        }
    }

    public static void setStageReady(boolean ready) {
        stageReady = ready;
    }

    public static boolean stageReady() {
        return stageReady;
    }

    public static void beginFrame() {
        FLAMES.clear();
    }

    public static void clear() {
        FLAMES.clear();
    }

    public static boolean isEmpty() {
        return FLAMES.isEmpty();
    }

    public static List<JetFlame> flames() {
        return FLAMES;
    }

    public static void add(JetFlame flame) {
        if (!stageReady || flame == null || FLAMES.size() >= MAX_FLAMES) {
            return;
        }
        if (!(flame.rx > 0.02F) || !(flame.ry > 0.02F) || !(flame.length > 0.05F) || !(flame.intensity > 0.01F)) {
            return;
        }
        FLAMES.add(flame);
    }
}
