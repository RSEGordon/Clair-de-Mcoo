package dev.mcoo.irisaddon;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * 飞机翼尖涡流 / 尾迹云轨迹收集器（**无任何 Iris / flymetothemcoo 依赖**）。
 *
 * <p>在渲染线程由 {@code FlyMeLightBridge#recordWingtipTrails} 按满帧率（60~144 FPS）
 * 写入每架飞机每个翼尖发射器的精确平滑 3D 世界坐标，并逐点记录该海拔下的尾迹云系数
 * {@code contrailFactor}（由当前光影云高度 − 20 格起平滑渐入）与实测翼展 {@code wingSpan}。</p>
 */
public final class IrisWingtipTrailCollector {
    /** 单条翼尖丝带最多保留的轨迹采样点数（配合速度自适应步长，覆盖 1500+ 格超长天际尾迹云）。 */
    private static final int MAX_SAMPLES_PER_RIBBON = 1024;
    /** 翼尖单帧瞬间跳变超过此距离（传送 / 网络瞬移）时截断重开新段，杜绝 90° 折线毛刺。 */
    private static final double TELEPORT_BREAK_SQ = 10.0D * 10.0D;
    /** 单帧最多活跃的翼尖丝带总数上限。 */
    private static final int MAX_RIBBONS = 64;

    private static final Map<Long, TrailRibbon> RIBBONS = new HashMap<>();
    private static final Map<Integer, FlightKinematics> KINEMATICS = new HashMap<>();
    private static volatile boolean stageReady;
    private static double lastNowSec;

    private IrisWingtipTrailCollector() {
    }

    public static void setStageReady(boolean ready) {
        stageReady = ready;
    }

    public static boolean stageReady() {
        return stageReady;
    }

    /**
     * 每帧由载具渲染调用，根据速度方向角速率计算平滑机动过载加成 {@code [0, 1]}。
     */
    public static float updateManeuverBoost(int entityId, float vx, float vy, float vz, double nowSec) {
        double speed = Math.sqrt((double) vx * vx + (double) vy * vy + (double) vz * vz) * 20.0D;
        if (speed < 4.0D) {
            FlightKinematics k = KINEMATICS.get(entityId);
            if (k != null) {
                k.smoothedBoost *= 0.85F;
                k.lastSeenSec = nowSec;
            }
            return 0.0F;
        }
        double inv = 1.0D / (speed / 20.0D);
        double dx = vx * inv;
        double dy = vy * inv;
        double dz = vz * inv;

        FlightKinematics kin = KINEMATICS.computeIfAbsent(entityId, id -> new FlightKinematics(dx, dy, dz, nowSec));
        double dt = nowSec - kin.lastUpdateSec;
        if (dt > 0.002D && dt < 0.5D) {
            double dot = Math.max(-1.0D, Math.min(1.0D, kin.dirX * dx + kin.dirY * dy + kin.dirZ * dz));
            double angleRad = Math.acos(dot);
            double centripetal = speed * (angleRad / dt);
            float instant = (float) Math.max(0.0D, Math.min(1.0D, (centripetal - 4.0D) / 22.0D));
            float alpha = (float) Math.min(1.0D, dt * 8.0D);
            kin.smoothedBoost = kin.smoothedBoost + (instant - kin.smoothedBoost) * alpha;
            kin.dirX = dx;
            kin.dirY = dy;
            kin.dirZ = dz;
            kin.lastUpdateSec = nowSec;
        } else if (dt >= 0.5D) {
            kin.dirX = dx;
            kin.dirY = dy;
            kin.dirZ = dz;
            kin.smoothedBoost = 0.0F;
            kin.lastUpdateSec = nowSec;
        }
        kin.lastSeenSec = nowSec;
        return kin.smoothedBoost;
    }

    /**
     * 记录一帧的翼尖采样点。
     *
     * @param entityId       载具实体 ID
     * @param emitterIndex   发射器序号（0..N-1）
     * @param worldX         翼尖精确世界 X
     * @param worldY         翼尖精确世界 Y
     * @param worldZ         翼尖精确世界 Z
     * @param speedMps       当前空速（格/秒），用于自适应固化间距，高速巡航绝不提前裁尾
     * @param intensity      气动凝结强度（0..1.8）
     * @param baseRadius     翼尖初始涡核半径（格）
     * @param wingSpan       实测左右翼尖跨度（格），用于决定尾迹云膨胀后的真实云团宽度
     * @param contrailFactor 当前海拔的尾迹云系数（0 = 云高以下 20m 纯扰流；1 = 完整高空尾迹云）
     * @param lifetimeSec    尾流/尾迹云持续时间（秒）
     * @param nowSec         单调时钟（秒）
     */
    public static void recordPoint(int entityId, int emitterIndex,
                                   double worldX, double worldY, double worldZ,
                                   double speedMps, float intensity, float baseRadius,
                                   float wingSpan, float contrailFactor,
                                   float lifetimeSec, double nowSec) {
        if (!stageReady || !Double.isFinite(worldX) || !Double.isFinite(worldY) || !Double.isFinite(worldZ)) {
            return;
        }
        if (!(intensity > 0.01F) || !(lifetimeSec > 0.05F)) {
            return;
        }
        lastNowSec = nowSec;
        long key = (((long) entityId) << 12) | (emitterIndex & 0xFFF);
        TrailRibbon ribbon = RIBBONS.get(key);
        if (ribbon == null) {
            if (RIBBONS.size() >= MAX_RIBBONS) {
                return;
            }
            float seed = ((entityId * 37 + emitterIndex * 131) & 1023) * 0.0613F;
            ribbon = new TrailRibbon(seed);
            RIBBONS.put(key, ribbon);
        }
        ribbon.append(worldX, worldY, worldZ, speedMps, intensity, baseRadius,
                wingSpan, contrailFactor, lifetimeSec, false, 0xFFFFFF, nowSec);
    }

    /**
     * 记录一帧的飞机表演拉烟采样点（任意海拔即时出烟，支持外观面板自定义 RGB 颜色）。
     */
    public static void recordSmokePoint(int keyId, int emitterIndex,
                                        double worldX, double worldY, double worldZ,
                                        double speedMps, float intensity, float baseRadius,
                                        float wingSpan, float lifetimeSec, int smokeRgb, double nowSec) {
        if (!stageReady || !Double.isFinite(worldX) || !Double.isFinite(worldY) || !Double.isFinite(worldZ)) {
            return;
        }
        if (!(intensity > 0.01F) || !(lifetimeSec > 0.05F)) {
            return;
        }
        lastNowSec = nowSec;
        long key = (((long) keyId) << 12) | (emitterIndex & 0xFFF);
        TrailRibbon ribbon = RIBBONS.get(key);
        if (ribbon == null) {
            if (RIBBONS.size() >= MAX_RIBBONS) {
                return;
            }
            float seed = ((keyId * 37 + emitterIndex * 131) & 1023) * 0.0613F;
            ribbon = new TrailRibbon(seed);
            RIBBONS.put(key, ribbon);
        }
        ribbon.append(worldX, worldY, worldZ, speedMps, intensity, baseRadius,
                wingSpan, 1.0F, lifetimeSec, true, smokeRgb & 0xFFFFFF, nowSec);
    }

    /** 标记某翼尖本帧未达到速度阈值（不新加点，让已有尾流自然消散并在再次加速时开启新段）。 */
    public static void breakTrail(int entityId, int emitterIndex) {
        long key = (((long) entityId) << 12) | (emitterIndex & 0xFFF);
        TrailRibbon ribbon = RIBBONS.get(key);
        if (ribbon != null) {
            ribbon.active = false;
        }
    }

    /** 清理全部已过期采样点与空丝带；每帧渲染前调用一次。 */
    public static void prune(double nowSec) {
        lastNowSec = nowSec;
        Iterator<TrailRibbon> it = RIBBONS.values().iterator();
        while (it.hasNext()) {
            TrailRibbon ribbon = it.next();
            ribbon.prune(nowSec);
            if (ribbon.samples.isEmpty()) {
                it.remove();
            }
        }
        if (!KINEMATICS.isEmpty()) {
            KINEMATICS.values().removeIf(k -> nowSec - k.lastSeenSec > 5.0D);
        }
    }

    public static Collection<TrailRibbon> ribbons() {
        return RIBBONS.values();
    }

    public static boolean isEmpty() {
        return RIBBONS.isEmpty();
    }

    public static double nowSeconds() {
        return System.nanoTime() * 1.0E-9D;
    }

    public static double lastNowSeconds() {
        return lastNowSec > 0.0D ? lastNowSec : nowSeconds();
    }

    public static void clear() {
        RIBBONS.clear();
        KINEMATICS.clear();
        lastNowSec = 0.0D;
    }

    public static final class TrailSample {
        public double x;
        public double y;
        public double z;
        public float intensity;
        public float baseRadius;
        public float wingSpan;
        public float contrailFactor;
        public float lifetimeSec;
        public double birthTimeSec;
        public float arcLength;
        /** 段 ID：重新起飞/传送后递增，渲染器不在不同段之间连线。 */
        public int segmentId;
        /** 是否为飞机表演拉烟（任意海拔即时出烟 + 自定义颜色）。 */
        public boolean smokeMode;
        /** 拉烟 24-bit RGB 颜色（普通尾迹云为 0xFFFFFF）。 */
        public int smokeRgb;

        TrailSample(double x, double y, double z, float intensity, float baseRadius,
                    float wingSpan, float contrailFactor, float lifetimeSec,
                    double birthTimeSec, float arcLength, int segmentId,
                    boolean smokeMode, int smokeRgb) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.intensity = intensity;
            this.baseRadius = baseRadius;
            this.wingSpan = wingSpan;
            this.contrailFactor = contrailFactor;
            this.lifetimeSec = lifetimeSec;
            this.birthTimeSec = birthTimeSec;
            this.arcLength = arcLength;
            this.segmentId = segmentId;
            this.smokeMode = smokeMode;
            this.smokeRgb = smokeRgb;
        }
    }

    public static final class TrailRibbon {
        public final ArrayDeque<TrailSample> samples = new ArrayDeque<>(128);
        public final float seed;
        private boolean active;
        private int segmentId;
        private float totalArcLength;

        TrailRibbon(float seed) {
            this.seed = seed;
        }

        void append(double x, double y, double z, double speedMps, float intensity, float baseRadius,
                    float wingSpan, float contrailFactor, float lifetimeSec,
                    boolean smokeMode, int smokeRgb, double nowSec) {
            TrailSample head = samples.peekLast();
            if (head == null || !active) {
                segmentId++;
                active = true;
                samples.addLast(new TrailSample(x, y, z, intensity, baseRadius,
                        wingSpan, contrailFactor, lifetimeSec, nowSec, totalArcLength, segmentId,
                        smokeMode, smokeRgb));
                trimCapacity();
                return;
            }
            double dx = x - head.x;
            double dy = y - head.y;
            double dz = z - head.z;
            double distSq = dx * dx + dy * dy + dz * dz;
            if (distSq > TELEPORT_BREAK_SQ) {
                segmentId++;
                samples.addLast(new TrailSample(x, y, z, intensity, baseRadius,
                        wingSpan, contrailFactor, lifetimeSec, nowSec, totalArcLength, segmentId,
                        smokeMode, smokeRgb));
                trimCapacity();
                return;
            }
            // 速度自适应步长：表演拉烟用更密步长以贴合紧凑特技筋斗/横滚；高空尾迹云按 speed*0.025 固点。
            double minStep = smokeMode
                    ? Math.max(0.28D, Math.min(1.1D, speedMps * 0.018D))
                    : Math.max(0.35D, Math.min(1.8D, speedMps * 0.025D));
            double minStepSq = minStep * minStep;
            if (samples.size() >= 2) {
                TrailSample last = samples.pollLast();
                TrailSample prev = samples.peekLast();
                if (prev != null && prev.segmentId == last.segmentId) {
                    double pdx = x - prev.x;
                    double pdy = y - prev.y;
                    double pdz = z - prev.z;
                    double pDistSq = pdx * pdx + pdy * pdy + pdz * pdz;
                    if (pDistSq < minStepSq && (nowSec - prev.birthTimeSec) < 0.05D) {
                        float step = (float) Math.sqrt(pDistSq);
                        last.x = x;
                        last.y = y;
                        last.z = z;
                        last.intensity = intensity;
                        last.baseRadius = baseRadius;
                        last.wingSpan = wingSpan;
                        last.contrailFactor = contrailFactor;
                        last.lifetimeSec = lifetimeSec;
                        last.birthTimeSec = nowSec;
                        last.arcLength = prev.arcLength + step;
                        last.smokeMode = smokeMode;
                        last.smokeRgb = smokeRgb;
                        totalArcLength = last.arcLength;
                        samples.addLast(last);
                        return;
                    }
                }
                samples.addLast(last);
            }
            float step = (float) Math.sqrt(distSq);
            totalArcLength += step;
            samples.addLast(new TrailSample(x, y, z, intensity, baseRadius,
                    wingSpan, contrailFactor, lifetimeSec, nowSec, totalArcLength, segmentId,
                    smokeMode, smokeRgb));
            trimCapacity();
        }

        void prune(double nowSec) {
            while (!samples.isEmpty()) {
                TrailSample oldest = samples.peekFirst();
                if (nowSec - oldest.birthTimeSec > oldest.lifetimeSec) {
                    samples.pollFirst();
                } else {
                    break;
                }
            }
            if (samples.isEmpty()) {
                active = false;
            }
        }

        private void trimCapacity() {
            while (samples.size() > MAX_SAMPLES_PER_RIBBON) {
                samples.pollFirst();
            }
        }
    }

    private static final class FlightKinematics {
        double dirX;
        double dirY;
        double dirZ;
        double lastUpdateSec;
        double lastSeenSec;
        float smoothedBoost;

        FlightKinematics(double dirX, double dirY, double dirZ, double nowSec) {
            this.dirX = dirX;
            this.dirY = dirY;
            this.dirZ = dirZ;
            this.lastUpdateSec = nowSec;
            this.lastSeenSec = nowSec;
        }
    }
}
