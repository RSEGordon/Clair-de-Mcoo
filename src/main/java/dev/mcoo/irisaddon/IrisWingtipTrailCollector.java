package dev.mcoo.irisaddon;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * 飞机翼尖涡流拖尾轨迹收集器（**无任何 Iris / flymetothemcoo 依赖**）。
 *
 * <p>在渲染线程由 {@code FlyMeLightBridge#recordWingtipTrails} 按满帧率（60~144 FPS）
 * 写入每架飞机每个翼尖发射器的精确平滑 3D 世界坐标，彻底取代 20Hz 离散烟花粒子；
 * 同时根据飞机速度矢量旋转角速率实时估算机动过载（G 值），大拉杆/急盘旋/特技翻滚时
 * 自动增强涡流浓度与半径。</p>
 */
public final class IrisWingtipTrailCollector {
    /** 单条翼尖丝带最多保留的轨迹采样点数（支持长达 15~25 秒、跨数百格天空的尾迹云）。 */
    private static final int MAX_SAMPLES_PER_RIBBON = 480;
    /** 相邻两个固化采样点的最小间距（格）：兼顾高速曲线顺滑与超长尾迹云跨度。 */
    private static final double MIN_COMMIT_STEP_SQ = 0.35D * 0.35D;
    /** 翼尖瞬间跳变超过此距离（传送/切世界）时自动截断重开新丝带，防止拉出跨地图长线。 */
    private static final double TELEPORT_BREAK_SQ = 28.0D * 28.0D;
    /** 单帧最多活跃的翼尖丝带总数上限（防止异常实体海爆显存）。 */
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
            // 向心加速度 a = v * omega（单位：格/秒²）；25 格/秒² ≈ 2.5G 急转/拉起时拉满加成。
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
     * @param entityId     载具实体 ID
     * @param emitterIndex 发射器序号（0..N-1）
     * @param worldX       翼尖精确世界 X
     * @param worldY       翼尖精确世界 Y
     * @param worldZ       翼尖精确世界 Z
     * @param intensity    气动凝结强度（0..1.6，综合速度与 G 值）
     * @param baseRadius   翼尖初始涡核半径（格）
     * @param lifetimeSec  尾流持续时间（秒）
     * @param nowSec       单调时钟（秒）
     */
    public static void recordPoint(int entityId, int emitterIndex,
                                   double worldX, double worldY, double worldZ,
                                   float intensity, float baseRadius, float lifetimeSec,
                                   double nowSec) {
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
        ribbon.append(worldX, worldY, worldZ, intensity, baseRadius, lifetimeSec, nowSec);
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
        public float lifetimeSec;
        public double birthTimeSec;
        public float arcLength;
        /** 段 ID：重新起飞/传送后递增，渲染器不在不同段之间连线。 */
        public int segmentId;

        TrailSample(double x, double y, double z, float intensity, float baseRadius,
                    float lifetimeSec, double birthTimeSec, float arcLength, int segmentId) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.intensity = intensity;
            this.baseRadius = baseRadius;
            this.lifetimeSec = lifetimeSec;
            this.birthTimeSec = birthTimeSec;
            this.arcLength = arcLength;
            this.segmentId = segmentId;
        }
    }

    public static final class TrailRibbon {
        public final ArrayDeque<TrailSample> samples = new ArrayDeque<>(64);
        public final float seed;
        private boolean active;
        private int segmentId;
        private float totalArcLength;

        TrailRibbon(float seed) {
            this.seed = seed;
        }

        void append(double x, double y, double z, float intensity, float baseRadius,
                    float lifetimeSec, double nowSec) {
            TrailSample head = samples.peekLast();
            if (head == null || !active) {
                segmentId++;
                active = true;
                samples.addLast(new TrailSample(x, y, z, intensity, baseRadius,
                        lifetimeSec, nowSec, totalArcLength, segmentId));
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
                        lifetimeSec, nowSec, totalArcLength, segmentId));
                trimCapacity();
                return;
            }
            // 若上一个固化点离当前头点还很近，直接把“实时翼尖头点”贴到最新坐标；
            // 一旦拉开 MIN_COMMIT_STEP_SQ（或超过 40ms），固化前一点并追加新头点，确保满帧率零缝隙贴合！
            if (samples.size() >= 2) {
                // 检查倒数第二个点（如果同段）的距离
                TrailSample last = samples.pollLast();
                TrailSample prev = samples.peekLast();
                if (prev != null && prev.segmentId == last.segmentId) {
                    double pdx = x - prev.x;
                    double pdy = y - prev.y;
                    double pdz = z - prev.z;
                    double pDistSq = pdx * pdx + pdy * pdy + pdz * pdz;
                    if (pDistSq < MIN_COMMIT_STEP_SQ && (nowSec - prev.birthTimeSec) < 0.045D) {
                        float step = (float) Math.sqrt(pDistSq);
                        last.x = x;
                        last.y = y;
                        last.z = z;
                        last.intensity = intensity;
                        last.baseRadius = baseRadius;
                        last.lifetimeSec = lifetimeSec;
                        last.birthTimeSec = nowSec;
                        last.arcLength = prev.arcLength + step;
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
                    lifetimeSec, nowSec, totalArcLength, segmentId));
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
