package dev.mcoo.irisaddon;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.joml.Matrix4f;
import org.joml.Vector4f;

import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * 周围世界发光方块增量扫描器（**无 Iris 依赖，零卡帧**）。
 *
 * <p>为原版与模组世界发光方块（火把、灵魂火把、灯笼、灵魂灯笼、末地烛、蜡烛、海晶灯、
 * 萤石、蛙明灯、红石灯、菌光体、铜灯、信标等）提供与 {@code BlockDisplay} 完全同口径的
 * 屏幕空间光晕与光圈星芒：</p>
 * <ul>
 *   <li>利用 {@link PalettedContainer#maybeHas} 在纳秒级跳过 90%+ 不含光源的区块段；</li>
 *   <li>每段缓存光源列表与内容指纹，每帧软预算 0.4ms 错峰刷新；</li>
 *   <li>沿用与 {@code BlockDisplay} 完全一致的三大阈值：{@code starburst.minBrightness}、
 *       {@code starburst.maxWorldRadius}、{@code starburst.maxScreenPx}；</li>
 *   <li>自动将大实心块（如海晶灯/萤石）的光点向相机方向前移至朝向面表层，防止方块自身深度自遮挡。</li>
 * </ul>
 */
public final class WorldLightBlockScanner {
    private static final int MAX_SUBMITTED_PER_FRAME = 1536;
    private static final LightRounds ROUNDS = new LightRounds(32 * 18 * 2);
    private static final Vector4f CLIP = new Vector4f();
    /** 每帧最多扫描/复查的区块段数与软时间预算（0.4 ms）。 */
    private static final int MAX_SCANS_PER_FRAME = 14;
    private static final long SCAN_BUDGET_NANOS = 400_000L;

    private static final Long2ObjectOpenHashMap<SectionCache> CACHE = new Long2ObjectOpenHashMap<>();
    private static final List<Candidate> SCRATCH = new ArrayList<>(256);
    private static final BlockPos.MutableBlockPos MUTABLE_POS = new BlockPos.MutableBlockPos();

    private static ClientLevel lastLevel;
    private static int sweepCursor;
    private static int windowX, windowZ, windowRadius = -1;

    private WorldLightBlockScanner() {
    }

    /** 每帧在 {@code IrisPointLightRenderer#render} 之前调用，增量更新缓存并提交可见方块光源。 */
    public static void collect(Minecraft minecraft) {
        boolean stars = (IrisAddonConfig.starburstEnabled() || HdrPhotoFrame.needsPoints())
                && IrisAddonConfig.starburstWorldBlocksEnabled();
        boolean halo = IrisAddonConfig.bloomWorldBlockHaloEnabled();
        if (!stars && !halo) {
            return;
        }
        if (minecraft == null || minecraft.level == null || minecraft.gameRenderer == null
                || minecraft.gameRenderer.mainCamera() == null) {
            return;
        }
        ClientLevel level = minecraft.level;
        if (level != lastLevel) {
            CACHE.clear();
            lastLevel = level;
            sweepCursor = 0;
        }
        Camera camera = minecraft.gameRenderer.mainCamera();
        Vec3 eye = camera.position();
        int centerCx = floorToInt(eye.x) >> 4;
        int centerCz = floorToInt(eye.z) >> 4;
        int radius = Math.clamp(minecraft.options.getEffectiveRenderDistance(), 5, 16);
        int minSecY = level.getMinSectionY();
        int maxSecY = level.getMaxSectionY();

        // 清理离开滑窗的旧区块段
        if (centerCx != windowX || centerCz != windowZ || radius != windowRadius) {
            Iterator<SectionCache> evictIt = CACHE.values().iterator();
            while (evictIt.hasNext()) {
                SectionCache sc = evictIt.next();
                if (Math.abs(sc.cx - centerCx) > radius || Math.abs(sc.cz - centerCz) > radius) {
                    if (!sc.lights.isEmpty()) VoxyLights.handoff(sc.cx, sc.cy, sc.cz);
                    evictIt.remove();
                }
            }
            windowX = centerCx;
            windowZ = centerCz;
            windowRadius = radius;
        }

        // 增量扫描：优先填补未缓存的新段，随后轮询复查方块变动（拆/放灯立即同步）
        int spanXZ = radius * 2 + 1;
        int spanY = Math.max(1, maxSecY - minSecY + 1);
        int totalSlots = spanXZ * spanXZ * spanY;
        long started = System.nanoTime();
        int scanned = 0;
        int step = 0;
        for (; step < Math.min(totalSlots, 1024) && scanned < MAX_SCANS_PER_FRAME; step++) {
            if (step > 0 && System.nanoTime() - started > SCAN_BUDGET_NANOS) {
                break;
            }
            int idx = (sweepCursor + step) % totalSlots;
            int dy = idx % spanY;
            int rem = idx / spanY;
            int dz = rem % spanXZ;
            int dx = rem / spanXZ;
            int cx = centerCx - radius + dx;
            int cy = minSecY + dy;
            int cz = centerCz - radius + dz;
            if (refreshSection(level, cx, cy, cz)) {
                scanned++;
            }
        }
        sweepCursor = (sweepCursor + Math.max(1, step)) % totalSlots;

        // Use only screen X/Y: Voxy geometry can lie beyond the vanilla far plane.
        var projection = IrisPipelineAccess.projection();
        Matrix4f vp = projection == null ? null : new Matrix4f(projection).mul(IrisPipelineAccess.viewMatrix(camera));
        float minB = IrisAddonConfig.starburstMinBrightness();
        SCRATCH.clear();
        for (SectionCache sc : CACHE.values()) {
            if (sc.lights.isEmpty() || level.getChunkSource().getChunkNow(sc.cx, sc.cz) == null) {
                continue;
            }
            for (BlockLight bl : sc.lights) {
                if (bl.emission < minB) {
                    continue;
                }
                double rx = bl.x - eye.x;
                double ry = bl.y - eye.y;
                double rz = bl.z - eye.z;
                double distSq = rx * rx + ry * ry + rz * rz;
                int tile = screenTile(vp, rx, ry, rz);
                if (distSq >= .09 && tile >= 0) SCRATCH.add(new Candidate(bl, rx, ry, rz, distSq, false, tile));
            }
        }
        // Voxy has no reliable local skylight for unloaded terrain. Skip its entire
        // candidate pass in daylight, keeping the mesh cache ready for dusk.
        float night = level.dimension() == Level.OVERWORLD ? nightVisibility(level.getOverworldClockTime()) : 1f;
        if (night > 0) {
            VoxyLights.collect(level, eye, (pos,state) -> {
                if (state.getLightEmission() < minB) return;
                int tile = screenTile(vp, pos.getX()+.5-eye.x, pos.getY()+.5-eye.y, pos.getZ()+.5-eye.z);
                if (tile < 0) return;
                BlockLight bl = extractBlockLight(level,state,pos);
                double x=bl.x-eye.x, y=bl.y-eye.y, z=bl.z-eye.z;
                SCRATCH.add(new Candidate(bl,x,y,z,x*x+y*y+z*z,true,tile + 32*18));
            });
        }
        if (SCRATCH.isEmpty()) {
            return;
        }
        int limit = Math.min(MAX_SUBMITTED_PER_FRAME, IrisPointLightCollector.remainingCapacity());
        if (limit <= 0) return;
        boolean crowded = SCRATCH.size() > limit;
        if (crowded) {
            // Round-robin by screen tile, with separate near and distant buckets.
            // Stable sort keeps the closest lamps first within each round.
            SCRATCH.sort(Comparator.comparingDouble(Candidate::distSq));
            ROUNDS.begin(SCRATCH.size());
            for (Candidate c : SCRATCH) ROUNDS.add(c.tile);
            ROUNDS.finish();
        }
        float denom = Math.max(1.0F, 15.0F - minB + 1.0F);
        // 夜间环境更暗时适度增强光晕，白昼自然克制
        int skyDarken = level.getSkyDarken();
        float nightBoost = 0.72F + 0.38F * Math.max(0.0F, Math.min(1.0F, skyDarken / 11.0F));

        int submitted = 0;
        for (int i = 0; i < SCRATCH.size() && submitted < limit && i < limit * 3; i++) {
            Candidate c = SCRATCH.get(crowded ? ROUNDS.index(i) : i);
            BlockLight bl = c.light;
            if (!c.distant && (!level.hasChunkAt(bl.pos) || level.getBlockState(bl.pos)!=bl.state)) continue;
            float visibility = night;
            if (!c.distant && night < 1f) {
                // Solid lamps can have zero skylight inside the block even in direct sun.
                BlockPos sample = bl.state.isSolidRender() ? MUTABLE_POS.set(bl.pos).move(0, 1, 0) : bl.pos;
                int sky = level.getBrightness(LightLayer.SKY, sample);
                float shelter = Math.clamp((12f - sky) / 8f, 0f, 1f);
                visibility += (1f - night) * shelter;
            }
            if (visibility <= 0f) continue;
            if (VoxyLights.blocked(level, bl.pos, new Vec3(bl.x, bl.y, bl.z), eye, c.distant)) continue;
            double dist = Math.sqrt(c.distSq);
            // 向相机方向微移至方块外表面前（对火把/灯笼仅 ~0.10 格，对 1×1 实心发光块 ~0.46 格），
            // 彻底避免实心灯块被自身前表面 depthtex0 自遮挡，同时墙壁与玩家依然严格遮挡！
            double pull = Math.min(dist * 0.45D, bl.surfacePull);
            float cx = (float) (c.rx - (c.rx / dist) * pull);
            float cy = (float) (c.ry - (c.ry / dist) * pull);
            float cz = (float) (c.rz - (c.rz / dist) * pull);

            float norm = Math.max(0.0F, Math.min(1.0F, (bl.emission - minB + 1.0F) / denom));
            // 柔和自然的光晕强度（不刺眼、不抢飞机强航行灯风头）
            // Use actual range, not view-space Z: rotating the camera must not
            // brighten lamps at the edges. Both HDR and screen consume this once.
            float haloIntensity = (0.36F + 0.42F * norm) * nightBoost * visibility
                    * WorldLightFalloff.gain(dist);
            float starWeight = 0.75F + 0.25F * norm;
            // halfWidth/halfHeight 沿用与 BlockDisplay 一致的真实包围半径，直接进入共享阈值过滤！
            IrisPointLightCollector.add(IrisPointLightCollector.PointLight.world(bl.pos.asLong(),
                    cx, cy, cz, bl.worldRadius, bl.r, bl.g, bl.b, haloIntensity, stars ? starWeight : 0));
            submitted++;
        }
    }

    private static int screenTile(Matrix4f vp, double x, double y, double z) {
        if (vp == null) return 0;
        vp.transform(CLIP.set((float)x, (float)y, (float)z, 1f));
        if (!(CLIP.w > .05f)) return -1;
        float u = CLIP.x / CLIP.w, v = CLIP.y / CLIP.w;
        if (Math.abs(u) > 1.08f || Math.abs(v) > 1.12f) return -1;
        return Math.clamp((int)((u+1)*16),0,31) + 32*Math.clamp((int)((v+1)*9),0,17);
    }

    static boolean hasSection(BlockPos pos) {
        return CACHE.containsKey(sectionKey(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4));
    }

    private static float nightVisibility(long ticks) {
        // Smoothly fade over 1500 ticks on either side of the night, even in a storm.
        int time = Math.floorMod(ticks, 24000);
        float t = Math.clamp(Math.min(time - 12000, 24000 - time) / 1500f, 0f, 1f);
        return t * t * (3f - 2f * t);
    }

    public static void clear() {
        CACHE.clear();
        SCRATCH.clear();
        lastLevel = null;
        sweepCursor = 0;
    }

    private static boolean refreshSection(ClientLevel level, int cx, int cy, int cz) {
        long key = sectionKey(cx, cy, cz);
        LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
        LevelChunkSection section = chunk == null ? null : chunk.getSections()[level.getSectionIndexFromSectionY(cy)];
        if (section == null || section.hasOnlyAir()) {
            SectionCache previous = CACHE.remove(key);
            if (chunk == null && previous != null && !previous.lights.isEmpty()) VoxyLights.handoff(cx, cy, cz);
            return false;
        }
        PalettedContainer<BlockState> states = section.getStates();
        // O(1) 调色板快筛：90%+ 不含发光方块的区块段直接跳过！
        if (!states.maybeHas(WorldLightBlockScanner::isEmissiveCandidate)) {
            CACHE.remove(key);
            return false;
        }
        SectionCache entry = CACHE.get(key);
        if (entry == null) {
            entry = new SectionCache(cx, cy, cz);
            CACHE.put(key, entry);
        }

        // 计算轻量指纹，未变则不重新提取形状
        long hash = 0xCBF29CE484222325L;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    BlockState s = states.get(x, y, z);
                    if (s.getLightEmission() > 0) {
                        int id = System.identityHashCode(s);
                        hash = (hash ^ ((x << 8) | (z << 4) | y) ^ id) * 0x100000001B3L;
                    }
                }
            }
        }
        if (entry.scanned && hash == entry.hash) {
            return true;
        }
        entry.hash = hash;
        entry.scanned = true;
        entry.lights.clear();

        int baseX = entry.cx << 4;
        int baseY = entry.cy << 4;
        int baseZ = entry.cz << 4;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    BlockState state = states.get(x, y, z);
                    if (!isEmissiveCandidate(state)) {
                        continue;
                    }
                    int bx = baseX + x;
                    int by = baseY + y;
                    int bz = baseZ + z;
                    MUTABLE_POS.set(bx, by, bz);
                    BlockLight light = extractBlockLight(level, state, MUTABLE_POS);
                    if (light != null) {
                        entry.lights.add(light);
                    }
                }
            }
        }
        return true;
    }

    static boolean isEmissiveCandidate(BlockState state) {
        if (state == null || state.getLightEmission() <= 0) {
            return false;
        }
        String path = blockPath(state);
        if (path == null) {
            return true;
        }
        // 排除大面积岩浆海、火焰与传送门，避免熔岩湖刷出上千颗星芒
        return !path.equals("light") && !path.equals("lava")
                && !path.equals("fire")
                && !path.equals("soul_fire")
                && !path.equals("nether_portal")
                && !path.equals("end_portal")
                && !path.equals("magma_block");
    }

    private static BlockLight extractBlockLight(ClientLevel level, BlockState state, BlockPos pos) {
        int emission = state.getLightEmission();
        String path = blockPath(state);
        double cx = pos.getX() + 0.5D;
        double cy = pos.getY() + 0.5D;
        double cz = pos.getZ() + 0.5D;
        float worldRadius = 0.5F;
        float surfacePull = 0.16F;

        try {
            VoxelShape shape = state.getShape(level, pos);
            if (!shape.isEmpty()) {
                AABB bounds = shape.bounds();
                double dx = Math.max(0.05D, bounds.maxX - bounds.minX);
                double dy = Math.max(0.05D, bounds.maxY - bounds.minY);
                double dz = Math.max(0.05D, bounds.maxZ - bounds.minZ);
                cx = pos.getX() + (bounds.minX + bounds.maxX) * 0.5D;
                cy = pos.getY() + (bounds.minY + bounds.maxY) * 0.5D;
                cz = pos.getZ() + (bounds.minZ + bounds.maxZ) * 0.5D;

                // 火把/蜡烛把光源中心微调到火焰顶端
                if (path != null && (path.endsWith("torch") || path.contains("candle"))) {
                    cy = pos.getY() + Math.min(bounds.maxY + 0.04D, 0.92D);
                    worldRadius = 0.18F;
                    surfacePull = 0.08F;
                } else if (path != null && path.equals("end_rod")) {
                    // 末地烛是细长灯管（两维极细 0.25 格），视作小点光源（默认 0.48 阈值下自然出星芒）
                    worldRadius = 0.26F;
                    surfacePull = 0.14F;
                } else {
                    // 与 BlockDisplay 完全同口径：真实模型 AABB 的 3D 包围球半径 0.5*sqrt(dx²+dy²+dz²)
                    // 整块 1×1×1 方块为 0.866 格，灯笼约 0.34 格，海泡菜约 0.24 格
                    worldRadius = (float) (0.5D * Math.sqrt(dx * dx + dy * dy + dz * dz));
                    // 实心方块把光点拉到朝向相机的表面前方，避免方块自身深度自遮挡
                    float minExtent = (float) Math.min(dx, Math.min(dy, dz));
                    surfacePull = Math.min(0.48F, Math.max(0.10F, minExtent * 0.48F));
                }
            }
        } catch (Throwable ignored) {
            // Keep default center/radius.
        }

        float[] rgb = colorForBlock(level, state, pos, path);
        return new BlockLight(cx, cy, cz, worldRadius, surfacePull, emission, rgb[0], rgb[1], rgb[2],pos.immutable(),state);
    }

    private static float[] colorForBlock(ClientLevel level, BlockState state, BlockPos pos, String path) {
        if (path != null) {
            if (path.contains("soul_")) {
                return new float[]{0.34F, 0.92F, 1.00F};
            }
            if (path.contains("redstone_torch")) {
                return new float[]{1.00F, 0.26F, 0.18F};
            }
            if (path.equals("sea_lantern") || path.equals("conduit") || path.equals("beacon")) {
                return new float[]{0.80F, 0.96F, 1.00F};
            }
            if (path.equals("end_rod")) {
                return new float[]{0.98F, 0.96F, 1.00F};
            }
            if (path.equals("ochre_froglight")) {
                return new float[]{1.00F, 0.90F, 0.58F};
            }
            if (path.equals("verdant_froglight")) {
                return new float[]{0.62F, 1.00F, 0.72F};
            }
            if (path.equals("pearlescent_froglight")) {
                return new float[]{0.96F, 0.74F, 1.00F};
            }
            if (path.contains("copper_bulb")) {
                return new float[]{1.00F, 0.74F, 0.40F};
            }
            if (path.contains("amethyst") || path.equals("crying_obsidian") || path.equals("respawn_anchor")) {
                return new float[]{0.80F, 0.46F, 1.00F};
            }
            if (path.contains("torch") || path.contains("lantern") || path.contains("campfire")
                    || path.contains("candle") || path.equals("glowstone") || path.equals("shroomlight")
                    || path.equals("redstone_lamp") || path.equals("jack_o_lantern")) {
                return new float[]{1.00F, 0.82F, 0.48F};
            }
        }
        // 兜底：读方块地图色归一化并微微偏暖
        try {
            int col = state.getMapColor(level, pos).col;
            if (col != 0) {
                float r = ((col >> 16) & 0xFF) / 255.0F;
                float g = ((col >> 8) & 0xFF) / 255.0F;
                float b = (col & 0xFF) / 255.0F;
                float peak = Math.max(r, Math.max(g, b));
                if (peak > 0.05F) {
                    r = (r / peak) * 0.75F + 0.25F;
                    g = (g / peak) * 0.75F + 0.22F;
                    b = (b / peak) * 0.75F + 0.16F;
                    return new float[]{Math.min(1.0F, r), Math.min(1.0F, g), Math.min(1.0F, b)};
                }
            }
        } catch (Throwable ignored) {
            // Fall through to warm white.
        }
        return new float[]{1.00F, 0.88F, 0.66F};
    }

    private static String blockPath(BlockState state) {
        Block block = state.getBlock();
        Identifier id = BuiltInRegistries.BLOCK.getKey(block);
        return id != null ? id.getPath() : null;
    }

    private static long sectionKey(int cx, int cy, int cz) {
        return ((long) (cx & 0x1FFFFF) << 43) | ((long) (cz & 0x1FFFFF) << 22) | (cy & 0x3FFFFF);
    }

    private static int floorToInt(double v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }

    private record BlockLight(double x, double y, double z, float worldRadius, float surfacePull,
                              int emission, float r, float g, float b, BlockPos pos, BlockState state) {
    }

    private static final class Candidate {
        final BlockLight light;
        final double rx, ry, rz, distSq;
        final boolean distant;
        final int tile;

        Candidate(BlockLight light, double rx, double ry, double rz, double distSq, boolean distant, int tile) {
            this.light = light;
            this.rx = rx; this.ry = ry; this.rz = rz; this.distSq = distSq;
            this.distant = distant;
            this.tile = tile;
        }

        double distSq() { return distSq; }
    }

    private static final class SectionCache {
        final int cx;
        final int cy;
        final int cz;
        final List<BlockLight> lights = new ArrayList<>();
        long hash;
        boolean scanned;

        SectionCache(int cx, int cy, int cz) {
            this.cx = cx;
            this.cy = cy;
            this.cz = cz;
        }
    }
}
