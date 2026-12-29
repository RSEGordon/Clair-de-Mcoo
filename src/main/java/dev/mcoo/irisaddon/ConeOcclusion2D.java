package dev.mcoo.irisaddon;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 光锥内部的 <b>2D 圆盘均匀射线遮挡</b>（Round 1 的核心重制）。
 *
 * <h2>为什么不再是 1D 外圈射线</h2>
 * <p>旧实现（官方 {@code BeamOcclusion}）只在锥面圆周上打 N 条射线，片元着色器再用
 * “中点所在扇区”的 {@code midCut} 做<b>单扇区硬平面截断</b>。这带来两个实服可见的缺陷：</p>
 * <ul>
 *   <li>屋檐/方块只挡住外圈某几条射线时，整个扇区被一个平面切断 → 天空出现笔直的“刀切线”；</li>
 *   <li>两束光交叉处，两个扇区的 cut 平面互相切割 → 出现暗楔块 / 地面黑月牙。</li>
 * </ul>
 * <p>本类改为在<b>垂直于光轴的归一化圆盘</b> {@code (ux, uy) ∈ [-1, 1]²} 上按 {@code G × G}
 * 均匀采样，每条射线都从灯口出发、方向 {@code normalize(axis + tanHalf·(ux·side + uy·side2))}。
 * 这样光锥内部每一小块立体角都有真实遮挡数据，着色器用硬件 {@code GL_LINEAR} 双线性插值读取，
 * 阴影边缘自然连续，不再有扇区硬平面。</p>
 *
 * <h2>圆外格点 radial clamp/pad</h2>
 * <p>只有 {@code ux² + uy² <= 1.08} 的“圆内”格点才真正发射射线（光锥是圆的）。圆外格点用
 * 沿同一半径方向最近的圆内有效格点数据填充，避免 {@code GL_LINEAR} 在最外缘采到 0 值而在
 * 光锥边缘描出一圈黑边。</p>
 *
 * <h2>更新策略</h2>
 * <p>按小批次分摊到多个 tick，只发布完整结果。方块、区块和实体按受影响的射线
 * 增量更新。静态网格不按固定周期重投。</p>
 *
 * <h2>数据布局</h2>
 * <p>{@link Grid} 里是三组 RGBA32F 行数据（各 {@code G × G × 4} 个 float），渲染器把它们
 * 分别上传到<b>三张独立纹理</b>（绝不拼在同一张纹理的不同行，否则 {@code GL_LINEAR} 会跨行串色）：</p>
 * <ul>
 *   <li>{@code cutCross}：{@code (cut, cross0, cross1, 1.0)}</li>
 *   <li>{@code col1}：{@code (color1.rgb, 1.0)} 穿过第 1 层玻璃后的颜色</li>
 *   <li>{@code col2}：{@code (color2.rgb, 1.0)} 穿过第 2 层玻璃后的颜色</li>
 * </ul>
 * <p>所有长度都是“从锥顶（apex）沿光轴量的轴向距离”，与着色器里的 {@code axial} 完全同口径。</p>
 */
public final class ConeOcclusion2D {
    private static final Logger LOGGER = LoggerFactory.getLogger(McooLightIrisAddon.MOD_ID);

    /** 只有这么多格点（含容差）真正发射射线。 */
    private static final float DISK_LIMIT = 1.08f;
    /** 圆外格点回填时用的“略小于 1.08”的半径。 */
    private static final float PAD_RADIUS = 1.0790f;
    /** 一条射线最多穿过多少层玻璃（超过就继续穿透但不再记录）。 */
    private static final int MAX_GLASS_LAYERS = 2;
    /** 单条射线的物理层数安全上限（防病态场景死循环）。 */
    private static final int MAX_RAY_STEPS = 16;
    /** 从玻璃方块里往外挪的余量（格）。 */
    private static final double GLASS_PROGRESS = 1.0E-4;
    /** 只算玩家周围这么多格内的灯（覆盖远距与高空 3D 斜距）。 */
    public static final double LAMP_RADIUS = 512.0;
    /** 每 tick 最多重算多少盏灯。 */
    private static final int MAX_BEAMS_PER_TICK = 4;
    // At most 64 rays per cold lamp while the full-resolution tick job waits.
    static final int STARTUP_SIZE = 8;
    private static EntityModelShadowPass playerShadows;
    /** 每 tick 射线计算的软时间预算（纳秒）；每 16 个格点检查一次。 */
    private static final long TICK_BUDGET_NANOS = 3_000_000L;
    /** 同一盏灯的实体检查间隔（tick）。 */
    private static final int REFRESH_INTERVAL_TICKS = 4;
    /** 这么久没被渲染到的灯从缓存里删掉（tick）。 */
    private static final int STALE_TICKS = 40;
    /** 配置比较容差。 */
    private static final float CONFIG_EPSILON = 1.0E-3f;
    private static final double ORIGIN_EPSILON_SQ = 4.0E-4;
    private static final float AXIS_EPSILON = 0.9999f;
    /** 无交界面哨兵值，与着色器里的 INF 一致。 */
    public static final float NO_CROSSING = 1.0e6f;
    private static final double MIN_AXIS_COS = 1.0E-4;

    private static final Map<Long, Entry> CACHE = new ConcurrentHashMap<>();
    private static final ArrayDeque<Long> QUEUE = new ArrayDeque<>();
    private static final Set<Long> QUEUED = new HashSet<>();
    private static final float[] HIT = new float[9];

    private static int tickCounter;
    private static ClientLevel lastLevel;
    private static boolean announced;
    private static boolean failureLogged;

    private ConeOcclusion2D() {
    }

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    /**
     * 渲染线程每帧对每盏灯调用：登记“这盏灯本帧可见”，必要时排队重算，并返回可用的遮挡图。
     *
     * @return 与当前参数匹配的 {@link Grid}；首次出现 / 参数刚变化时返回 {@code null}
     */
    public static Grid observe(BlockPos pos, double originX, double originY, double originZ,
                               Vector3f axis, float range, float angleDeg, float startOffset) {
        return observe(pos, originX, originY, originZ, axis, range, angleDeg, startOffset, 0f, null);
    }

    static Grid forLamp(Minecraft client, BlockPos pos, VolumetricBeam beam) {
        if (!client.isSameThread() || client.level == null) return null;
        if (client.level != lastLevel) {
            clear();
            lastLevel = client.level;
        }
        return observe(pos, beam.originX(), beam.originY(), beam.originZ(), beam.axis(),
                beam.range(), beam.angleDeg(), beam.startOffset(),
                beam.isLaser() ? beam.apertureRadius() : 0f, client.level);
    }

    private static Grid observe(BlockPos pos, double originX, double originY, double originZ,
                        Vector3f axis, float range, float angleDeg, float startOffset, float parallelRadius,
                        ClientLevel drawLevel) {
        if (!IrisCompat.shadersActive() || pos == null || axis == null) {
            return null;
        }
        try {
            int gridSize = IrisAddonConfig.beamGridSize();
            long key = pos.asLong();
            Entry entry = CACHE.get(key);
            int frame = VolumetricBeamCollector.frame();
            // A return from the GPU path must not resurrect a pre-switch CPU shadow.
            if (entry == null || frame - entry.lastFrame > 1
                    || entry.parallelRadius != parallelRadius || !entry.matches(originX, originY, originZ, axis, range, angleDeg,
                    startOffset, gridSize)) {
                entry = new Entry(originX, originY, originZ, new Vector3f(axis), range, angleDeg,
                        startOffset, gridSize, tickCounter, parallelRadius);
                CACHE.put(key, entry);
            }
            entry.lastSeenTick = tickCounter;
            entry.lastFrame = frame;
            if (entry.grid == null || entry.dirty != null || tickCounter >= entry.nextRefreshTick) {
                entry.nextRefreshTick = tickCounter + REFRESH_INTERVAL_TICKS;
                enqueue(key);
            }
            // Paused replays may not tick. A rotating fixture may change pose
            // before the full map is ready. Never render either one unoccluded.
            if (entry.grid == null && drawLevel != null) {
                Build preview = new Build(drawLevel, entry, STARTUP_SIZE, null);
                preview.advance(drawLevel, Long.MAX_VALUE);
                entry.grid = preview.grid;
            }
            return entry.grid;
        } catch (Throwable throwable) {
            logFailure("observe", throwable);
            return null;
        }
    }

    /** 客户端每 tick 调用（由 {@code MinecraftTickIrisMixin} 注入）。 */
    public static void tick(Minecraft minecraft) {
        if (!IrisCompat.shadersActive()) {
            if (!CACHE.isEmpty()) {
                clear();
            }
            return;
        }
        try {
            tickInternal(minecraft);
        } catch (Throwable throwable) {
            logFailure("tick", throwable);
        }
    }

    public static void clear() {
        playerShadows = null;
        CACHE.clear();
        QUEUE.clear();
        QUEUED.clear();
        tickCounter = 0;
        lastLevel = null;
        announced = false;
    }

    /** 当前缓存条目数（诊断用）。 */
    public static int cachedBeams() {
        return CACHE.size();
    }

    // ------------------------------------------------------------------
    // Tick scheduler
    // ------------------------------------------------------------------

    private static void tickInternal(Minecraft minecraft) {
        if (minecraft == null) {
            return;
        }
        ClientLevel level = minecraft.level;
        LocalPlayer player = minecraft.player;
        if (level == null || player == null) {
            clear();
            return;
        }
        if (level != lastLevel) {
            // Dimension / server change: every cached hit is meaningless.
            CACHE.clear();
            QUEUE.clear();
            QUEUED.clear();
            lastLevel = level;
            tickCounter = 0;
        }
        tickCounter++;
        pruneStale();
        if (QUEUE.isEmpty()) {
            return;
        }
        long started = System.nanoTime();
        int done = 0;
        double maxDistanceSq = LAMP_RADIUS * LAMP_RADIUS;
        while (done < MAX_BEAMS_PER_TICK && !QUEUE.isEmpty()) {
            Long key = QUEUE.poll();
            QUEUED.remove(key);
            if (key == null) {
                continue;
            }
            Entry entry = CACHE.get(key);
            if (entry == null) {
                continue;
            }
            if (entry.lastSeenTick < tickCounter - STALE_TICKS) {
                CACHE.remove(key);
                continue;
            }
            if (entry.origin.distanceToSqr(player.getX(), player.getY(), player.getZ()) > maxDistanceSq) {
                continue;
            }
            if (VolumetricBeamCollector.frame() - entry.lastFrame > 1) {
                entry.build = null;
                continue;
            }
            if (entry.build == null) {
                Grid base = entry.grid != null && entry.grid.size == entry.gridSize ? entry.grid : null;
                entry.build = new Build(level, entry, entry.gridSize, base);
                entry.dirty = null;
            }
            Build job = entry.build;
            if (!job.advance(level, started + TICK_BUDGET_NANOS)) {
                enqueue(key);
                break;
            }
            entry.grid = job.grid;
            entry.lastBoxes = job.boxes;
            entry.lastPlayers = job.playerBounds;
            entry.build = null;
            entry.nextRefreshTick = tickCounter + REFRESH_INTERVAL_TICKS;
            done++;
            if (System.nanoTime() - started > TICK_BUDGET_NANOS) {
                break;
            }
        }
        if (!announced && done > 0) {
            announced = true;
            LOGGER.info("光锥 2D 圆盘遮挡已启用：{}×{} 格均匀射线 / 每 {} tick 检查实体 / 每 tick 最多 {} 盏"
                            + "（圆外格点 radial clamp，GL_LINEAR 无黑边）",
                    IrisAddonConfig.beamGridSize(), IrisAddonConfig.beamGridSize(),
                    REFRESH_INTERVAL_TICKS, MAX_BEAMS_PER_TICK);
        }
    }

    private static void enqueue(long key) {
        if (QUEUED.add(key)) {
            QUEUE.add(key);
        }
    }

    private static void pruneStale() {
        if (CACHE.isEmpty()) {
            return;
        }
        CACHE.entrySet().removeIf(entry -> entry.getValue().lastSeenTick < tickCounter - STALE_TICKS);
    }

    // ------------------------------------------------------------------
    // Ray grid build
    // ------------------------------------------------------------------

    // Events outside the camera-centred voxel window also affect CPU rays.
    static void changed(ClientLevel level, int x, int y, int z, boolean column) {
        if (level != lastLevel || CACHE.isEmpty()) return;
        AABB affected = column
                ? new AABB(x, -65536, z, x + 16, 65536, z + 16).inflate(1)
                : new AABB(x, y, z, x + 1, y + 1, z + 1).inflate(1);
        for (Entry e : CACHE.values()) {
            if (e.bounds.intersects(affected)) e.dirty = e.dirty == null ? affected : e.dirty.minmax(affected);
        }
    }

    private static final class Disk {
        final int size;
        final float[] uv;
        final int[] sources;

        Disk(int size) {
            this.size = size;
            uv = new float[size];
            for (int i = 0; i < size; i++) uv[i] = ((i + 0.5f) / size) * 2.0f - 1.0f;
            sources = new int[size * size];
            boolean[] valid = new boolean[sources.length];
            for (int i = 0; i < sources.length; i++) {
                float x = uv[i % size], y = uv[i / size];
                valid[i] = x*x + y*y <= DISK_LIMIT;
            }
            for (int i = 0; i < sources.length; i++) {
                if (valid[i]) { sources[i] = i; continue; }
                float x = uv[i % size], y = uv[i / size];
                float scale = PAD_RADIUS / (float)Math.sqrt(x*x + y*y);
                sources[i] = nearestValid(x * scale, y * scale, size, valid);
            }
        }
    }

    private static final Map<Integer, Disk> DISKS = new java.util.HashMap<>();

    private static final class Build {
        final Entry lamp;
        final Disk disk;
        final Grid grid, base;
        final List<AABB> boxes, playerBounds;
        final List<EntityModelShadowPass.EntityTriangles> players;
        final List<AABB> changed = new ArrayList<>();
        final Vector3f axis, side, side2;
        final float tanHalf, coneLen;
        int cursor;

        Build(ClientLevel level, Entry e, int size, Grid base) {
            this.base = base;
            lamp = e;
            axis = new Vector3f(e.axis).normalize();
            Vector3f[] basis = VolumetricBeam.basis(axis);
            side = basis[0];
            side2 = basis[1];
            tanHalf = (float)Math.tan(Math.toRadians(e.angleDeg * .5));
            coneLen = Math.max(.01f, e.range - e.startOffset);
            disk = DISKS.computeIfAbsent(size, Disk::new);
            List<Entity> avatars = new ArrayList<>();
            boxes = BeamEntityOccluder.collect(level, e.originX, e.originY, e.originZ,
                    axis, e.range, e.angleDeg, e.startOffset, -1, avatars);
            if (!avatars.isEmpty()) {
                if (playerShadows == null) playerShadows = new EntityModelShadowPass();
                playerShadows.beginFrame(Minecraft.getInstance(), level, BeamEntityOccluder.currentPartialTick());
                playerShadows.captureEntities(level, avatars);
                players = List.copyOf(playerShadows.frameEntityTriangles());
            } else players = List.of();
            playerBounds = players.stream().map(EntityModelShadowPass.EntityTriangles::worldBounds).toList();
            if (base != null) {
                if (e.dirty != null) changed.add(e.dirty);
                if (!boxes.equals(e.lastBoxes)) {
                    changed.addAll(e.lastBoxes);
                    changed.addAll(boxes);
                }
                // Player poses can change even if their bounding boxes don't.
                changed.addAll(e.lastPlayers);
                changed.addAll(playerBounds);
            }
            grid = base != null && changed.isEmpty() ? base : new Grid(size);
        }

        boolean advance(ClientLevel level, long deadline) {
            if (grid == base) return true;
            int size = disk.size;
            int cells = disk.sources.length;
            while (cursor < cells * 2) {
                int limit = Math.min(cursor + 16, cells * 2);
                for (; cursor < limit; cursor++) {
                    if (cursor >= cells) {
                        int dst = cursor - cells, src = disk.sources[dst];
                        if (src < 0) grid.writeCell(dst, coneLen, NO_CROSSING, NO_CROSSING,1,1,1,1,1,1);
                        else if (src != dst) grid.copyCell(src, dst);
                        continue;
                    }
                    if (disk.sources[cursor] != cursor) continue;
                    if (castRay(level, lamp.origin, axis, side, side2, tanHalf, coneLen, -lamp.startOffset,
                            disk.uv[cursor % size], disk.uv[cursor / size], lamp.parallelRadius,
                            boxes, players, base == null ? null : changed)) {
                        grid.writeCell(cursor, HIT[0], HIT[1], HIT[2], HIT[3], HIT[4], HIT[5], HIT[6], HIT[7], HIT[8]);
                    } else grid.copyCell(base, cursor, cursor);
                }
                if (cursor < cells * 2 && System.nanoTime() >= deadline) return false;
            }
            return true;
        }
    }

    private static int nearestValid(float px, float py, int gridSize, boolean[] valid) {
        int cx = Math.max(0, Math.min(gridSize - 1,
                Math.round(((px + 1.0f) * 0.5f) * gridSize - 0.5f)));
        int cy = Math.max(0, Math.min(gridSize - 1,
                Math.round(((py + 1.0f) * 0.5f) * gridSize - 0.5f)));
        if (valid[cy * gridSize + cx]) {
            return cy * gridSize + cx;
        }
        for (int radius = 1; radius <= 4; radius++) {
            int best = -1;
            float bestDistance = Float.MAX_VALUE;
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) != radius) {
                        continue;
                    }
                    int x = cx + dx;
                    int y = cy + dy;
                    if (x < 0 || y < 0 || x >= gridSize || y >= gridSize) {
                        continue;
                    }
                    if (!valid[y * gridSize + x]) {
                        continue;
                    }
                    float distance = dx * dx + dy * dy;
                    if (distance < bestDistance) {
                        bestDistance = distance;
                        best = y * gridSize + x;
                    }
                }
            }
            if (best >= 0) {
                return best;
            }
        }
        return -1;
    }

    /**
     * 一条射线：沿锥面母线走，穿过可透光玻璃时记下交点/颜色并继续，直到第一个不透光方块。
     * 结果写进 {@link #HIT}：{@code [cut, cross0, cross1, c1r, c1g, c1b, c2r, c2g, c2b]}。
     */
    private static boolean castRay(ClientLevel level, Vec3 origin, Vector3f axis, Vector3f side, Vector3f side2,
                                float tanHalf, float coneLen, float axialOrigin, float ux, float uy, float parallelRadius,
                                List<AABB> entityOccluders, List<EntityModelShadowPass.EntityTriangles> players,
                                List<AABB> changed) {
        HIT[0] = coneLen;
        HIT[1] = NO_CROSSING;
        HIT[2] = NO_CROSSING;
        HIT[3] = 1.0f;
        HIT[4] = 1.0f;
        HIT[5] = 1.0f;
        HIT[6] = 1.0f;
        HIT[7] = 1.0f;
        HIT[8] = 1.0f;

        Vector3f radial = new Vector3f(side).mul(ux).fma(uy, side2);
        if (parallelRadius > 0f) {
            origin = origin.add(radial.x * parallelRadius, radial.y * parallelRadius, radial.z * parallelRadius);
        }
        Vector3f direction = new Vector3f(axis).fma(tanHalf, radial).normalize();
        double axisCos = direction.dot(axis);
        if (axisCos < MIN_AXIS_COS) {
            return true;
        }
        double maxDistance = Math.max(0.0, coneLen - axialOrigin) / axisCos;
        if (maxDistance <= 0.0) {
            return true;
        }
        if (changed != null) {
            boolean affected = false;
            for (AABB box : changed) {
                if (EntityModelShadowPass.rayHitsAabb(box, origin.x, origin.y, origin.z,
                        direction.x, direction.y, direction.z, maxDistance)) {
                    affected = true;
                    break;
                }
            }
            if (!affected) return false;
        }
        float cross0 = NO_CROSSING;
        float cross1 = NO_CROSSING;
        int color1 = 0xFFFFFF;
        int color2 = 0xFFFFFF;
        int runningColor = 0xFFFFFF;
        int glassLayers = 0;
        int lastGlassTint = -1;
        // Trace once per ray, even through several transparent blocks.
        double playerDistance = players.isEmpty() ? Double.POSITIVE_INFINITY :
                EntityModelShadowPass.intersectSnapshot(players, origin.x, origin.y, origin.z,
                        direction.x, direction.y, direction.z, maxDistance, -1, null);
        double progress = 0.0;
        for (int guard = 0; guard <= MAX_RAY_STEPS; guard++) {
            double remaining = maxDistance - progress;
            if (remaining <= GLASS_PROGRESS) {
                break;
            }
            Vec3 from = origin.add(direction.x() * progress, direction.y() * progress,
                    direction.z() * progress);
            Vec3 to = origin.add(direction.x() * maxDistance, direction.y() * maxDistance,
                    direction.z() * maxDistance);
            BlockHitResult hit = level.clip(new ClipContext(from, to,
                    ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, CollisionContext.empty()));
            boolean blockHit = hit.getType() == HitResult.Type.BLOCK;
            double blockDistance = blockHit ? hit.getLocation().distanceTo(origin) : maxDistance;
            // Round 4: entity ray cut happens before the block cut, so players/mobs inside the
            // beam cast a real volumetric silhouette in the CPU 2D path too.
            double entityDistance = Math.min(playerDistance, nearestEntityDistance(entityOccluders, from, to, origin));
            if (entityDistance < blockDistance && entityDistance <= maxDistance) {
                HIT[0] = clamp((float) (axialOrigin + entityDistance * axisCos), 0.0f, coneLen);
                writeGlassTints(cross0, cross1, color1, color2, glassLayers);
                return true;
            }
            if (!blockHit) {
                break;
            }
            double distance = hit.getLocation().distanceTo(origin);
            float axial = clamp((float) (axialOrigin + distance * axisCos), 0.0f, coneLen);
            BlockPos pos = hit.getBlockPos();
            BlockState state = level.getBlockState(pos);
            if (!isTransmissiveGlass(state)) {
                HIT[0] = axial;
                writeGlassTints(cross0, cross1, color1, color2, glassLayers);
                return true;
            }
            int glassTint = stainedTintOf(state);
            if (glassTint >= 0) {
                if (glassLayers == 0) {
                    if (axial > 0.05f) {
                        cross0 = axial;
                        runningColor = glassTint;
                        color1 = runningColor;
                        glassLayers = 1;
                        lastGlassTint = glassTint;
                    }
                } else if (glassTint != lastGlassTint && axial > cross0 + 0.05f) {
                    runningColor = beaconMixTint(runningColor, glassTint);
                    if (glassLayers == 1) {
                        cross1 = axial;
                    }
                    color2 = runningColor;
                    glassLayers++;
                    lastGlassTint = glassTint;
                } else if (glassTint == lastGlassTint && glassLayers >= 2) {
                    runningColor = beaconMixTint(runningColor, glassTint);
                    color2 = runningColor;
                }
            }
            double exit = exitDistance(from, direction, pos);
            progress += (exit > GLASS_PROGRESS ? exit : 0.5) + GLASS_PROGRESS;
        }
        writeGlassTints(cross0, cross1, color1, color2, glassLayers);
        return true;
    }

    /**
     * 射线 {@code from -> to} 与实体包围盒的最近交点距离（距灯口 {@code origin}）。
     * 没有交点时返回 {@link Double#POSITIVE_INFINITY}。
     */
    private static double nearestEntityDistance(List<AABB> boxes, Vec3 from, Vec3 to, Vec3 origin) {
        if (boxes == null || boxes.isEmpty()) {
            return Double.POSITIVE_INFINITY;
        }
        double best = Double.POSITIVE_INFINITY;
        for (AABB box : boxes) {
            if (box == null) {
                continue;
            }
            Optional<Vec3> hit = box.clip(from, to);
            if (hit.isEmpty()) {
                continue;
            }
            double distance = hit.get().distanceTo(origin);
            if (distance > 0.05D && distance < best) {
                best = distance;
            }
        }
        return best;
    }

    private static void writeGlassTints(float cross0, float cross1, int color1, int color2, int glassLayers) {
        if (glassLayers <= 0) {
            return;
        }
        HIT[1] = cross0;
        putColor(HIT, 3, liftBeaconColor(color1));
        if (glassLayers >= 2) {
            HIT[2] = cross1;
            putColor(HIT, 6, liftBeaconColor(color2));
        }
    }

    private static void putColor(float[] target, int offset, int rgb) {
        target[offset] = ((rgb >> 16) & 0xFF) / 255.0f;
        target[offset + 1] = ((rgb >> 8) & 0xFF) / 255.0f;
        target[offset + 2] = (rgb & 0xFF) / 255.0f;
    }

    /** 射线从 {@code from} 出发、离开方块 {@code pos} 的立方体所需的距离。 */
    private static double exitDistance(Vec3 from, Vector3f direction, BlockPos pos) {
        double x = axisExit(from.x, direction.x(), pos.getX());
        double y = axisExit(from.y, direction.y(), pos.getY());
        double z = axisExit(from.z, direction.z(), pos.getZ());
        double exit = Math.min(x, Math.min(y, z));
        return Double.isFinite(exit) && exit > 0.0 ? exit : 0.0;
    }

    private static double axisExit(double start, double direction, int blockMin) {
        if (Math.abs(direction) < 1.0E-7) {
            return Double.POSITIVE_INFINITY;
        }
        return direction > 0.0 ? (blockMin + 1.0 - start) / direction : (blockMin - start) / direction;
    }

    /**
     * 可透光玻璃：玻璃 / 染色玻璃 / 玻璃板 / 染色玻璃板（命名空间 {@code minecraft}）。
     * <p><b>遮光玻璃 {@code minecraft:tinted_glass} 不算</b>——它照常挡住光柱。</p>
     */
    private static boolean isTransmissiveGlass(BlockState state) {
        String path = blockPath(state);
        if (path == null || path.equals("tinted_glass")) {
            return false;
        }
        return path.equals("glass")
                || path.endsWith("_stained_glass")
                || path.equals("glass_pane")
                || path.endsWith("_stained_glass_pane");
    }

    /** 染色玻璃的染色（0xRRGGBB，已拉满亮度）；普通透明玻璃返回 {@code -1}（不占位不混色）。 */
    private static int stainedTintOf(BlockState state) {
        String path = blockPath(state);
        if (path == null) {
            return -1;
        }
        int stained = path.indexOf("_stained_");
        if (stained < 0) {
            return -1;
        }
        DyeColor dye = DyeColor.byName(path.substring(0, stained), DyeColor.WHITE);
        return dye.getTextureDiffuseColor() & 0xFFFFFF;
    }

    private static String blockPath(BlockState state) {
        Identifier id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (id == null || !Identifier.DEFAULT_NAMESPACE.equals(id.getNamespace())) {
            return null;
        }
        return id.getPath();
    }

    /** 仅在最终输出时温和提亮，保留原版信标色相比例且让黑/灰烟熏玻璃保持暗度。 */
    private static int liftBeaconColor(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        float peak = Math.max(r, Math.max(g, b)) / 255.0f;
        float scale = peak > 0.20f ? (1.0f + (1.0f / peak - 1.0f) * 0.45f) : 1.0f;
        int nr = Math.min(255, Math.round(r * scale));
        int ng = Math.min(255, Math.round(g * scale));
        int nb = Math.min(255, Math.round(b * scale));
        return (nr << 16) | (ng << 8) | nb;
    }

    /** 原版信标光柱混色：在原始 DyeColor 空间做 50/50 线性 RGB 平均，与 BeaconBlockEntity 一致。 */
    private static int beaconMixTint(int current, int nextGlass) {
        int r = (((current >> 16) & 0xFF) + ((nextGlass >> 16) & 0xFF)) / 2;
        int g = (((current >> 8) & 0xFF) + ((nextGlass >> 8) & 0xFF)) / 2;
        int b = ((current & 0xFF) + (nextGlass & 0xFF)) / 2;
        return (r << 16) | (g << 8) | b;
    }

    private static float clamp(float value, float min, float max) {
        if (!Float.isFinite(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }

    private static void logFailure(String where, Throwable throwable) {
        if (failureLogged) {
            return;
        }
        failureLogged = true;
        LOGGER.warn("光锥 2D 遮挡 {} 失败（后续相同错误不再记录；遮挡只是观感增强）", where, throwable);
    }

    // ------------------------------------------------------------------
    // Data types
    // ------------------------------------------------------------------

    /** 一盏灯的 2D 圆盘遮挡数据；发布后不再修改，渲染线程只读。 */
    public static final class Grid {
        private final int size;
        private final float[] cutCross;
        private final float[] col1;
        private final float[] col2;

        private Grid(int size) {
            this.size = size;
            int cells = size * size;
            this.cutCross = new float[cells * 4];
            this.col1 = new float[cells * 4];
            this.col2 = new float[cells * 4];
        }

        public int size() {
            return size;
        }

        /** {@code (cut, cross0, cross1, 1.0)}，每格 4 个 float。 */
        public float[] cutCross() {
            return cutCross;
        }

        /** {@code (color1.rgb, 1.0)}，每格 4 个 float。 */
        public float[] color1() {
            return col1;
        }

        /** {@code (color2.rgb, 1.0)}，每格 4 个 float。 */
        public float[] color2() {
            return col2;
        }

        private void writeCell(int cell, float cut, float cross0, float cross1,
                               float c1r, float c1g, float c1b, float c2r, float c2g, float c2b) {
            int offset = cell * 4;
            cutCross[offset] = cut;
            cutCross[offset + 1] = cross0;
            cutCross[offset + 2] = cross1;
            cutCross[offset + 3] = 1.0f;
            col1[offset] = c1r;
            col1[offset + 1] = c1g;
            col1[offset + 2] = c1b;
            col1[offset + 3] = 1.0f;
            col2[offset] = c2r;
            col2[offset + 1] = c2g;
            col2[offset + 2] = c2b;
            col2[offset + 3] = 1.0f;
        }

        private void copyCell(int source, int target) {
            copyCell(this, source, target);
        }

        private void copyCell(Grid src, int source, int target) {
            int from = source * 4;
            int to = target * 4;
            System.arraycopy(src.cutCross, from, cutCross, to, 4);
            System.arraycopy(src.col1, from, col1, to, 4);
            System.arraycopy(src.col2, from, col2, to, 4);
        }
    }

    /** 一盏灯的缓存条目（参数快照 + 最近结果 + 调度状态）。 */
    private static final class Entry {
        private final double originX;
        private final double originY;
        private final double originZ;
        private final Vec3 origin;
        private final Vector3f axis;
        private final float range;
        private final float angleDeg;
        private final float startOffset, parallelRadius;
        private final int gridSize;

        private final AABB bounds;
        private AABB dirty;
        private List<AABB> lastBoxes = List.of(), lastPlayers = List.of();
        private Build build;
        private Grid grid;
        private int lastSeenTick;
        private int lastFrame;
        private int nextRefreshTick;

        private Entry(double originX, double originY, double originZ, Vector3f axis,
                      float range, float angleDeg, float startOffset, int gridSize, int nowTick, float parallelRadius) {
            this.parallelRadius = parallelRadius;
            this.originX = originX;
            this.originY = originY;
            this.originZ = originZ;
            this.origin = new Vec3(originX, originY, originZ);
            double radius = Math.max(0, Math.tan(Math.toRadians(angleDeg * .5)) * range);
            this.bounds = new AABB(origin, origin.add(axis.x * range, axis.y * range, axis.z * range))
                    .inflate(1 + 1.04 * (radius + parallelRadius));
            this.axis = axis;
            this.range = range;
            this.angleDeg = angleDeg;
            this.startOffset = startOffset;
            this.gridSize = gridSize;
            this.lastSeenTick = nowTick;
            this.nextRefreshTick = nowTick;
        }

        private boolean matches(double x, double y, double z, Vector3f newAxis, float newRange,
                                float newAngleDeg, float newStartOffset, int newGridSize) {
            if (gridSize != newGridSize) {
                return false;
            }
            if (Math.abs(range - newRange) > CONFIG_EPSILON
                    || Math.abs(angleDeg - newAngleDeg) > CONFIG_EPSILON
                    || Math.abs(startOffset - newStartOffset) > CONFIG_EPSILON) {
                return false;
            }
            double dx = originX - x;
            double dy = originY - y;
            double dz = originZ - z;
            if (dx * dx + dy * dy + dz * dz > ORIGIN_EPSILON_SQ) {
                return false;
            }
            float ax = axis.x;
            float ay = axis.y;
            float az = axis.z;
            float bx = newAxis.x;
            float by = newAxis.y;
            float bz = newAxis.z;
            double lengthA = Math.sqrt(ax * ax + ay * ay + az * az);
            double lengthB = Math.sqrt(bx * bx + by * by + bz * bz);
            if (lengthA < 1.0E-6 || lengthB < 1.0E-6) {
                return false;
            }
            double dot = (ax * bx + ay * by + az * bz) / (lengthA * lengthB);
            return dot >= AXIS_EPSILON;
        }
    }
}
