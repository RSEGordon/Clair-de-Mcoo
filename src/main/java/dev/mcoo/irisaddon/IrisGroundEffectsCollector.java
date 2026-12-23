package dev.mcoo.irisaddon;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * v2.1.0 — 地面载具轮胎物理特效采集与模拟（零 Iris / 零 flymetothemcoo 依赖）。
 *
 * <p>集中管理三套地面载具真实轮胎特效：</p>
 * <ul>
 *   <li><b>持久地面刹车印 / 漂移轮胎印（Skid Marks）</b>：手刹滑移、漂移、重刹或原地烧胎时，
 *       在真实四轮/后轮触地位置连续铺设带胎纹的深黑橡胶印记（松散路面自动转为压实暗色车辙），
 *       保留 {@value #SKID_LIFETIME_SEC} 秒后平滑淡出；</li>
 *   <li><b>原地烧胎 &amp; 漂移后轮体积浓烟（Burnout / Drift Smoke）</b>：替代原版生硬篝火粒子，
 *       直接从驱动后轮接地点向车尾反方向高速喷出并翻滚膨胀、缓慢升腾消散；</li>
 *   <li><b>沙子 / 沙砾 / 16 色混凝土粉末 / 泥土 / 雪地路面扬尘（Road Dust）</b>：自动识别轮胎下方
 *       真实方块并提取对应颜料色，按车速与滑移率卷起逼真的 3D 体积扬尘云团。</li>
 * </ul>
 */
public final class IrisGroundEffectsCollector {
    public static final int MAX_SKID_SEGMENTS = 2048;
    /** 上限 280 团宽幅 3D 体积云团：更少重叠、更广扩散、GPU 负担直降 3× 以上！ */
    public static final int MAX_PUFFS = 280;
    /** 高速尾灯流光触发速度门槛（格/秒，约 97.2 km/h）。 */
    public static final float TAILLIGHT_SPEED_THRESHOLD = 27.0F;
    public static final int MAX_TAILLIGHT_RIBBONS = 64;
    public static final int MAX_TAILLIGHT_NODES = 128;

    public static final float SKID_LIFETIME_SEC = 34.0F;
    public static final float SKID_FADE_SEC = 8.0F;

    private static final float MIN_SEGMENT_DIST_SQ = 0.22F * 0.22F;
    // Physics telemetry can arrive at 10 Hz while a fast vehicle covers more
    // than 3.2 blocks between samples. Long samples are tessellated below;
    // discarding them creates the regular dashed marks seen on high-speed turns.
    private static final float MAX_SEGMENT_DIST_SQ = 8.0F * 8.0F;
    private static final float MAX_STEP_DY = 0.35F;

    private static final long ORIGIN_NANOS = System.nanoTime();
    private static volatile boolean stageReady;

    /** 环形缓冲区：一条连接两个触地点的连续斜接轮胎印带段（p0 用 right0、p1 用 right1 无缝衔接）。 */
    public static final class SkidSegment {
        public float arcStart, arcEnd, slip;
        public double x0, y0, z0;
        public double x1, y1, z1;
        public float right0X, right0Z;
        public float right1X, right1Z;
        public float halfWidth0;
        public float halfWidth1;
        public float r, g, b, alpha;
        public float birthSec;
        public float lifetimeSec;
        public boolean alive;
    }

    /** 3D 体积烧胎烟雾 / 路面扬尘云团（浮升、尾流卷吸与颗粒沉降）。 */
    public static final class VolumetricPuff {
        public double x, y, z;
        public double groundY;
        public float vx, vy, vz;
        public float radius;
        public float startRadius;
        public float maxRadius;
        public float r, g, b;
        public float peakAlpha;
        public float age;
        public float lifetime;
        public float seed;
        public float spinRate;
        public float buoyancy;
        public float drag;
        public float blockLight;
        public double tailX, tailY, tailZ;
        public boolean connected;
        public boolean atWheel;
        public double wheelX, wheelY, wheelZ;
        private long serial;
        private VolumetricPuff older;
        private long olderSerial;
        private Plume emitter;
        public boolean isDust;
        public boolean alive;
    }

    /** 松散路面的扬尘属性（按 Block 永久缓存，零每帧分配）。 */
    private record SurfaceMaterial(boolean dusty, float dustR, float dustG, float dustB,
                                   float dustScale, float skidR, float skidG, float skidB,
                                   float skidAlphaMul) {
        static final SurfaceMaterial PAVED = new SurfaceMaterial(
                false, 0.0F, 0.0F, 0.0F, 0.0F,
                0.085F, 0.084F, 0.09F, 0.84F);
        static final SurfaceMaterial GRASS = new SurfaceMaterial(false, 0, 0, 0, 0, 0.25F, 0.26F, 0.12F, 0.46F);
    }

    /** 0=FL, 1=FR, 2=RL, 3=RR. API 1.9 may also supply extra axles. */
    private static final class VehicleTrack {
        final Object proxy;
        final int mask;
        long tick;
        final int size;
        final WheelSlip[] wheels = {new WheelSlip(), new WheelSlip(), new WheelSlip(), new WheelSlip()};
        final double[] prevX, prevY, prevZ, restX, restZ, x, y, z;
        final float[] prevRightX, prevRightZ, prevHalfW, stationary, arc;
        final boolean[] hasPrev, hasPrevDir, grounded;
        final SurfaceMaterial[] materials;
        final Plume[] smoke, dust;
        VehicleTrack(Object proxy, int mask, float now) {
            this.proxy = proxy;
            this.mask = mask;
            lastSampleSec = now;
            size = Integer.SIZE - Integer.numberOfLeadingZeros(mask);
            prevX = new double[size]; prevY = new double[size]; prevZ = new double[size];
            x = new double[size]; y = new double[size]; z = new double[size];
            restX = new double[size]; restZ = new double[size];
            prevRightX = new float[size]; prevRightZ = new float[size]; prevHalfW = new float[size];
            stationary = new float[size]; arc = new float[size];
            hasPrev = new boolean[size]; hasPrevDir = new boolean[size]; grounded = new boolean[size];
            materials = new SurfaceMaterial[size];
            smoke = new Plume[size]; dust = new Plume[size];
            for (int i = 0; i < size; i++) { smoke[i] = new Plume(); dust[i] = new Plume(); }
        }

        void detach() {
            for (Plume p : smoke) p.reset();
            for (Plume p : dust) p.reset();
        }
        float prevLaunchCharge;
        float prevAbsSpeed;
        float launchSpinTimer;
        float lastSampleSec;
    }

    // One independent track per wheel and medium. Store the fractional distance
    // from the previous emission, including when a single frame spans several nodes.
    private static final class Plume {
        double x, y, z, dx, dy, dz, phase, first, step;
        SurfaceMaterial surface;
        VolumetricPuff head;
        long headSerial;

        void reset() { head = null; surface = null; phase = 0; }

        int advance(double wx, double wy, double wz, SurfaceMaterial mat, float dt, float rate, float spacing) {
            dx = wx - x; dy = wy - y; dz = wz - z;
            x = wx; y = wy; z = wz;
            double distance = Math.sqrt(dx * dx + dz * dz);
            if (surface != mat || Math.abs(dy) > 0.65 || distance > 7 || head == null
                    || !head.alive || head.serial != headSerial || head.age > .35f) {
                reset();
                surface = mat;
                first = 1; step = 0;
                return 1;
            }
            double advance = Math.max(dt * rate, distance / spacing);
            if (advance <= 0) return 0;
            step = 1 / advance;
            first = (1 - phase) * step;
            phase += advance;
            int count = (int) phase;
            phase -= count;
            return count;
        }

        void link(VolumetricPuff node) {
            node.older = head;
            node.olderSerial = headSerial;
            node.emitter = this;
            head = node;
            headSerial = node.serial;
        }
    }

    /** 单条高速尾灯流光丝带的采样节点（按时间顺序从尾部到车灯端）。 */
    public static final class TaillightNode {
        public double x, y, z;
        public float birthSec;
        public float lifetimeSec;
        public float halfWidth;
        public float r, g, b;
        public float intensity;
        public float arcLen;
        /** 段编号：刹车灯熄灭后再亮或瞬间跳变时递增，避免两段流光强行拉直线。 */
        public int segmentId;
    }

    /** 单颗尾灯对应的一条连续流光丝带。 */
    public static final class TaillightRibbon {
        public final java.util.ArrayDeque<TaillightNode> nodes = new java.util.ArrayDeque<>(MAX_TAILLIGHT_NODES);
        public double lastSampleX, lastSampleY, lastSampleZ;
        public float lastSampleSec;
        public float totalArcLen;
        public int segmentId;
        public boolean hasLast;
        double lastTanX, lastTanY, lastTanZ;
        boolean hasLastTan;
    }

    private static final SkidSegment[] SKIDS = new SkidSegment[MAX_SKID_SEGMENTS];
    private static final VolumetricPuff[] PUFFS = new VolumetricPuff[MAX_PUFFS];
    private static final Map<Long, TaillightRibbon> TAILLIGHTS = new HashMap<>();
    private static int nextSkidSlot;
    private static int nextPuffSlot;
    private static int aliveSkidCount;
    private static int alivePuffCount;
    private static int aliveTaillightRibbonCount;

    private static final Map<Integer, VehicleTrack> VEHICLES = new HashMap<>();
    private static final Map<Block, SurfaceMaterial> SURFACE_CACHE = new ConcurrentHashMap<>();
    private static final BlockPos.MutableBlockPos CURSOR = new BlockPos.MutableBlockPos();

    private static float lastStepSec = -1.0F;

    static {
        for (int i = 0; i < MAX_SKID_SEGMENTS; i++) {
            SKIDS[i] = new SkidSegment();
        }
        for (int i = 0; i < MAX_PUFFS; i++) {
            PUFFS[i] = new VolumetricPuff();
        }
    }

    private IrisGroundEffectsCollector() {
    }

    public static void setStageReady(boolean ready) {
        stageReady = ready;
    }

    public static boolean stageReady() {
        return stageReady;
    }

    public static float nowSec() {
        return (float) ((System.nanoTime() - ORIGIN_NANOS) * 1.0E-9D);
    }

    public static boolean hasActiveEffects() {
        return aliveSkidCount > 0 || alivePuffCount > 0 || aliveTaillightRibbonCount > 0;
    }

    public static java.util.Collection<TaillightRibbon> taillightRibbons() {
        return TAILLIGHTS.values();
    }

    public static int aliveTaillightRibbonCount() {
        return aliveTaillightRibbonCount;
    }

    /**
     * 高速（>= 27 m/s）尾灯流光采样：为每辆车每颗红色后尾灯记录连续平滑的 3D 轨迹节点。
     * 尾灯端永远吸附当前灯罩位置，转弯/漂移/急刹时丝滑拉出长曝光霓虹流光！
     */
    public static void sampleTaillightTrail(int entityId, int lampKey,
                                            double worldX, double worldY, double worldZ,
                                            float absSpeedMps, float lensHalfHeight,
                                            float r, float g, float b,
                                            float brightness, boolean braking) {
        if (!IrisAddonConfig.flymeEnabled() || !IrisAddonConfig.flymeTaillightTrailEnabled()) {
            return;
        }
        float now = nowSec();
        long ribbonId = (((long) entityId) << 32) ^ (lampKey & 0xFFFFFFFFL);
        TaillightRibbon ribbon = TAILLIGHTS.get(ribbonId);
        // 超过 27 m/s 点燃新丝带；减速到 22..27 m/s 时仅对已有丝带延续吸附灯罩并平滑淡出，绝不脱节！
        if (absSpeedMps < TAILLIGHT_SPEED_THRESHOLD) {
            if (ribbon == null || ribbon.nodes.isEmpty() || absSpeedMps < 22.0F) {
                return;
            }
        }
        if (ribbon == null) {
            if (TAILLIGHTS.size() >= MAX_TAILLIGHT_RIBBONS) {
                return;
            }
            ribbon = new TaillightRibbon();
            TAILLIGHTS.put(ribbonId, ribbon);
        }
        float speedFactor = clamp01((absSpeedMps - TAILLIGHT_SPEED_THRESHOLD) / 14.0F);
        float belowFade = absSpeedMps < TAILLIGHT_SPEED_THRESHOLD
                ? clamp01((absSpeedMps - 22.0F) / (TAILLIGHT_SPEED_THRESHOLD - 22.0F))
                : 1.0F;
        float intensity = (0.48F + 0.62F * speedFactor) * belowFade
                * Math.min(1.60F, brightness * (braking ? 1.40F : 1.0F))
                * Math.min(1.6F, Math.max(0.35F, IrisAddonConfig.flymeFlareIntensity()))
                * IrisAddonConfig.flymeTaillightTrailIntensity();
        // 长曝光更修长优雅：27 m/s 基础 0.60 秒，40+ m/s 基础 1.15 秒，再按用户长度倍率缩放
        float lifetime = Math.clamp((0.60F + 0.55F * speedFactor) * IrisAddonConfig.flymeTaillightTrailLength(),
                0.18F, 3.0F);
        float halfW = Math.max(0.060F, Math.min(0.16F, lensHalfHeight * 1.18F));

        if (ribbon.hasLast) {
            double dx = worldX - ribbon.lastSampleX;
            double dy = worldY - ribbon.lastSampleY;
            double dz = worldZ - ribbon.lastSampleZ;
            double distSq = dx * dx + dy * dy + dz * dz;
            if (distSq > 6.0D * 6.0D || (now - ribbon.lastSampleSec) > 0.12F) {
                // 刹车灯间歇亮灭或瞬移时开启新段，保留上一段在车后自然淡出而不拉直线！
                ribbon.segmentId++;
                ribbon.totalArcLen = 0.0F;
                ribbon.hasLast = false;
                ribbon.hasLastTan = false;
            }
        }
        if (!ribbon.hasLast || ribbon.nodes.isEmpty()) {
            if (ribbon.nodes.size() >= MAX_TAILLIGHT_NODES) {
                ribbon.nodes.pollFirst();
            }
            TaillightNode node = makeTaillightNode(worldX, worldY, worldZ, now, lifetime,
                    halfW, r, g, b, intensity, 0.0F, ribbon.segmentId);
            ribbon.nodes.addLast(node);
            ribbon.lastSampleX = worldX;
            ribbon.lastSampleY = worldY;
            ribbon.lastSampleZ = worldZ;
            ribbon.lastSampleSec = now;
            ribbon.hasLast = true;
            ribbon.hasLastTan = false;
            aliveTaillightRibbonCount = TAILLIGHTS.size();
            return;
        }

        TaillightNode head = ribbon.nodes.peekLast();
        double dx = worldX - ribbon.lastSampleX;
        double dy = worldY - ribbon.lastSampleY;
        double dz = worldZ - ribbon.lastSampleZ;
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (dist >= 0.14D) {
            double invDist = 1.0D / dist;
            double cx = dx * invDist, cy = dy * invDist, cz = dz * invDist;
            double t0x = cx, t0y = cy, t0z = cz;
            double t1x = cx, t1y = cy, t1z = cz;
            boolean curved = false;
            if (ribbon.hasLastTan) {
                double dot = ribbon.lastTanX * cx + ribbon.lastTanY * cy + ribbon.lastTanZ * cz;
                if (dot > 0.65D) {
                    t0x = ribbon.lastTanX;
                    t0y = ribbon.lastTanY;
                    t0z = ribbon.lastTanZ;
                    // 圆弧镜面反射切线 + 轻微阻尼，既还原真实弯道弧度又抑制单帧网络抖动
                    double rx = 2.0D * dot * cx - t0x;
                    double ry = 2.0D * dot * cy - t0y;
                    double rz = 2.0D * dot * cz - t0z;
                    t1x = 0.85D * rx + 0.15D * cx;
                    t1y = 0.85D * ry + 0.15D * cy;
                    t1z = 0.85D * rz + 0.15D * cz;
                    double t1Len = Math.sqrt(t1x * t1x + t1y * t1y + t1z * t1z);
                    if (t1Len > 1.0E-5D) {
                        t1x /= t1Len;
                        t1y /= t1Len;
                        t1z /= t1Len;
                    }
                    curved = dot < 0.9992D;
                }
            }
            // 仅在跨距较大或存在明显转向曲率时用 Cubic Hermite 沿真实圆弧补点，
            // 绝不在直线上强插共线点压平 Catmull-Rom 曲线，也保持 128 节点完整流光长度。
            int steps = (curved || dist > 0.28D)
                    ? Math.min(8, Math.max(1, (int) Math.ceil(dist / 0.14D)))
                    : 1;
            double fromX = ribbon.lastSampleX, fromY = ribbon.lastSampleY, fromZ = ribbon.lastSampleZ;
            float prevSec = ribbon.lastSampleSec;
            double m0x = t0x * dist, m0y = t0y * dist, m0z = t0z * dist;
            double m1x = t1x * dist, m1y = t1y * dist, m1z = t1z * dist;
            for (int step = 1; step <= steps; step++) {
                double q = step / (double) steps;
                double px, py, pz;
                if (curved && steps > 1 && step < steps) {
                    double q2 = q * q, q3 = q2 * q;
                    double h00 = 2.0D * q3 - 3.0D * q2 + 1.0D;
                    double h10 = q3 - 2.0D * q2 + q;
                    double h01 = -2.0D * q3 + 3.0D * q2;
                    double h11 = q3 - q2;
                    px = h00 * fromX + h10 * m0x + h01 * worldX + h11 * m1x;
                    py = h00 * fromY + h10 * m0y + h01 * worldY + h11 * m1y;
                    pz = h00 * fromZ + h10 * m0z + h01 * worldZ + h11 * m1z;
                } else {
                    px = fromX + dx * q;
                    py = fromY + dy * q;
                    pz = fromZ + dz * q;
                }
                float arc = ribbon.totalArcLen + (float) (dist * q);
                float birth = prevSec + (now - prevSec) * (float) q;
                if (ribbon.nodes.size() >= MAX_TAILLIGHT_NODES) {
                    ribbon.nodes.pollFirst();
                }
                ribbon.nodes.addLast(makeTaillightNode(px, py, pz, birth, lifetime,
                        halfW, r, g, b, intensity, arc, ribbon.segmentId));
            }
            ribbon.totalArcLen += (float) dist;
            ribbon.lastSampleX = worldX;
            ribbon.lastSampleY = worldY;
            ribbon.lastSampleZ = worldZ;
            ribbon.lastTanX = t1x;
            ribbon.lastTanY = t1y;
            ribbon.lastTanZ = t1z;
            ribbon.hasLastTan = true;
        } else if (head != null && head.segmentId == ribbon.segmentId) {
            head.x = worldX;
            head.y = worldY;
            head.z = worldZ;
            head.birthSec = now;
            head.lifetimeSec = lifetime;
            head.halfWidth = halfW;
            head.r = r;
            head.g = g;
            head.b = b;
            head.intensity = intensity;
        }
        ribbon.lastSampleSec = now;
        aliveTaillightRibbonCount = TAILLIGHTS.size();
    }

    /**
     * 航天器流光与尾灯共用起始速度，松油滑行时按实际速度衰减。
     */
    public static void sampleSpaceshipTrail(int entityId, int nozzleIndex,
                                            double worldX, double worldY, double worldZ,
                                            float speedMps, float nozzleRadius,
                                            float r, float g, float b,
                                            float enginePower, float boost) {
        if (!IrisAddonConfig.flymeEnabled() || !IrisAddonConfig.flymeJetFlameEnabled()) {
            return;
        }
        if (speedMps < 22.0F) {
            return;
        }
        float now = nowSec();
        int lampKey = 0x40000000 | (nozzleIndex & 0xFFFF);
        long ribbonId = (((long) entityId) << 32) ^ (lampKey & 0xFFFFFFFFL);
        TaillightRibbon ribbon = TAILLIGHTS.get(ribbonId);
        if (speedMps < TAILLIGHT_SPEED_THRESHOLD && (ribbon == null || !ribbon.hasLast
                || now - ribbon.lastSampleSec > 0.16F)) return;
        if (ribbon == null) {
            if (TAILLIGHTS.size() >= MAX_TAILLIGHT_RIBBONS) {
                return;
            }
            ribbon = new TaillightRibbon();
            TAILLIGHTS.put(ribbonId, ribbon);
        }
        float speedNorm = clamp01((speedMps - TAILLIGHT_SPEED_THRESHOLD) / 18.0F);
        float rampIn = clamp01((speedMps - 22.0F) / (TAILLIGHT_SPEED_THRESHOLD - 22.0F));
        float intensity = (0.55F + 0.72F * speedNorm + 0.55F * boost) * rampIn
                * (0.45F + 0.55F * clamp01(enginePower))
                * IrisAddonConfig.flymeJetFlameIntensity();
        float lifetime = Math.clamp((0.62F + 0.78F * speedNorm + 0.45F * boost)
                * IrisAddonConfig.flymeJetFlameLength(), 0.25F, 2.4F);
        float halfW = Math.clamp(nozzleRadius * (0.64F + 0.24F * boost), 0.12F, 0.72F);

        if (ribbon.hasLast) {
            double dx = worldX - ribbon.lastSampleX;
            double dy = worldY - ribbon.lastSampleY;
            double dz = worldZ - ribbon.lastSampleZ;
            double distSq = dx * dx + dy * dy + dz * dz;
            if (distSq > 10.0D * 10.0D || (now - ribbon.lastSampleSec) > 0.16F) {
                ribbon.segmentId++;
                ribbon.totalArcLen = 0.0F;
                ribbon.hasLast = false;
            }
        }
        if (!ribbon.hasLast || ribbon.nodes.isEmpty()) {
            if (ribbon.nodes.size() >= MAX_TAILLIGHT_NODES) {
                ribbon.nodes.pollFirst();
            }
            ribbon.nodes.addLast(makeTaillightNode(worldX, worldY, worldZ, now, lifetime,
                    halfW, r, g, b, intensity, 0.0F, ribbon.segmentId));
            ribbon.lastSampleX = worldX;
            ribbon.lastSampleY = worldY;
            ribbon.lastSampleZ = worldZ;
            ribbon.lastSampleSec = now;
            ribbon.hasLast = true;
            aliveTaillightRibbonCount = TAILLIGHTS.size();
            return;
        }

        TaillightNode head = ribbon.nodes.peekLast();
        double dx = worldX - ribbon.lastSampleX;
        double dy = worldY - ribbon.lastSampleY;
        double dz = worldZ - ribbon.lastSampleZ;
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double minStep = Math.max(0.18D, Math.min(0.65D, speedMps * 0.012D));
        if (dist >= minStep) {
            ribbon.totalArcLen += (float) dist;
            if (ribbon.nodes.size() >= MAX_TAILLIGHT_NODES) {
                ribbon.nodes.pollFirst();
            }
            ribbon.nodes.addLast(makeTaillightNode(worldX, worldY, worldZ, now, lifetime,
                    halfW, r, g, b, intensity, ribbon.totalArcLen, ribbon.segmentId));
            ribbon.lastSampleX = worldX;
            ribbon.lastSampleY = worldY;
            ribbon.lastSampleZ = worldZ;
        } else if (head != null && head.segmentId == ribbon.segmentId) {
            head.x = worldX;
            head.y = worldY;
            head.z = worldZ;
            head.birthSec = now;
            head.lifetimeSec = lifetime;
            head.halfWidth = halfW;
            head.r = clamp01(r);
            head.g = clamp01(g);
            head.b = clamp01(b);
            head.intensity = intensity;
        }
        ribbon.lastSampleSec = now;
        aliveTaillightRibbonCount = TAILLIGHTS.size();
    }

    private static TaillightNode makeTaillightNode(double x, double y, double z, float birthSec,
                                                   float lifetimeSec, float halfWidth,
                                                   float r, float g, float b,
                                                   float intensity, float arcLen, int segmentId) {
        TaillightNode n = new TaillightNode();
        n.x = x;
        n.y = y;
        n.z = z;
        n.birthSec = birthSec;
        n.lifetimeSec = lifetimeSec;
        n.halfWidth = halfWidth;
        n.r = clamp01(r);
        n.g = clamp01(g);
        n.b = clamp01(b);
        n.intensity = intensity;
        n.arcLen = arcLen;
        n.segmentId = segmentId;
        return n;
    }

    public static SkidSegment[] skids() {
        return SKIDS;
    }

    public static VolumetricPuff[] puffs() {
        return PUFFS;
    }

    public static int aliveSkidCount() {
        return aliveSkidCount;
    }

    public static int alivePuffCount() {
        return alivePuffCount;
    }

    /** 每帧采样一辆地面载具（从 ProxyModelRenderer 满帧率调用，优先使用 4 个真实渲染车轮位置）。 */
    public static void sampleGroundVehicle(ClientLevel level, int entityId, Object proxy, float partialTick,
                                           double centerX, double baseY, double centerZ,
                                           float yawDeg, float trackWidth, float wheelbase,
                                           double[] exactWX, double[] exactWY, double[] exactWZ,
                                           boolean[] exactValid,
                                           float speedMps, float steerDeg, float rollingMps,
                                           float launchCharge, boolean onGround,
                                           boolean braking, boolean handbraking,
                                           boolean drifting, boolean reversing) {
        if (level == null || !IrisAddonConfig.flymeEnabled() || !IrisAddonConfig.flymeGroundEffectsEnabled()) {
            return;
        }
        float now = nowSec();
        FlyMeWheels frame = FlyMeWheels.read(entityId, partialTick);
        VehicleTrack track = VEHICLES.get(entityId);
        if (frame == null && FlyMeWheels.available()) {
            if (track != null) { track.detach(); VEHICLES.remove(entityId); }
            return;
        }
        int mask = frame == null ? 15 : frame.mask;
        if (track == null || track.proxy != proxy || track.mask != mask || (frame != null
                && (frame.tick < track.tick || frame.tick - track.tick > 10))) {
            if (track != null) track.detach();
            track = new VehicleTrack(proxy, mask, now);
            VEHICLES.put(entityId, track);
        }
        if (frame != null) {
            track.tick = frame.tick;
            onGround = true; // Individual contacts below supersede the vehicle-wide flag.
        }
        float elapsed = now - track.lastSampleSec;
        if (!onGround || elapsed > 0.22F) {
            for (WheelSlip wheel : track.wheels) wheel.reset();
            Arrays.fill(track.hasPrev, false);
            Arrays.fill(track.hasPrevDir, false);
            Arrays.fill(track.stationary, 0);
            track.detach();
        }
        float dt = Math.max(0.0F, Math.min(0.10F, elapsed));
        track.lastSampleSec = now;
        if (dt <= 1.0E-4F) {
            return;
        }

        float absSpeed = Math.abs(speedMps);
        // 起步计时只影响烟尘，轮胎痕迹由各轮的滑移决定。
        if (track.prevLaunchCharge > 0.15F && launchCharge < track.prevLaunchCharge - 0.12F) {
            float boostDur = 1.9F * Math.max(0.45F, Math.min(1.0F, track.prevLaunchCharge));
            track.launchSpinTimer = Math.max(track.launchSpinTimer, boostDur);
        }
        float accel = (absSpeed - track.prevAbsSpeed) / dt;
        if (onGround && accel > 8.5F && absSpeed > 0.6F && absSpeed < 16.0F && !braking) {
            track.launchSpinTimer = Math.max(track.launchSpinTimer, 0.35F);
        }
        track.prevLaunchCharge = launchCharge;
        track.prevAbsSpeed = absSpeed;
        if (track.launchSpinTimer > 0.0F) {
            track.launchSpinTimer = Math.max(0.0F, track.launchSpinTimer - dt);
        }

        if (!onGround) {
            Arrays.fill(track.hasPrev, false);
            Arrays.fill(track.hasPrevDir, false);
            return;
        }

        float halfTrack = Math.max(0.45F, (trackWidth > 0.2F ? trackWidth : 1.5F) * 0.5F);
        float wb = wheelbase > 0.5F ? wheelbase : 2.8F;
        float frontZ = wb * 0.54F;
        float rearZ = -wb * 0.44F;

        double rad = Math.toRadians(yawDeg);
        double cos = Math.cos(rad);
        double sin = Math.sin(rad);
        float rightX = (float) cos;
        float rightZ = (float) sin;
        float backX = (float) sin;
        float backZ = (float) -cos;

        boolean burnout = launchCharge > 0.12F;
        boolean launchSpin = track.launchSpinTimer > 0.01F;
        boolean hardBrake = braking && absSpeed > 4.5F;
        boolean handbrakeSlide = handbraking && absSpeed > 1.0F;
        boolean driftSlide = drifting && absSpeed > 1.2F;
        boolean rearSkidding = burnout || launchSpin || driftSlide || handbrakeSlide || hardBrake;

        double[] wheelWX = track.x, wheelWY = track.y, wheelWZ = track.z;
        SurfaceMaterial[] wheelMat = track.materials;
        boolean[] wheelGrounded = track.grounded;

        for (int w = 0; w < track.size; w++) {
            if (frame != null) {
                FlyMeWheels.Contact c = frame.contacts[w];
                wheelGrounded[w] = (mask & (1 << w)) != 0 && c.grounded;
                if (!wheelGrounded[w]) continue;
                wheelWX[w] = c.x; wheelWY[w] = c.y; wheelWZ[w] = c.z;
                CURSOR.set(floorInt(c.x), floorInt(c.y - .001), floorInt(c.z));
                BlockState surface = level.getBlockState(CURSOR);
                wheelGrounded[w] = !surface.isAir() && surface.getFluidState().isEmpty();
                wheelMat[w] = classifySurface(surface.getBlock());
                continue;
            }
            double wx;
            double refY;
            double wz;
            if (exactValid != null && exactValid[w]) {
                wx = exactWX[w];
                refY = exactWY[w];
                wz = exactWZ[w];
            } else {
                double lx = (w & 1) == 0 ? -halfTrack : halfTrack, lz = w < 2 ? frontZ : rearZ;
                wx = centerX + lx * cos - lz * sin;
                refY = baseY;
                wz = centerZ + lx * sin + lz * cos;
            }
            wheelWX[w] = wx;
            wheelWZ[w] = wz;
            double surfaceY = findGroundSurfaceY(level, wx, refY, wz, CURSOR);
            if (!Double.isNaN(surfaceY)) {
                wheelWY[w] = surfaceY;
                wheelGrounded[w] = true;
                wheelMat[w] = classifySurface(level.getBlockState(CURSOR).getBlock());
            } else {
                wheelWY[w] = refY;
                wheelGrounded[w] = false;
                wheelMat[w] = SurfaceMaterial.PAVED;
            }
        }

        // ---- 1. 每个接地点只铺一层，胎纹随滑移逐渐模糊 ----
        boolean skidsOn = IrisAddonConfig.flymeSkidMarksEnabled();
        boolean tracksOn = IrisAddonConfig.flymeTireTracksEnabled();
        float skidMul = IrisAddonConfig.flymeSkidIntensity();
        float skidLife = IrisAddonConfig.flymeSkidLifetimeSec();
        for (int w = 0; w < track.size; w++) {
            boolean isRear = w >= 2;
            SurfaceMaterial mat = wheelMat[w];
            FlyMeWheels.Contact contact = frame == null ? null : frame.contacts[w];
            float slip = 0;
            if (skidsOn && wheelGrounded[w]) {
                slip = contact != null ? contact.slip : track.wheels[w].sample(wheelWX[w], wheelWZ[w], rad,
                        isRear, steerDeg, absSpeed, rollingMps, braking, handbraking, launchCharge, dt);
            } else if (contact == null) track.wheels[w].reset();
            boolean looseTrack = tracksOn && wheelGrounded[w] && (mat.dusty || mat == SurfaceMaterial.GRASS) && absSpeed > .25f;
            if (!wheelGrounded[w]) {
                track.stationary[w] = 0;
                track.hasPrev[w] = false;
                track.hasPrevDir[w] = false;
                continue;
            }
            // Keep the track anchored through a brief zero-slip telemetry
            // sample, but advance that anchor. Reusing an old position here
            // would draw a mark across the whole interval in which the wheel
            // was actually rolling without slipping.
            if (!looseTrack && slip <= 0) {
                track.stationary[w] = 0;
                if (track.hasPrev[w]) {
                    track.prevX[w] = wheelWX[w];
                    track.prevY[w] = wheelWY[w];
                    track.prevZ[w] = wheelWZ[w];
                    track.hasPrevDir[w] = false;
                } else {
                    track.prevX[w] = wheelWX[w];
                    track.prevY[w] = wheelWY[w];
                    track.prevZ[w] = wheelWZ[w];
                    track.hasPrev[w] = true;
                    track.hasPrevDir[w] = false;
                }
                continue;
            }
            float pressure = looseTrack ? .34f : 0;
            float halfWidth = contact != null ? contact.halfWidth : (isRear ? .195f : .165f);
            float markAlpha = Math.min(.62f, (.66f * skidMul * mat.skidAlphaMul) * (pressure + (.95f - pressure) * slip));

            if (track.hasPrev[w]) {
                double dx = wheelWX[w] - track.prevX[w];
                double dy = wheelWY[w] - track.prevY[w];
                double dz = wheelWZ[w] - track.prevZ[w];
                double distSq = dx * dx + dz * dz;
                // 车身原地旋转时，轮心仍在移动。只有接地点持续静止才允许短印。
                double restDx = wheelWX[w] - track.restX[w], restDz = wheelWZ[w] - track.restZ[w];
                boolean spinning = contact != null ? contact.spinning : burnout && isRear;
                if (!spinning || slip <= 0 || restDx * restDx + restDz * restDz > 0.035 * 0.035 || Math.abs(dy) > 0.05) {
                    track.restX[w] = wheelWX[w];
                    track.restZ[w] = wheelWZ[w];
                    track.stationary[w] = 0;
                } else {
                    track.stationary[w] += dt;
                    if (track.stationary[w] >= 0.28F) {
                        double px = wheelWX[w], py = wheelWY[w], pz = wheelWZ[w];
                        addSkidSegment(px - backX * 0.18, py, pz - backZ * 0.18,
                                px + backX * 0.18, py, pz + backZ * 0.18,
                                rightX, rightZ, rightX, rightZ, halfWidth, halfWidth,
                                mat.skidR, mat.skidG, mat.skidB, markAlpha, now, skidLife, 0, 0.36F, slip);
                        track.stationary[w] = 0;
                    }
                }
                if (Math.abs(dy) > MAX_STEP_DY || distSq > MAX_SEGMENT_DIST_SQ) {
                    track.prevX[w] = wheelWX[w];
                    track.prevY[w] = wheelWY[w];
                    track.prevZ[w] = wheelWZ[w];
                    track.hasPrevDir[w] = false;
                } else if (distSq >= MIN_SEGMENT_DIST_SQ) {
                    double len = Math.sqrt(distSq);
                    // 按各轮接地点轨迹展开，横向滑移和原地转向也保持胎宽。
                    double cx = dx / len;
                    double cz = dz / len;
                    float perpX = (float) cz;
                    float perpZ = (float) -cx;
                    float tireHalfW = halfWidth * (1.0F + 0.30F * slip);
                    float r0x = track.hasPrevDir[w] ? track.prevRightX[w] : perpX;
                    float r0z = track.hasPrevDir[w] ? track.prevRightZ[w] : perpZ;
                    float hw0 = track.hasPrevDir[w] ? track.prevHalfW[w] : tireHalfW;
                    // 转向切换或倒车时重开截面，避免短段内侧翻折。
                    boolean continuous = track.hasPrevDir[w] && (r0x * perpX + r0z * perpZ >= 0.65F);
                    if (!continuous) {
                        r0x = perpX;
                        r0z = perpZ;
                    }
                    double t0x = -r0z, t0z = r0x;
                    double t1x = cx, t1z = cz;
                    float endRx = perpX, endRz = perpZ;
                    boolean curved = false;
                    if (continuous) {
                        double dot = t0x * cx + t0z * cz;
                        if (dot > 0.65D && dot < 0.9995D) {
                            // 圆弧镜面反射终点切线 + 轻微阻尼，使低频同步/大步长转向还原为 G1 连续圆弧
                            double rx = 2.0D * dot * cx - t0x;
                            double rz = 2.0D * dot * cz - t0z;
                            t1x = 0.85D * rx + 0.15D * cx;
                            t1z = 0.85D * rz + 0.15D * cz;
                            double t1Len = Math.sqrt(t1x * t1x + t1z * t1z);
                            if (t1Len > 1.0E-5D) {
                                t1x /= t1Len;
                                t1z /= t1Len;
                            }
                            endRx = (float) t1z;
                            endRz = (float) -t1x;
                            curved = true;
                        }
                    }
                    int parts = curved
                            ? Math.min(32, Math.max(2, (int) Math.ceil(len / 0.28D)))
                            : Math.min(32, Math.max(1, (int) Math.ceil(len / 0.35D)));
                    double x0 = track.prevX[w], y0 = track.prevY[w], z0 = track.prevZ[w];
                    double x1 = wheelWX[w], y1 = wheelWY[w], z1 = wheelWZ[w];
                    double m0x = t0x * len, m0z = t0z * len;
                    double m1x = t1x * len, m1z = t1z * len;
                    double ax = x0, ay = y0, az = z0;
                    float arx = r0x, arz = r0z, ahw = hw0;
                    float prevArc = track.arc[w];
                    for (int part = 1; part <= parts; part++) {
                        double q = part / (double) parts;
                        double bx, by = y0 + dy * q, bz;
                        float brx, brz;
                        if (curved && part < parts) {
                            double q2 = q * q, q3 = q2 * q;
                            double h00 = 2.0D * q3 - 3.0D * q2 + 1.0D;
                            double h10 = q3 - 2.0D * q2 + q;
                            double h01 = -2.0D * q3 + 3.0D * q2;
                            double h11 = q3 - q2;
                            bx = h00 * x0 + h10 * m0x + h01 * x1 + h11 * m1x;
                            bz = h00 * z0 + h10 * m0z + h01 * z1 + h11 * m1z;
                            // Hermite 一阶导数给出精确局部切线与法线，确保子段间零扭曲无缝衔接
                            double d00 = 6.0D * q2 - 6.0D * q;
                            double d10 = 3.0D * q2 - 4.0D * q + 1.0D;
                            double d01 = -6.0D * q2 + 6.0D * q;
                            double d11 = 3.0D * q2 - 2.0D * q;
                            double tx = d00 * x0 + d10 * m0x + d01 * x1 + d11 * m1x;
                            double tz = d00 * z0 + d10 * m0z + d01 * z1 + d11 * m1z;
                            double tLen = Math.sqrt(tx * tx + tz * tz);
                            if (tLen > 1.0E-5D) {
                                brx = (float) (tz / tLen);
                                brz = (float) (-tx / tLen);
                            } else {
                                brx = endRx;
                                brz = endRz;
                            }
                        } else if (part == parts) {
                            bx = x1;
                            bz = z1;
                            brx = endRx;
                            brz = endRz;
                        } else {
                            bx = x0 + dx * q;
                            bz = z0 + dz * q;
                            brx = perpX;
                            brz = perpZ;
                        }
                        float bhw = hw0 + (tireHalfW - hw0) * (float) q;
                        float nextArc = track.arc[w] + (float) (len * q);
                        addSkidSegment(ax, ay, az, bx, by, bz,
                                arx, arz, brx, brz, ahw, bhw,
                                mat.skidR, mat.skidG, mat.skidB, markAlpha, now, skidLife,
                                prevArc, nextArc, slip);
                        ax = bx; ay = by; az = bz;
                        arx = brx; arz = brz; ahw = bhw;
                        prevArc = nextArc;
                    }
                    track.arc[w] += (float) len;
                    track.prevX[w] = x1;
                    track.prevY[w] = y1;
                    track.prevZ[w] = z1;
                    track.prevRightX[w] = endRx;
                    track.prevRightZ[w] = endRz;
                    track.prevHalfW[w] = tireHalfW;
                    track.hasPrevDir[w] = true;
                }
            } else {
                track.restX[w] = wheelWX[w];
                track.restZ[w] = wheelWZ[w];
                track.prevX[w] = wheelWX[w];
                track.prevY[w] = wheelWY[w];
                track.prevZ[w] = wheelWZ[w];
                track.hasPrev[w] = true;
                track.hasPrevDir[w] = false;
            }
        }

        // ---- 2. API 1.9 按轮胎耗散功率发烟，旧版沿用后轮模式 ----
        float smokeUserInt = IrisAddonConfig.flymeTireSmokeIntensity();
        float spreadMul = IrisAddonConfig.flymeTireSmokeSpread();
        if ((frame != null || rearSkidding) && smokeUserInt > 0.01F) {
            float smokeRate = 0.0F;
            if (burnout) {
                smokeRate = Math.max(smokeRate, 4.2F + 4.8F * Math.min(1.0F, launchCharge));
            }
            if (launchSpin) {
                smokeRate = Math.max(smokeRate, 6.0F * Math.min(1.0F, track.launchSpinTimer / 0.75F));
            }
            if (driftSlide) {
                smokeRate = Math.max(smokeRate, 4.8F + 4.8F * Math.min(1.0F, absSpeed / 16.0F));
            }
            if (handbrakeSlide) {
                smokeRate = Math.max(smokeRate, 5.2F);
            }
            if (hardBrake) {
                smokeRate = Math.max(smokeRate, 3.8F + 3.2F * Math.min(1.0F, (absSpeed - 4.5F) / 14.0F));
            }
            ThreadLocalRandom rng = ThreadLocalRandom.current();
            for (int w = frame == null ? 2 : 0; w < track.size; w++) {
                Plume path = track.smoke[w];
                float strength = frame == null ? 1 : frame.contacts[w].slip;
                if (!wheelGrounded[w] || strength <= .04f) { path.reset(); continue; }
                boolean spin = frame == null ? burnout || launchSpin : frame.contacts[w].spinning;
                float spinLevel = frame == null ? clamp01(Math.max(launchCharge, track.launchSpinTimer * .6f)) : strength;
                float rate = frame == null ? smokeRate : 2 + 8 * strength;
                int nodes = path.advance(wheelWX[w], wheelWY[w], wheelWZ[w], wheelMat[w], dt, rate, 1.65f);
                for (int i = 0; i < nodes; i++) {
                    double lag = 1 - (path.first + i * path.step);
                    SurfaceMaterial mat = wheelMat[w];
                    float sideSign = (w & 1) == 0 ? -1.0F : 1.0F;
                    // 真实烧胎烟从后轮轮拱外侧与胎底同时涌出并向车尾翻滚扩散，绝不在原地堆成死板一团！
                    double sx = path.x - lag * path.dx + backX * 0.16 + rightX * sideSign * 0.10;
                    double sy = path.y - lag * path.dy + 0.22;
                    double sz = path.z - lag * path.dz + backZ * 0.16 + rightZ * sideSign * 0.10;
                    CURSOR.set(floorInt(sx), floorInt(sy + 0.5D), floorInt(sz));
                    float blkLight = level.getBrightness(LightLayer.BLOCK, CURSOR) / 15.0F;

                    float ejectSpeed = spin
                            ? (4.6F + 3.4F * spinLevel
                                + rng.nextFloat() * 1.8F)
                            : (2.0F + 0.25F * absSpeed + rng.nextFloat() * 1.2F);
                    // 强外扩侧喷 + 涡旋扰动，让烧胎烟真正向车后与两侧翻涌拉出宽阔的流动烟尾！
                    float lateralSpray = sideSign * (0.35F + rng.nextFloat() * 1.20F) * spreadMul;
                    float vx = backX * ejectSpeed + rightX * lateralSpray + (rng.nextFloat() - 0.5F) * 1.15F * spreadMul;
                    float vz = backZ * ejectSpeed + rightZ * lateralSpray + (rng.nextFloat() - 0.5F) * 1.15F * spreadMul;
                    float vy = 0.80F + rng.nextFloat() * 0.91F;
                    if (reversing) {
                        vx -= 2 * backX * ejectSpeed;
                        vz -= 2 * backZ * ejectSpeed;
                    }

                    // Keep dust pigment separate from rubber aerosol on loose surfaces.
                    float sr = 0.90F, sg = 0.92F, sb = 0.95F;
                    float baseAlpha = spin
                            ? (0.28F + 0.12F * spinLevel)
                            : (0.24F + 0.10F * Math.min(1.0F, absSpeed / 16.0F));
                    float alpha = Math.min(0.55F, strength * baseAlpha * smokeUserInt * (mat.dusty ? 0.28F : 1.0F));
                    float startR = (spin ? 0.38F : 0.32F) * (0.78F + 0.22F * spreadMul);
                    float maxR = (spin
                            ? (2.55F + rng.nextFloat() * 0.85F)
                            : (2.15F + rng.nextFloat() * 0.65F)) * spreadMul;
                    float life = spin
                            ? (5.2F + rng.nextFloat() * 2.4F)
                            : (4.4F + rng.nextFloat() * 1.8F);
                    path.link(addPuff(sx, sy, sz, sy - .22, vx, vy, vz, startR, maxR, sr, sg, sb, alpha, life,
                            0.76F, 1.42F, blkLight, false, rng));
                }
            }
        } else for (Plume p : track.smoke) p.reset();

        // ---- 3. 路面颗粒卷吸：沙砾 / 沙子 / 16 色混凝土粉末 / 泥土 / 雪地扬尘 ----
        float dustUserInt = IrisAddonConfig.flymeRoadDustIntensity();
        if (dustUserInt > 0.01F) {
            float speedNorm = Math.min(1.0F, absSpeed / 18.0F);
            ThreadLocalRandom rng = ThreadLocalRandom.current();
            for (int w = frame == null ? 2 : 0; w < track.size; w++) {
                Plume path = track.dust[w];
                SurfaceMaterial mat = wheelMat[w];
                float slip = frame == null ? (driftSlide || burnout || launchSpin ? 1 : 0) : frame.contacts[w].slip;
                if (!wheelGrounded[w] || !mat.dusty || (absSpeed <= 2.4f && slip <= .04f)) { path.reset(); continue; }
                float dustRate = 4.4f + 9.6f * speedNorm + 4.5f * slip;
                int nodes = path.advance(wheelWX[w], wheelWY[w], wheelWZ[w], mat, dt, dustRate * .7f, 1.55f);
                for (int i = 0; i < nodes; i++) {
                    double lag = 1 - (path.first + i * path.step);
                    float sideSign = (w & 1) == 0 ? -1.0F : 1.0F;
                    float dirSign = reversing ? -1.0F : 1.0F;
                    double sx = path.x - lag * path.dx + backX * dirSign * 0.16;
                    double sy = path.y - lag * path.dy + 0.22;
                    double sz = path.z - lag * path.dz + backZ * dirSign * 0.16;
                    CURSOR.set(floorInt(sx), floorInt(sy + 0.5D), floorInt(sz));
                    float blkLight = level.getBrightness(LightLayer.BLOCK, CURSOR) / 15.0F;

                    float kickSpeed = (0.85F + 0.10F * absSpeed + 2.4f * slip) * dirSign;
                    float wakePull = sideSign * (0.35F + rng.nextFloat() * 0.95F) * spreadMul;
                    float vx = backX * kickSpeed + rightX * wakePull;
                    float vz = backZ * kickSpeed + rightZ * wakePull;
                    float lift = speedNorm + .43f * slip;
                    float vy = 1.08F + 1.68F * lift + rng.nextFloat() * 0.65F;

                    float shade = 0.94F + rng.nextFloat() * 0.10F;
                    float alpha = Math.min(0.55F, (0.26F + 0.16F * speedNorm) * mat.dustScale * dustUserInt);
                    float startR = (0.34F + 0.12F * speedNorm) * (0.78F + 0.22F * spreadMul);
                    float maxR = (2.25F + 1.00F * speedNorm + rng.nextFloat() * 0.55F) * mat.dustScale * spreadMul;
                    float life = 4.2F + 1.8F * speedNorm + rng.nextFloat() * 1.2F;
                    path.link(addPuff(sx, sy, sz, sy - .22, vx, vy, vz, startR, maxR,
                            clamp01(mat.dustR * shade), clamp01(mat.dustG * shade), clamp01(mat.dustB * shade),
                            alpha, life * .84f, -.24f, 1.28f, blkLight, true, rng));
                    if (rng.nextFloat() < .16f) {
                        addPuff(sx, sy, sz, sy - .22, vx, .55f + .65f * lift, vz, startR * .7f, maxR * .32f,
                                mat.dustR, mat.dustG, mat.dustB, alpha * .7f, 1.15f + speedNorm * .48f,
                                -2.6f, 1.65f, blkLight, true, rng);
                    }
                }
            }
        } else for (Plume p : track.dust) p.reset();
    }

    /** 每帧推进物理模拟与老化清理（由渲染器在绘制前调用一次）。 */
    public static void stepSimulation() {
        if (!hasActiveEffects() && VEHICLES.isEmpty()) {
            lastStepSec = -1;
            return;
        }
        float now = nowSec();
        if (lastStepSec < 0.0F) {
            lastStepSec = now;
            return;
        }
        float dt = Math.max(0.0F, Math.min(0.08F, now - lastStepSec));
        lastStepSec = now;
        if (dt <= 0.0F) {
            return;
        }

        int skidsAlive = 0;
        for (SkidSegment seg : SKIDS) {
            if (!seg.alive) {
                continue;
            }
            if (now - seg.birthSec >= seg.lifetimeSec) {
                seg.alive = false;
            } else {
                skidsAlive++;
            }
        }
        aliveSkidCount = skidsAlive;

        int puffsAlive = 0;
        for (VolumetricPuff p : PUFFS) {
            if (!p.alive) {
                continue;
            }
            p.age += dt;
            if (p.age >= p.lifetime) {
                p.alive = false;
                continue;
            }
            float damping = (float) Math.exp(-p.drag * dt);
            // Decaying wheel-wake eddies. Integrate velocity in seconds, not frames.
            boolean coarse = p.isDust && p.buoyancy < -1.0F;
            float wake = 1.0F / (1.0F + 0.68F * p.age * p.age);
            float angle = p.seed + p.spinRate * p.age * 2.8F;
            float roll = (float) Math.sin(angle);
            float cross = (float) Math.cos(angle);
            float impulse = (1.0F - damping) / p.drag;
            float lift = p.isDust ? p.buoyancy : p.buoyancy / (1.0F + 0.42F * p.age);
            p.vx = p.vx * damping + impulse * wake * cross * 1.22F;
            p.vz = p.vz * damping + impulse * wake * roll * 1.22F;
            p.vy = p.vy * damping + impulse * (lift + (coarse ? 0 : wake * roll * 0.90F));
            p.x += p.vx * dt;
            p.y += p.vy * dt;
            p.z += p.vz * dt;
            float progress = p.age / p.lifetime;
            // 前期快速膨胀滚出轮胎底，后期平滑扩散
            float grow = 1.0F - (float) Math.pow(1.0F - progress, 2.2D);
            p.radius = p.startRadius + (p.maxRadius - p.startRadius) * grow;
            // Settled grit drops out instead of expanding along a radius-dependent floor.
            if (p.y <= p.groundY + 0.04) {
                if (coarse) {
                    p.alive = false;
                    continue;
                }
                p.y = p.groundY + 0.04;
                p.vy = Math.max(0, p.vy);
            }
            puffsAlive++;
        }
        alivePuffCount = puffsAlive;
        // Connect the advected centres, including the live contact patch. A recycled
        // ring slot must not connect unrelated wheels or different vehicles.
        for (VolumetricPuff p : PUFFS) {
            p.connected = false;
            p.atWheel = false;
            if (!p.alive || p.emitter == null) continue;
            Plume path = p.emitter;
            VolumetricPuff older = p.older;
            if (older != null && older.alive && older.serial == p.olderSerial) {
                p.tailX = older.x; p.tailY = older.y; p.tailZ = older.z;
                p.connected = true;
            }
            p.atWheel = p == path.head && p.serial == path.headSerial && p.age < .4f;
            if (p.atWheel) {
                p.wheelX = path.x; p.wheelY = path.y + .18; p.wheelZ = path.z;
            }
        }

        // 推进并清理过期的高速尾灯流光节点
        if (!TAILLIGHTS.isEmpty()) {
            Iterator<Map.Entry<Long, TaillightRibbon>> tit = TAILLIGHTS.entrySet().iterator();
            while (tit.hasNext()) {
                TaillightRibbon ribbon = tit.next().getValue();
                while (!ribbon.nodes.isEmpty()) {
                    TaillightNode oldest = ribbon.nodes.peekFirst();
                    if (now - oldest.birthSec >= oldest.lifetimeSec) {
                        ribbon.nodes.pollFirst();
                    } else {
                        break;
                    }
                }
                if (ribbon.nodes.isEmpty() || (now - ribbon.lastSampleSec > 1.0F && ribbon.nodes.size() < 2)) {
                    tit.remove();
                }
            }
            aliveTaillightRibbonCount = TAILLIGHTS.size();
        } else {
            aliveTaillightRibbonCount = 0;
        }

        // 清理长时间未出现的车辆追踪器
        if (!VEHICLES.isEmpty()) {
            Iterator<Map.Entry<Integer, VehicleTrack>> it = VEHICLES.entrySet().iterator();
            while (it.hasNext()) {
                if (now - it.next().getValue().lastSampleSec > 2.5F) {
                    it.remove();
                }
            }
        }
    }

    public static void clear() {
        for (SkidSegment seg : SKIDS) {
            seg.alive = false;
        }
        for (VolumetricPuff p : PUFFS) {
            p.alive = false;
        }
        TAILLIGHTS.clear();
        nextSkidSlot = 0;
        nextPuffSlot = 0;
        aliveSkidCount = 0;
        alivePuffCount = 0;
        aliveTaillightRibbonCount = 0;
        VEHICLES.clear();
        lastStepSec = -1.0F;
    }

    private static void addSkidSegment(double x0, double y0, double z0,
                                       double x1, double y1, double z1,
                                       float right0X, float right0Z,
                                       float right1X, float right1Z,
                                       float halfWidth0, float halfWidth1,
                                       float r, float g, float b, float alpha,
                                        float birthSec, float lifetimeSec, float arcStart, float arcEnd, float slip) {
        // Reuse the same contact patch on repeated laps. Keep adjacent segments and crossings.
        double mx = (x0 + x1) * 0.5, mz = (z0 + z1) * 0.5;
        float length = arcEnd - arcStart;
        for (SkidSegment old : SKIDS) {
            if (!old.alive || Math.abs(old.y1 - y1) > 0.05 || old.r != r || old.g != g || old.b != b) continue;
            double dx = mx - (old.x0 + old.x1) * 0.5;
            double dz = mz - (old.z0 + old.z1) * 0.5;
            if (dx * dx + dz * dz > 0.04 || Math.abs(old.right1X * right1X + old.right1Z * right1Z) < 0.96) continue;
            if (Math.abs(dx * right1X + dz * right1Z) > 0.08
                    || Math.abs(length - (old.arcEnd - old.arcStart)) > 0.10F) continue;
            old.birthSec = birthSec;
            old.lifetimeSec = lifetimeSec;
            old.alpha = Math.max(old.alpha, alpha);
            old.slip = Math.max(old.slip, slip);
            return;
        }
        SkidSegment seg = SKIDS[nextSkidSlot];
        seg.arcStart = arcStart;
        seg.slip = slip;
        seg.arcEnd = arcEnd;
        nextSkidSlot = (nextSkidSlot + 1) % MAX_SKID_SEGMENTS;
        if (!seg.alive) {
            aliveSkidCount++;
        }
        seg.x0 = x0;
        seg.y0 = y0;
        seg.z0 = z0;
        seg.x1 = x1;
        seg.y1 = y1;
        seg.z1 = z1;
        seg.right0X = right0X;
        seg.right0Z = right0Z;
        seg.right1X = right1X;
        seg.right1Z = right1Z;
        seg.halfWidth0 = halfWidth0;
        seg.halfWidth1 = halfWidth1;
        seg.r = r;
        seg.g = g;
        seg.b = b;
        seg.alpha = alpha;
        seg.birthSec = birthSec;
        seg.lifetimeSec = Math.max(8.0F, lifetimeSec);
        seg.alive = true;
    }

    private static VolumetricPuff addPuff(double x, double y, double z, double groundY,
                                float vx, float vy, float vz,
                                float startRadius, float maxRadius,
                                float r, float g, float b, float peakAlpha,
                                float lifetime, float buoyancy, float drag,
                                float blockLight, boolean isDust,
                                ThreadLocalRandom rng) {
        VolumetricPuff p = PUFFS[nextPuffSlot];
        nextPuffSlot = (nextPuffSlot + 1) % MAX_PUFFS;
        if (!p.alive) {
            alivePuffCount++;
        }
        p.x = x;
        p.y = y;
        p.z = z;
        p.groundY = groundY;
        p.vx = vx;
        p.vy = vy;
        p.vz = vz;
        p.startRadius = startRadius;
        p.radius = startRadius;
        p.maxRadius = maxRadius;
        p.r = r;
        p.g = g;
        p.b = b;
        p.peakAlpha = peakAlpha;
        p.age = 0.0F;
        p.lifetime = lifetime;
        p.seed = rng.nextFloat() * 100.0F;
        p.spinRate = (rng.nextBoolean() ? 1.0F : -1.0F) * (0.45F + rng.nextFloat() * 0.75F);
        p.buoyancy = buoyancy;
        p.drag = drag;
        p.blockLight = clamp01(blockLight);
        p.isDust = isDust;
        p.serial++;
        p.older = null;
        p.emitter = null;
        p.atWheel = p.connected = false;
        p.alive = true;
        return p;
    }

    /** 查找轮胎正下方最近的真实支撑方块顶面高度（适配整格方块与半砖路面）。 */
    private static double findGroundSurfaceY(ClientLevel level, double wx, double baseY, double wz,
                                             BlockPos.MutableBlockPos outPos) {
        int bx = floorInt(wx);
        int bz = floorInt(wz);
        int startY = floorInt(baseY + 0.15D);
        for (int dy = 0; dy >= -2; dy--) {
            int by = startY + dy;
            outPos.set(bx, by, bz);
            BlockState state = level.getBlockState(outPos);
            if (state.isAir() || !state.getFluidState().isEmpty()) {
                continue;
            }
            VoxelShape shape = state.getCollisionShape(level, outPos);
            if (shape.isEmpty()) {
                continue;
            }
            double top = by + shape.max(net.minecraft.core.Direction.Axis.Y);
            if (Math.abs(top - baseY) <= 0.32D) {
                return top;
            }
        }
        return Double.NaN;
    }

    private static SurfaceMaterial classifySurface(Block block) {
        if (block == null) {
            return SurfaceMaterial.PAVED;
        }
        return SURFACE_CACHE.computeIfAbsent(block, IrisGroundEffectsCollector::computeSurfaceMaterial);
    }

    private static SurfaceMaterial computeSurfaceMaterial(Block block) {
        Identifier id = BuiltInRegistries.BLOCK.getKey(block);
        if (id == null) {
            return SurfaceMaterial.PAVED;
        }
        String path = id.getPath();
        if (path.equals("grass_block") || path.equals("moss_block") || path.equals("mycelium")) {
            return SurfaceMaterial.GRASS;
        }
        if (path.equals("ice") || path.endsWith("_ice")) {
            return new SurfaceMaterial(false, 0, 0, 0, 0, .88f, .94f, 1f, .55f);
        }
        if (path.equals("stone") || path.contains("stone_brick") || path.equals("cobblestone")) {
            return new SurfaceMaterial(false, 0, 0, 0, 0, .14f, .14f, .15f, .76f);
        }
        if (path.endsWith("_planks") || path.endsWith("_wood")) {
            return new SurfaceMaterial(false, 0, 0, 0, 0, 0.17F, 0.12F, 0.08F, 0.60F);
        }
        if (path.endsWith("_concrete")) {
            return new SurfaceMaterial(false, 0, 0, 0, 0, 0.10F, 0.10F, 0.11F, 0.76F);
        }
        // 16 色混凝土粉末：按精确 DyeColor 提亮成轻盈浅色粉尘云！
        if (path.endsWith("_concrete_powder")) {
            String colorName = path.substring(0, path.length() - "_concrete_powder".length());
            DyeColor dye = DyeColor.byName(colorName, null);
            float r = 0.88F;
            float g = 0.88F;
            float b = 0.88F;
            if (dye != null) {
                int rgb = dye.getTextureDiffuseColor();
                float dr = ((rgb >> 16) & 0xFF) / 255.0F;
                float dg = ((rgb >> 8) & 0xFF) / 255.0F;
                float db = (rgb & 0xFF) / 255.0F;
                // 混合 26% 柔和白光模拟空气中的细腻粉尘散射
                r = dr * 0.74F + 0.26F;
                g = dg * 0.74F + 0.26F;
                b = db * 0.74F + 0.26F;
            }
            return new SurfaceMaterial(true, r, g, b, 1.15F,
                    r * 0.42F, g * 0.42F, b * 0.42F, 0.72F);
        }
        if (path.equals("sand") || path.equals("suspicious_sand")) {
            // 浅暖沙黄色扬尘（明亮透亮，不再发灰！）
            return new SurfaceMaterial(true, 0.96F, 0.90F, 0.70F, 1.10F,
                    0.48F, 0.42F, 0.28F, 0.65F);
        }
        if (path.equals("red_sand")) {
            return new SurfaceMaterial(true, 0.92F, 0.58F, 0.34F, 1.10F,
                    0.42F, 0.20F, 0.10F, 0.68F);
        }
        if (path.equals("gravel") || path.equals("suspicious_gravel")) {
            return new SurfaceMaterial(true, 0.76F, 0.74F, 0.71F, 1.05F,
                    0.26F, 0.25F, 0.24F, 0.72F);
        }
        if (path.equals("dirt_path") || path.equals("coarse_dirt") || path.equals("rooted_dirt")
                || path.equals("podzol") || path.equals("farmland") || path.equals("mud")
                || path.equals("muddy_mangrove_roots") || path.equals("dirt")) {
            return new SurfaceMaterial(true, 0.68F, 0.56F, 0.42F, 0.94F,
                    0.24F, 0.18F, 0.12F, 0.70F);
        }
        if (path.equals("soul_sand") || path.equals("soul_soil")) {
            return new SurfaceMaterial(true, 0.46F, 0.38F, 0.32F, 0.96F,
                    0.15F, 0.12F, 0.10F, 0.75F);
        }
        if (path.equals("snow") || path.equals("snow_block") || path.equals("powder_snow")) {
            return new SurfaceMaterial(true, 0.96F, 0.99F, 1.00F, 1.08F,
                    0.62F, 0.70F, 0.80F, 0.55F);
        }
        return SurfaceMaterial.PAVED;
    }

    private static int floorInt(double v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }

    private static float clamp01(float v) {
        return Math.max(0.0F, Math.min(1.0F, v));
    }
}
