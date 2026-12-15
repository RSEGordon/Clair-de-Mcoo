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

    public static final float SKID_LIFETIME_SEC = 34.0F;
    public static final float SKID_FADE_SEC = 8.0F;

    private static final float MIN_SEGMENT_DIST_SQ = 0.22F * 0.22F;
    private static final float MAX_SEGMENT_DIST_SQ = 3.2F * 3.2F;
    private static final float MAX_STEP_DY = 0.35F;

    private static final long ORIGIN_NANOS = System.nanoTime();
    private static volatile boolean stageReady;

    /** 环形缓冲区：一条连接两个触地点的连续斜接轮胎印带段（p0 用 right0、p1 用 right1 无缝衔接）。 */
    public static final class SkidSegment {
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
        public boolean isDust;
        public boolean alive;
    }

    /** 松散路面的扬尘属性（按 Block 永久缓存，零每帧分配）。 */
    private record SurfaceMaterial(boolean dusty, float dustR, float dustG, float dustB,
                                   float dustScale, float skidR, float skidG, float skidB,
                                   float skidAlphaMul) {
        static final SurfaceMaterial PAVED = new SurfaceMaterial(
                false, 0.0F, 0.0F, 0.0F, 0.0F,
                0.045F, 0.045F, 0.052F, 1.0F);
    }

    /** 单辆地面载具 4 个车轮的连续追踪状态（0=FL, 1=FR, 2=RL, 3=RR）。 */
    private static final class VehicleTrack {
        final double[] prevX = new double[4];
        final double[] prevY = new double[4];
        final double[] prevZ = new double[4];
        final float[] prevRightX = new float[4];
        final float[] prevRightZ = new float[4];
        final float[] prevHalfW = new float[4];
        final boolean[] hasPrev = new boolean[4];
        final boolean[] hasPrevDir = new boolean[4];
        float smokeAccum;
        float dustAccum;
        float burnoutSkidAccum;
        float prevLaunchCharge;
        float prevAbsSpeed;
        float launchSpinTimer;
        float lastSampleSec;
    }

    private static final SkidSegment[] SKIDS = new SkidSegment[MAX_SKID_SEGMENTS];
    private static final VolumetricPuff[] PUFFS = new VolumetricPuff[MAX_PUFFS];
    private static int nextSkidSlot;
    private static int nextPuffSlot;
    private static int aliveSkidCount;
    private static int alivePuffCount;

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
        return aliveSkidCount > 0 || alivePuffCount > 0;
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
    public static void sampleGroundVehicle(ClientLevel level, int entityId,
                                           double centerX, double baseY, double centerZ,
                                           float yawDeg, float trackWidth, float wheelbase,
                                           double[] exactWX, double[] exactWY, double[] exactWZ,
                                           boolean[] exactValid,
                                           float speedMps, float driftAngleDeg,
                                           float launchCharge, boolean onGround,
                                           boolean braking, boolean handbraking,
                                           boolean drifting, boolean reversing) {
        if (level == null || !IrisAddonConfig.flymeEnabled() || !IrisAddonConfig.flymeGroundEffectsEnabled()) {
            return;
        }
        float now = nowSec();
        VehicleTrack track = VEHICLES.computeIfAbsent(entityId, k -> {
            VehicleTrack vt = new VehicleTrack();
            vt.lastSampleSec = now;
            return vt;
        });
        float dt = Math.max(0.0F, Math.min(0.10F, now - track.lastSampleSec));
        track.lastSampleSec = now;
        if (dt <= 1.0E-4F) {
            return;
        }

        float absSpeed = Math.abs(speedMps);
        // 弹射起步检测：蓄力后松开手刹的瞬间（launchCharge 骤降）触发 1.9 秒后轮打滑拖印与浓烟！
        if (track.prevLaunchCharge > 0.15F && launchCharge < track.prevLaunchCharge - 0.12F) {
            float boostDur = 1.9F * Math.max(0.45F, Math.min(1.0F, track.prevLaunchCharge));
            track.launchSpinTimer = Math.max(track.launchSpinTimer, boostDur);
        }
        // 低速猛冲打滑加速也触发短暂起步轮胎印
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
        boolean frontSkidding = hardBrake && absSpeed > 7.5F;

        double[] wheelLocalX = {-halfTrack, halfTrack, -halfTrack, halfTrack};
        double[] wheelLocalZ = {frontZ, frontZ, rearZ, rearZ};
        double[] wheelWX = new double[4];
        double[] wheelWY = new double[4];
        double[] wheelWZ = new double[4];
        SurfaceMaterial[] wheelMat = new SurfaceMaterial[4];
        boolean[] wheelGrounded = new boolean[4];

        for (int w = 0; w < 4; w++) {
            double wx;
            double refY;
            double wz;
            if (exactValid != null && exactValid[w]) {
                wx = exactWX[w];
                refY = exactWY[w];
                wz = exactWZ[w];
            } else {
                wx = centerX + wheelLocalX[w] * cos - wheelLocalZ[w] * sin;
                refY = baseY;
                wz = centerZ + wheelLocalX[w] * sin + wheelLocalZ[w] * cos;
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

        // ---- 1. 持久地面刹车印 / 弹射起步印 / 漂移印 / 原地烧胎橡胶印 ----
        boolean skidsOn = IrisAddonConfig.flymeSkidMarksEnabled();
        float skidMul = IrisAddonConfig.flymeSkidIntensity();
        float skidLife = IrisAddonConfig.flymeSkidLifetimeSec();
        float skidIntensity = 0.0F;
        if (burnout) {
            skidIntensity = Math.max(skidIntensity, 0.55F + 0.35F * Math.min(1.0F, launchCharge));
        }
        if (launchSpin) {
            float spinFactor = Math.min(1.0F, track.launchSpinTimer / 0.85F);
            skidIntensity = Math.max(skidIntensity, 0.78F * spinFactor);
        }
        if (driftSlide) {
            float slip = Math.min(1.0F, Math.abs(driftAngleDeg) / 28.0F + 0.35F);
            skidIntensity = Math.max(skidIntensity, 0.52F + 0.36F * slip);
        }
        if (handbrakeSlide) {
            skidIntensity = Math.max(skidIntensity, 0.72F);
        }
        if (hardBrake) {
            skidIntensity = Math.max(skidIntensity, 0.45F + 0.30F * Math.min(1.0F, (absSpeed - 4.5F) / 14.0F));
        }

        // 松散路面（沙子/沙砾/混凝土粉末/泥土/雪）高速开过也会留下浅车辙！
        for (int w = 0; w < 4; w++) {
            boolean isRear = w >= 2;
            SurfaceMaterial mat = wheelMat[w];
            boolean looseTrack = mat.dusty && absSpeed > 2.2F;
            boolean shouldMark = skidsOn && wheelGrounded[w] && ((isRear && rearSkidding) || (!isRear && frontSkidding) || looseTrack);
            if (!shouldMark) {
                track.hasPrev[w] = false;
                track.hasPrevDir[w] = false;
                continue;
            }
            float markAlpha;
            if ((isRear && rearSkidding) || (!isRear && frontSkidding)) {
                markAlpha = skidIntensity * skidMul * mat.skidAlphaMul * (isRear ? 1.0F : 0.65F);
            } else {
                markAlpha = 0.28F * skidMul * Math.min(1.0F, absSpeed / 10.0F);
            }
            markAlpha = Math.min(0.88F, markAlpha);

            if (track.hasPrev[w]) {
                double dx = wheelWX[w] - track.prevX[w];
                double dy = wheelWY[w] - track.prevY[w];
                double dz = wheelWZ[w] - track.prevZ[w];
                double distSq = dx * dx + dz * dz;
                if (Math.abs(dy) > MAX_STEP_DY || distSq > MAX_SEGMENT_DIST_SQ) {
                    track.prevX[w] = wheelWX[w];
                    track.prevY[w] = wheelWY[w];
                    track.prevZ[w] = wheelWZ[w];
                    track.hasPrevDir[w] = false;
                } else if (distSq >= MIN_SEGMENT_DIST_SQ) {
                    double len = Math.sqrt(distSq);
                    // 计算实际行进切向法线，并与车身右向做稳定对齐（防止卡顿帧产生横向羽毛抖动）
                    float rawPerpX = (float) (dz / len);
                    float rawPerpZ = (float) (-dx / len);
                    if (rawPerpX * rightX + rawPerpZ * rightZ < 0.0F) {
                        rawPerpX = -rawPerpX;
                        rawPerpZ = -rawPerpZ;
                    }
                    // 低速或轻度微抖时向车身平滑右向收拢，高速漂移时完全跟随真实滑移轨迹
                    float trackFollow = Math.min(1.0F, (float) ((len - 0.12D) / 0.35D));
                    float perpX = rightX * (1.0F - trackFollow) + rawPerpX * trackFollow;
                    float perpZ = rightZ * (1.0F - trackFollow) + rawPerpZ * trackFollow;
                    float pLen = (float) Math.sqrt(perpX * perpX + perpZ * perpZ);
                    if (pLen > 1.0E-4F) {
                        perpX /= pLen;
                        perpZ /= pLen;
                    } else {
                        perpX = rightX;
                        perpZ = rightZ;
                    }
                    float tireHalfW = isRear ? 0.195F : 0.165F;
                    if (driftSlide) {
                        tireHalfW *= 1.0F + 0.30F * Math.min(1.0F, Math.abs(driftAngleDeg) / 35.0F);
                    }
                    float r0x = track.hasPrevDir[w] ? track.prevRightX[w] : perpX;
                    float r0z = track.hasPrevDir[w] ? track.prevRightZ[w] : perpZ;
                    float hw0 = track.hasPrevDir[w] ? track.prevHalfW[w] : tireHalfW;
                    // 若方向突然反转 > 90°（如倒车），对齐法向避免蝴蝶结扭曲
                    if (r0x * perpX + r0z * perpZ < 0.0F) {
                        r0x = -r0x;
                        r0z = -r0z;
                    }
                    addSkidSegment(track.prevX[w], track.prevY[w], track.prevZ[w],
                            wheelWX[w], wheelWY[w], wheelWZ[w],
                            r0x, r0z, perpX, perpZ, hw0, tireHalfW,
                            mat.skidR, mat.skidG, mat.skidB, markAlpha, now, skidLife);
                    track.prevX[w] = wheelWX[w];
                    track.prevY[w] = wheelWY[w];
                    track.prevZ[w] = wheelWZ[w];
                    track.prevRightX[w] = perpX;
                    track.prevRightZ[w] = perpZ;
                    track.prevHalfW[w] = tireHalfW;
                    track.hasPrevDir[w] = true;
                }
            } else {
                track.prevX[w] = wheelWX[w];
                track.prevY[w] = wheelWY[w];
                track.prevZ[w] = wheelWZ[w];
                track.hasPrev[w] = true;
                track.hasPrevDir[w] = false;
            }
        }

        // 原地烧胎（车几乎不动但后轮狂转）在两个后轮底下铺出浓重短橡胶印斑
        if (skidsOn && burnout && absSpeed < 1.2F) {
            track.burnoutSkidAccum += dt * 3.0F;
            if (track.burnoutSkidAccum >= 1.0F) {
                track.burnoutSkidAccum -= 1.0F;
                for (int w = 2; w < 4; w++) {
                    if (!wheelGrounded[w]) {
                        continue;
                    }
                    SurfaceMaterial mat = wheelMat[w];
                    double px = wheelWX[w];
                    double py = wheelWY[w];
                    double pz = wheelWZ[w];
                    addSkidSegment(px - backX * 0.28, py, pz - backZ * 0.28,
                            px + backX * 0.34, py, pz + backZ * 0.34,
                            rightX, rightZ, rightX, rightZ, 0.21F, 0.21F,
                            mat.skidR, mat.skidG, mat.skidB,
                            Math.min(0.86F, (0.42F + 0.40F * launchCharge) * skidMul) * mat.skidAlphaMul,
                            now, skidLife);
                }
            }
        }

        // ---- 2. 后轮轮拱外溢 + 车尾翻滚的 3D 体积烧胎 / 弹射 / 漂移浓烟 ----
        float smokeUserInt = IrisAddonConfig.flymeTireSmokeIntensity();
        float spreadMul = IrisAddonConfig.flymeTireSmokeSpread();
        if (rearSkidding && smokeUserInt > 0.01F) {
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
            track.smokeAccum += dt * smokeRate;
            ThreadLocalRandom rng = ThreadLocalRandom.current();
            while (track.smokeAccum >= 1.0F) {
                track.smokeAccum -= 1.0F;
                for (int w = 2; w < 4; w++) {
                    if (!wheelGrounded[w]) {
                        continue;
                    }
                    SurfaceMaterial mat = wheelMat[w];
                    float sideSign = (w == 2) ? -1.0F : 1.0F;
                    // 真实烧胎烟从后轮轮拱外侧与胎底同时涌出并向车尾翻滚扩散，绝不在原地堆成死板一团！
                    double sx = wheelWX[w] + backX * 0.28 + rightX * sideSign * 0.16 + (rng.nextDouble() - 0.5) * 0.22;
                    double sy = wheelWY[w] + 0.22 + rng.nextDouble() * 0.14;
                    double sz = wheelWZ[w] + backZ * 0.28 + rightZ * sideSign * 0.16 + (rng.nextDouble() - 0.5) * 0.22;
                    CURSOR.set(floorInt(sx), floorInt(sy + 0.5D), floorInt(sz));
                    float blkLight = level.getBrightness(LightLayer.BLOCK, CURSOR) / 15.0F;

                    float ejectSpeed = (burnout || launchSpin)
                            ? (4.6F + 3.4F * Math.min(1.0F, Math.max(launchCharge, track.launchSpinTimer * 0.6F))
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
                    float baseAlpha = (burnout || launchSpin)
                            ? (0.28F + 0.12F * Math.min(1.0F, Math.max(launchCharge, track.launchSpinTimer * 0.6F)))
                            : (0.24F + 0.10F * Math.min(1.0F, absSpeed / 16.0F));
                    float alpha = Math.min(0.55F, baseAlpha * smokeUserInt * (mat.dusty ? 0.28F : 1.0F));
                    float startR = ((burnout || launchSpin) ? 0.38F : 0.32F) * (0.78F + 0.22F * spreadMul);
                    float maxR = ((burnout || launchSpin)
                            ? (2.55F + rng.nextFloat() * 0.85F)
                            : (2.15F + rng.nextFloat() * 0.65F)) * spreadMul;
                    float life = (burnout || launchSpin)
                            ? (5.2F + rng.nextFloat() * 2.4F)
                            : (4.4F + rng.nextFloat() * 1.8F);
                    addPuff(sx, sy, sz, wheelWY[w], vx, vy, vz, startR, maxR, sr, sg, sb, alpha, life,
                            0.76F, 1.42F, blkLight, false, rng);
                }
            }
        }

        // ---- 3. 路面颗粒卷吸：沙砾 / 沙子 / 16 色混凝土粉末 / 泥土 / 雪地扬尘 ----
        float dustUserInt = IrisAddonConfig.flymeRoadDustIntensity();
        boolean anyDustyRear = (wheelGrounded[2] && wheelMat[2].dusty) || (wheelGrounded[3] && wheelMat[3].dusty);
        if (anyDustyRear && dustUserInt > 0.01F && (absSpeed > 2.4F || burnout || launchSpin || driftSlide)) {
            float speedNorm = Math.min(1.0F, absSpeed / 18.0F);
            float dustRate = 4.4F + 9.6F * speedNorm + (driftSlide ? 4.5F : 0.0F)
                    + ((burnout || launchSpin) ? 4.0F : 0.0F);
            track.dustAccum += dt * dustRate;
            ThreadLocalRandom rng = ThreadLocalRandom.current();
            while (track.dustAccum >= 1.0F) {
                track.dustAccum -= 1.0F;
                // Keep at least one fine plume per pair, even at low emission rates.
                int fineWheel = !wheelGrounded[2] || !wheelMat[2].dusty ? 3
                        : !wheelGrounded[3] || !wheelMat[3].dusty ? 2 : (rng.nextBoolean() ? 2 : 3);
                for (int w = 2; w < 4; w++) {
                    SurfaceMaterial mat = wheelMat[w];
                    if (!wheelGrounded[w] || !mat.dusty) {
                        continue;
                    }
                    float sideSign = (w == 2) ? -1.0F : 1.0F;
                    float dirSign = reversing ? -1.0F : 1.0F;
                    double sx = wheelWX[w] + backX * dirSign * 0.30 + (rng.nextDouble() - 0.5) * 0.22;
                    double sy = wheelWY[w] + 0.22 + rng.nextDouble() * 0.10;
                    double sz = wheelWZ[w] + backZ * dirSign * 0.30 + (rng.nextDouble() - 0.5) * 0.22;
                    CURSOR.set(floorInt(sx), floorInt(sy + 0.5D), floorInt(sz));
                    float blkLight = level.getBrightness(LightLayer.BLOCK, CURSOR) / 15.0F;

                    // Split the existing emission budget between lofted fines and settling grit.
                    boolean fine = w == fineWheel || rng.nextFloat() < 0.60F;
                    float kickSpeed = (0.85F + 0.10F * absSpeed + ((burnout || launchSpin) ? 2.4F : 0.0F)) * dirSign;
                    float wakePull = sideSign * (0.35F + rng.nextFloat() * 0.95F) * spreadMul;
                    float vx = backX * kickSpeed + rightX * wakePull;
                    float vz = backZ * kickSpeed + rightZ * wakePull;
                    float lift = speedNorm + (driftSlide || burnout || launchSpin ? 0.43F : 0.0F);
                    float vy = (fine ? 1.08F + 1.68F * lift : 0.55F + 0.65F * lift) + rng.nextFloat() * 0.65F;

                    float shade = 0.94F + rng.nextFloat() * 0.10F;
                    float alpha = Math.min(0.55F, (0.26F + 0.16F * speedNorm) * mat.dustScale * dustUserInt);
                    float startR = (0.34F + 0.12F * speedNorm) * (0.78F + 0.22F * spreadMul);
                    float maxR = (2.25F + 1.00F * speedNorm + rng.nextFloat() * 0.55F) * mat.dustScale * spreadMul;
                    float life = 4.2F + 1.8F * speedNorm + rng.nextFloat() * 1.2F;
                    addPuff(sx, sy, sz, wheelWY[w], vx, vy, vz, startR, fine ? maxR : maxR * 0.32F,
                            clamp01(mat.dustR * shade), clamp01(mat.dustG * shade), clamp01(mat.dustB * shade),
                            alpha, fine ? life * 0.84F : 1.15F + speedNorm * 0.48F,
                            fine ? -0.24F : -2.6F, fine ? 1.28F : 1.65F, blkLight, true, rng);
                }
            }
        }
    }

    /** 每帧推进物理模拟与老化清理（由渲染器在绘制前调用一次）。 */
    public static void stepSimulation() {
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
        nextSkidSlot = 0;
        nextPuffSlot = 0;
        aliveSkidCount = 0;
        alivePuffCount = 0;
        VEHICLES.clear();
        lastStepSec = -1.0F;
    }

    private static void addSkidSegment(double x0, double y0, double z0,
                                       double x1, double y1, double z1,
                                       float right0X, float right0Z,
                                       float right1X, float right1Z,
                                       float halfWidth0, float halfWidth1,
                                       float r, float g, float b, float alpha,
                                       float birthSec, float lifetimeSec) {
        SkidSegment seg = SKIDS[nextSkidSlot];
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

    private static void addPuff(double x, double y, double z, double groundY,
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
        p.alive = true;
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
            if (Math.abs(top - baseY) <= 0.75D) {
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
