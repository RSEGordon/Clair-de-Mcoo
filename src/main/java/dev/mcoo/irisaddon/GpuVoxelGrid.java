package dev.mcoo.irisaddon;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.mojang.blaze3d.opengl.GlStateManager;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * GPU 3D 环绕体素纹理（Ring 2A）：纯 OpenGL 3.3 Core 的 {@code GL_TEXTURE_3D} 环形滑窗。
 *
 * <h2>纹理规格</h2>
 * <p>{@value #SIZE_X} × {@value #SIZE_Y} × {@value #SIZE_Z}、内部格式 {@code GL_R8}
 * （8 MB 显存）。刻意不用 {@code R8UI}：整型采样器在部分驱动 / Iris shaderpack 组合下
 * 兼容性差。GLSL 用
 * {@code int(floor(texelFetch(uVoxelTex, coord, 0).r * 255.0 + 0.5))} 精确取回 0..255。</p>
 *
 * <h2>每体素 1 字节编码</h2>
 * <ul>
 *   <li>{@code 0}：空气 / 无碰撞非实心块（草、花、液体、空气）；</li>
 *   <li>{@code 1}：不透明实心方块（碰撞箱非空且非透光玻璃）或 {@code tinted_glass}；</li>
 *   <li>{@code 2}：透明无色玻璃 / 玻璃板（非水液体也沿用此透光码）；</li>
 *   <li>{@code 3..18}：16 种染色玻璃 / 玻璃板（{@code 3 + DyeColor.getId()}）；</li>
 *   <li>{@code 19}：水体（{@code FluidTags.WATER}，供体积散射增强、动态焦散与折射探测）。</li>
 * </ul>
 *
 * <h2>环形滑窗（Toroidal Clipmap）</h2>
 * <p>以玩家所在区块段为中心：X/Z 覆盖 {@value #CHUNK_RADIUS}×2 = 16 个区块（256 格
 * {@code [centerChunkX - 8, centerChunkX + 7]}），Y 覆盖 8 个区块段（128 格
 * {@code [centerSecY - 4, centerSecY + 3]}）。世界坐标 → 纹素坐标
 * {@code (bx & 255, by & 127, bz & 255)}；因为 {@code 16 | 256}、{@code 16 | 128}，
 * 每个 {@code 16×16×16} {@link LevelChunkSection} 恰好落在一段连续纹素里，可以用
 * {@code glTexSubImage3D} 只上传 4 KB。</p>
 *
 * <h2>增量上传</h2>
 * <p>每帧最多上传 {@value #MAX_UPLOADS_PER_FRAME} 个段、整帧软时间预算
 * {@value #BUDGET_MILLIS} ms。队列按“离玩家近的段优先”排序并持续轮转：一轮扫完
 * （约 512 段）后重新排队，因此玩家放墙 / 拆墙 / 放染色玻璃后 1 秒内就会被重新编码上传，
 * 首次进入世界时视野周边的段在最初几帧内就填满。</p>
 *
 * <p><b>绝不环绕读到对面区块的假方块</b>：{@link #minBlockX()}..{@link #maxBlockX()}
 * 等组成当前有效世界包围盒，DDA 步出该包围盒立即停止。</p>
 */
public final class GpuVoxelGrid {
    private static final Logger LOGGER = LoggerFactory.getLogger(McooLightIrisAddon.MOD_ID);

    public static final int SIZE_X = 256;
    public static final int SIZE_Y = 256;
    public static final int SIZE_Z = 256;

    /** 一个 {@link LevelChunkSection} 的边长。 */
    public static final int SECTION = 16;
    /** X/Z 半径（区块数）：16 个区块 = 256 格（±128 格）。 */
    private static final int CHUNK_RADIUS = 8;
    /** Y 半径（区块段数）：16 个段 = 256 格（±128 格，覆盖绝大多数主世界高度差）。 */
    private static final int SECTION_Y_RADIUS = 8;
    private static final int SECTIONS_X = CHUNK_RADIUS * 2;
    private static final int SECTIONS_Y = SECTION_Y_RADIUS * 2;
    private static final int SECTIONS_Z = SECTIONS_X;

    /** 供 GPU 烘焙判定的内边距（格）：确保灯口前方的染色玻璃与近处墙壁一定在体素滑窗内。 */
    public static final double BAKE_MARGIN = 8.0;

    private static volatile GpuVoxelGrid activeInstance;

    /** 供收集阶段 O(1) 判断一盏探照灯是否已完全就绪于 GPU 3D 体素滑窗内（否则交由 CPU 2D 无缝兜底）。 */
    public static boolean activeCoversForBake(double worldX, double worldY, double worldZ) {
        GpuVoxelGrid grid = activeInstance;
        return grid != null && grid.coversForBake(worldX, worldY, worldZ);
    }

    /** 每帧最多上传多少个 {@code 16×16×16} 段（纯空气段极快，含时间预算封顶不卡帧）。 */
    private static final int MAX_UPLOADS_PER_FRAME = 16;
    /** 每帧上传/编码的软时间预算（纳秒）：0.8 ms。 */
    private static final long BUDGET_NANOS = 800_000L;
    /** 每帧最多处理多少个段（含纯空气快检与哈希复查）。 */
    private static final int MAX_VISITS_PER_FRAME = 64;

    private static final int TEXTURE_UNIT = 5;
    /** 水体体素编码（与玻璃 2..18、实心 1、空气 0、子方块 20..255 互不冲突）。 */
    public static final byte CODE_WATER = 19;
    /** 子方块精确 VoxelShape 调色板：code 20..255（236 个独立非满格形状槽，每槽最多 4 个精确子 AABB）。 */
    public static final int FIRST_SHAPE_CODE = 20;
    public static final int MAX_SHAPE_CODE = 255;
    public static final int MAX_BOXES_PER_SHAPE = 4;
    public static final int SHAPE_PALETTE_WIDTH = 256;
    public static final int SHAPE_PALETTE_HEIGHT = MAX_BOXES_PER_SHAPE * 2;
    public static final int SHAPE_PALETTE_UNIT = 7;

    private int texture = -1;
    private int shapePaletteTexture = -1;
    private boolean failed;

    private final ByteBuffer uploadBuffer = BufferUtils.createByteBuffer(SECTION * SECTION * SECTION);
    private final byte[] staging = new byte[SECTION * SECTION * SECTION];
    private final FloatBuffer shapePaletteUpload =
            BufferUtils.createFloatBuffer(SHAPE_PALETTE_WIDTH * SHAPE_PALETTE_HEIGHT * 4);
    private final float[] shapePaletteData =
            new float[SHAPE_PALETTE_WIDTH * SHAPE_PALETTE_HEIGHT * 4];
    private final Map<String, Integer> shapeKeyToCode = new HashMap<>();
    private int nextShapeCode = FIRST_SHAPE_CODE;
    private boolean shapePaletteDirty;
    private final Map<Block, Byte> glassCache = new HashMap<>();

    private final Map<Long, Section> sections = new ConcurrentHashMap<>();
    private final ArrayDeque<Section> queue = new ArrayDeque<>();
    private final List<Section> sortScratch = new ArrayList<>(SECTIONS_X * SECTIONS_Y * SECTIONS_Z);

    private ClientLevel level;
    private boolean windowValid;
    private int centerChunkX;
    private int centerChunkZ;
    private int centerSectionY;
    private int minChunkX;
    private int minChunkZ;
    private int minSectionY;
    private int windowSectionCount = SECTIONS_Y;
    private int minBlockX;
    private int minBlockY;
    private int minBlockZ;
    private int maxBlockX;
    private int maxBlockY;
    private int maxBlockZ;
    private int texelBaseX;
    private int texelBaseY;
    private int texelBaseZ;

    private int uploadedSections;
    private long uploadedBytes;
    private long lastSweepNanos;
    private boolean announcedWindow;
    private boolean announcedFailure;

    private final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();

    /**
     * 建立 / 复用 3D 纹理。必须在渲染线程、GL 上下文可用时调用。
     *
     * @return 纹理可用返回 true
     */
    public boolean ensureInitialized() {
        if (texture > 0) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            int created = GlStateManager._genTexture();
            if (created <= 0) {
                throw new IllegalStateException("glGenTextures 返回 0");
            }
            GlStateManager._activeTexture(GL13.GL_TEXTURE0 + TEXTURE_UNIT);
            GlStateManager._bindTexture(0);
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, created);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_WRAP_R, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
            IrisPipelineAccess.drainGlErrors();
            // Start fully zeroed (air): an uninitialised 3D texture would read garbage
            // and fake early occlusion before the first sections are uploaded.
            // Allocate with a null pointer and zero it in 32 KB Z slices: some NVIDIA
            // drivers fault in glTexImage3D when handed one 8 MB direct ByteBuffer.
            GL12.glTexImage3D(GL12.GL_TEXTURE_3D, 0, GL30.GL_R8,
                    SIZE_X, SIZE_Y, SIZE_Z, 0, GL11.GL_RED, GL11.GL_UNSIGNED_BYTE,
                    (ByteBuffer) null);
            int error = GL11.glGetError();
            if (error == 0) {
                ByteBuffer zeroSlice = BufferUtils.createByteBuffer(SIZE_X * SIZE_Y);
                for (int z = 0; z < SIZE_Z; z++) {
                    GL12.glTexSubImage3D(GL12.GL_TEXTURE_3D, 0, 0, 0, z,
                            SIZE_X, SIZE_Y, 1, GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, zeroSlice);
                }
                error = GL11.glGetError();
            }
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            if (error != 0) {
                throw new IllegalStateException("glTexImage3D GL_R8 失败，glError=0x" + Integer.toHexString(error));
            }
            texture = created;
            int paletteTex = GlStateManager._genTexture();
            if (paletteTex <= 0) {
                throw new IllegalStateException("shapePalette glGenTextures 返回 0");
            }
            GlStateManager._activeTexture(GL13.GL_TEXTURE0 + SHAPE_PALETTE_UNIT);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(paletteTex);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            Arrays.fill(shapePaletteData, 0.0F);
            shapePaletteUpload.clear();
            shapePaletteUpload.put(shapePaletteData);
            shapePaletteUpload.flip();
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA32F,
                    SHAPE_PALETTE_WIDTH, SHAPE_PALETTE_HEIGHT, 0,
                    GL11.GL_RGBA, GL11.GL_FLOAT, shapePaletteUpload);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            shapePaletteTexture = paletteTex;
            LOGGER.info("GPU 3D 体素纹理已分配：{}×{}×{} GL_R8（{} MB，环形滑窗 {}×{}×{} 区块段）+ {}×{} VoxelShape 调色板",
                    SIZE_X, SIZE_Y, SIZE_Z,
                    (SIZE_X * SIZE_Y * SIZE_Z) / (1024 * 1024),
                    SECTIONS_X, SECTIONS_Y, SECTIONS_Z,
                    SHAPE_PALETTE_WIDTH, SHAPE_PALETTE_HEIGHT);
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("GPU 3D 体素纹理创建失败，遮挡退回 CPU 路径", throwable);
            destroy();
            failed = true;
            return false;
        }
    }

    /**
     * 每帧调用（渲染线程）：更新滑窗中心、按预算增量上传 / 复查区块段。
     *
     * @param level   客户端世界，可为 {@code null}
     * @param playerX 玩家 X（用 {@code double} 避免大坐标抖动）
     * @param playerY 玩家 Y
     * @param playerZ 玩家 Z
     */
    public void update(ClientLevel level, double playerX, double playerY, double playerZ) {
        if (texture <= 0 || level == null) {
            return;
        }
        if (level != this.level) {
            resetWindow();
            this.level = level;
            glassCache.clear();
            shapeKeyToCode.clear();
            nextShapeCode = FIRST_SHAPE_CODE;
            Arrays.fill(shapePaletteData, 0.0F);
            shapePaletteDirty = true;
            sections.clear();
            queue.clear();
            windowValid = false;
        }
        try {
            int chunkX = floorToInt(playerX) >> 4;
            int chunkZ = floorToInt(playerZ) >> 4;
            int sectionY = clamp(floorToInt(playerY) >> 4, level.getMinSectionY(), level.getMaxSectionY());
            if (!windowValid || chunkX != centerChunkX || chunkZ != centerChunkZ
                    || sectionY != centerSectionY) {
                rebuildWindow(level, chunkX, chunkZ, sectionY);
            }
            processQueue(level);
            if (shapePaletteDirty && shapePaletteTexture > 0) {
                uploadShapePalette();
            }
        } catch (Throwable throwable) {
            if (!announcedFailure) {
                announcedFailure = true;
                LOGGER.warn("GPU 3D 体素网格更新失败（本帧跳过，后续相同错误不再记录）", throwable);
            }
        }
    }

    private void rebuildWindow(ClientLevel level, int chunkX, int chunkZ, int sectionY) {
        int maxSectionY = level.getMaxSectionY();
        int minAllowedSection = level.getMinSectionY();
        int windowSections = Math.min(SECTIONS_Y, maxSectionY - minAllowedSection + 1);
        int newMinSectionY = clamp(sectionY - SECTION_Y_RADIUS,
                minAllowedSection, maxSectionY - windowSections + 1);

        centerChunkX = chunkX;
        centerChunkZ = chunkZ;
        centerSectionY = clamp(sectionY, minAllowedSection, maxSectionY);
        minChunkX = chunkX - CHUNK_RADIUS;
        minChunkZ = chunkZ - CHUNK_RADIUS;
        minSectionY = newMinSectionY;
        windowSectionCount = windowSections;

        minBlockX = minChunkX * SECTION;
        minBlockY = minSectionY * SECTION;
        minBlockZ = minChunkZ * SECTION;
        maxBlockX = minBlockX + SECTIONS_X * SECTION - 1;
        maxBlockY = minBlockY + windowSections * SECTION - 1;
        maxBlockZ = minBlockZ + SECTIONS_Z * SECTION - 1;
        activeInstance = this;
        texelBaseX = minBlockX & (SIZE_X - 1);
        texelBaseY = minBlockY & (SIZE_Y - 1);
        texelBaseZ = minBlockZ & (SIZE_Z - 1);

        // Sections that left the window may have had their texels overwritten by
        // newer uploads: forget them so a re-entry always re-uploads.
        sections.entrySet().removeIf(entry -> !entry.getValue().inWindow(this));
        queue.clear();

        sortScratch.clear();
        int centerSectionForDistance = centerSectionY;
        for (int cx = minChunkX; cx < minChunkX + SECTIONS_X; cx++) {
            for (int cz = minChunkZ; cz < minChunkZ + SECTIONS_Z; cz++) {
                for (int cy = minSectionY; cy < minSectionY + windowSections; cy++) {
                    long key = sectionKey(cx, cy, cz);
                    Section section = sections.get(key);
                    if (section == null) {
                        section = new Section(cx, cy, cz, key);
                        sections.put(key, section);
                    }
                    section.distanceSq = (long) (cx - chunkX) * (cx - chunkX)
                            + (long) (cz - chunkZ) * (cz - chunkZ)
                            + (long) (cy - centerSectionForDistance) * (cy - centerSectionForDistance);
                    sortScratch.add(section);
                }
            }
        }
        sortScratch.sort(Comparator.comparingLong(section -> section.distanceSq));
        queue.addAll(sortScratch);
        sortScratch.clear();
        windowValid = true;

        if (!announcedWindow) {
            announcedWindow = true;
            LOGGER.info("GPU 3D 体素滑窗已就位：chunks [{}, {}] × [{}, {}]，sections Y [{}, {}]，"
                            + "世界包围盒 [{}, {}]×[{}, {}]×[{}, {}]，纹素基 ({}, {}, {})",
                    minChunkX, minChunkX + SECTIONS_X - 1, minChunkZ, minChunkZ + SECTIONS_Z - 1,
                    minSectionY, minSectionY + windowSections - 1,
                    minBlockX, maxBlockX, minBlockY, maxBlockY, minBlockZ, maxBlockZ,
                    texelBaseX, texelBaseY, texelBaseZ);
        }
    }

    private void processQueue(ClientLevel level) {
        long started = System.nanoTime();
        int visits = 0;
        int uploads = 0;
        boolean rehashedAny = false;
        while (visits < MAX_VISITS_PER_FRAME && uploads < MAX_UPLOADS_PER_FRAME) {
            if (visits > 0 && System.nanoTime() - started > BUDGET_NANOS) {
                break;
            }
            Section section = queue.poll();
            if (section == null) {
                break;
            }
            if (!section.inWindow(this)) {
                continue;
            }
            visits++;
            rehashedAny = true;
            long hash = hashSection(level, section);
            if (!section.uploaded || hash != section.hash) {
                if (uploadSection(level, section)) {
                    section.hash = hash;
                    section.uploaded = true;
                    uploads++;
                } else {
                    queue.addLast(section);
                }
            }
        }
        if (queue.isEmpty() && rehashedAny) {
            // One full sweep done: re-arm the round-robin, nearest sections first.
            rebuildQueueForSweep();
            lastSweepNanos = System.nanoTime() - started;
        }
    }

    private void rebuildQueueForSweep() {
        sortScratch.clear();
        sortScratch.addAll(sections.values());
        sortScratch.sort(Comparator.comparingLong(section -> section.distanceSq));
        queue.addAll(sortScratch);
        sortScratch.clear();
    }

    /** 内容指纹：只用于“这一段的方块变了吗”，不要求密码学意义。 */
    private long hashSection(ClientLevel level, Section section) {
        LevelChunkSection chunkSection = sectionOf(level, section);
        if (chunkSection == null) {
            return AIR_HASH;
        }
        if (chunkSection.hasOnlyAir()) {
            return AIR_HASH;
        }
        PalettedContainer<BlockState> states = chunkSection.getStates();
        long hash = 0xCBF29CE484222325L;
        for (int y = 0; y < SECTION; y++) {
            for (int z = 0; z < SECTION; z++) {
                for (int x = 0; x < SECTION; x++) {
                    int identity = System.identityHashCode(states.get(x, y, z));
                    hash = (hash ^ identity) * 0x100000001B3L;
                }
            }
        }
        return hash == AIR_HASH ? AIR_HASH - 1 : hash;
    }

    private static final long AIR_HASH = 0x5DEECE66DL;

    /**
     * 重新编码并上传一个 {@code 16×16×16} 段（4 KB）。区块未加载时写零，清掉旧窗口残留。
     */
    private boolean uploadSection(ClientLevel level, Section section) {
        if (texture <= 0) {
            return false;
        }
        LevelChunkSection chunkSection = sectionOf(level, section);
        if (chunkSection == null || chunkSection.hasOnlyAir()) {
            Arrays.fill(staging, (byte) 0);
        } else {
            PalettedContainer<BlockState> states = chunkSection.getStates();
            int baseX = section.chunkX * SECTION;
            int baseY = section.sectionY * SECTION;
            int baseZ = section.chunkZ * SECTION;
            for (int y = 0; y < SECTION; y++) {
                for (int z = 0; z < SECTION; z++) {
                    int row = SECTION * (y + SECTION * z);
                    for (int x = 0; x < SECTION; x++) {
                        BlockState state = states.get(x, y, z);
                        staging[row + x] = encode(level, state, baseX + x, baseY + y, baseZ + z);
                    }
                }
            }
        }
        uploadBuffer.clear();
        uploadBuffer.put(staging);
        uploadBuffer.flip();
        GlStateManager._activeTexture(GL13.GL_TEXTURE0 + TEXTURE_UNIT);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, texture);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
        GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
        GL11.glPixelStorei(GL12.GL_UNPACK_IMAGE_HEIGHT, 0);
        GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_IMAGES, 0);
        IrisPipelineAccess.drainGlErrors();
        GL12.glTexSubImage3D(GL12.GL_TEXTURE_3D, 0,
                section.texelX(this), section.texelY(this), section.texelZ(this),
                SECTION, SECTION, SECTION, GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, uploadBuffer);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
        int error = GL11.glGetError();
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        if (error != 0) {
            if (!announcedFailure) {
                announcedFailure = true;
                LOGGER.warn("GPU 3D 体素段上传失败 glError=0x{}，关闭 GPU 体素网格", Integer.toHexString(error));
            }
            return false;
        }
        uploadedSections++;
        uploadedBytes += SECTION * SECTION * SECTION;
        return true;
    }

    private LevelChunkSection sectionOf(ClientLevel level, Section section) {
        LevelChunk chunk = level.getChunk(section.chunkX, section.chunkZ);
        if (chunk == null) {
            return null;
        }
        int index = level.getSectionIndexFromSectionY(section.sectionY);
        if (index < 0 || index >= chunk.getSections().length) {
            return null;
        }
        return chunk.getSection(index);
    }

    /** 单方块编码（1 字节）。 */
    private byte encode(ClientLevel level, BlockState state, int blockX, int blockY, int blockZ) {
        if (state.isAir()) {
            return 0;
        }
        byte glass = glassCode(state.getBlock());
        if (glass != 0) {
            return glass;
        }
        // Liquids are transmissive to beams & bloom, distinguishing them from translucent
        // player entities (which stand in air = code 0). Water gets its own code (19) so
        // volumetric scattering and caustics can tell it apart from clear/stained glass.
        mutablePos.set(blockX, blockY, blockZ);
        if (!state.getFluidState().isEmpty() && state.getCollisionShape(level, mutablePos).isEmpty()) {
            return state.getFluidState().is(FluidTags.WATER) ? CODE_WATER : 2;
        }
        VoxelShape shape = state.getCollisionShape(level, mutablePos);
        if (shape.isEmpty()) {
            return 0;
        }
        if (Block.isShapeFullBlock(shape)) {
            return 1;
        }
        return (byte) internSubShape(shape);
    }

    /** 把非满格 VoxelShape（半砖、楼梯、铁栏杆、栅栏、石墙、活板门等）去重编进 20..255 调色板槽。 */
    private int internSubShape(VoxelShape shape) {
        List<AABB> boxes = shape.toAabbs();
        if (boxes.isEmpty()) {
            return 0;
        }
        // 超过 4 个子盒（极少数 5 向连结块）时保留体积最大的 4 个子盒（或退回总包围盒）。
        List<AABB> selected = boxes;
        if (boxes.size() > MAX_BOXES_PER_SHAPE) {
            selected = new ArrayList<>(boxes);
            selected.sort((a, b) -> Double.compare(boxVolume(b), boxVolume(a)));
            selected = selected.subList(0, MAX_BOXES_PER_SHAPE);
        }
        StringBuilder key = new StringBuilder(selected.size() * 24);
        for (AABB box : selected) {
            key.append(Math.round(box.minX * 64.0)).append(',')
                    .append(Math.round(box.minY * 64.0)).append(',')
                    .append(Math.round(box.minZ * 64.0)).append(',')
                    .append(Math.round(box.maxX * 64.0)).append(',')
                    .append(Math.round(box.maxY * 64.0)).append(',')
                    .append(Math.round(box.maxZ * 64.0)).append(';');
        }
        String keyStr = key.toString();
        Integer existing = shapeKeyToCode.get(keyStr);
        if (existing != null) {
            return existing;
        }
        if (nextShapeCode > MAX_SHAPE_CODE) {
            // 极罕见：超过 236 种不同非满格形状时退回整格实心，不崩溃。
            return 1;
        }
        int code = nextShapeCode++;
        shapeKeyToCode.put(keyStr, code);
        int count = selected.size();
        for (int b = 0; b < count; b++) {
            AABB box = selected.get(b);
            int rowMin = (b * 2) * SHAPE_PALETTE_WIDTH + code;
            int rowMax = (b * 2 + 1) * SHAPE_PALETTE_WIDTH + code;
            shapePaletteData[rowMin * 4] = (float) box.minX;
            shapePaletteData[rowMin * 4 + 1] = (float) box.minY;
            shapePaletteData[rowMin * 4 + 2] = (float) box.minZ;
            shapePaletteData[rowMin * 4 + 3] = (float) count;
            shapePaletteData[rowMax * 4] = (float) box.maxX;
            shapePaletteData[rowMax * 4 + 1] = (float) box.maxY;
            shapePaletteData[rowMax * 4 + 2] = (float) box.maxZ;
            shapePaletteData[rowMax * 4 + 3] = 0.0F;
        }
        shapePaletteDirty = true;
        return code;
    }

    private static double boxVolume(AABB box) {
        return Math.max(0.0, box.maxX - box.minX)
                * Math.max(0.0, box.maxY - box.minY)
                * Math.max(0.0, box.maxZ - box.minZ);
    }

    private void uploadShapePalette() {
        shapePaletteDirty = false;
        shapePaletteUpload.clear();
        shapePaletteUpload.put(shapePaletteData);
        shapePaletteUpload.flip();
        GlStateManager._activeTexture(GL13.GL_TEXTURE0 + SHAPE_PALETTE_UNIT);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(shapePaletteTexture);
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0,
                SHAPE_PALETTE_WIDTH, SHAPE_PALETTE_HEIGHT,
                GL11.GL_RGBA, GL11.GL_FLOAT, shapePaletteUpload);
        GlStateManager._bindTexture(0);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
    }

    /** 0 = 非玻璃；2 = 无色玻璃 / 玻璃板；3..18 = 染色玻璃 / 玻璃板。 */
    private byte glassCode(Block block) {
        Byte cached = glassCache.get(block);
        if (cached != null) {
            return cached;
        }
        byte code = classifyGlass(block);
        glassCache.put(block, code);
        return code;
    }

    private static byte classifyGlass(Block block) {
        Identifier id = BuiltInRegistries.BLOCK.getKey(block);
        if (id == null || !Identifier.DEFAULT_NAMESPACE.equals(id.getNamespace())) {
            return 0;
        }
        String path = id.getPath();
        if (path.equals("tinted_glass")) {
            // Shading glass: fully opaque to the beam, must stay code 1 (collision test).
            return 0;
        }
        if (path.equals("glass") || path.equals("glass_pane")) {
            return 2;
        }
        if (path.endsWith("_stained_glass") || path.endsWith("_stained_glass_pane")) {
            int split = path.indexOf("_stained_");
            DyeColor dye = DyeColor.byName(path.substring(0, split), DyeColor.WHITE);
            return (byte) (3 + (dye.getId() & 0x0F));
        }
        return 0;
    }

    // ------------------------------------------------------------------
    // Accessors used by GpuBeamOcclusionPass
    // ------------------------------------------------------------------

    public boolean isReady() {
        return texture > 0 && windowValid;
    }

    /** 检查给定世界坐标是否落在当前有效 GPU 3D 体素滑窗内。 */
    public boolean contains(double worldX, double worldY, double worldZ) {
        return windowValid
                && worldX >= minBlockX && worldX <= maxBlockX + 1.0
                && worldY >= minBlockY && worldY <= maxBlockY + 1.0
                && worldZ >= minBlockZ && worldZ <= maxBlockZ + 1.0;
    }

    /**
     * 判断给定灯口是否适合走 GPU 3D 体素 DDA 烘焙：
     * <ul>
     *   <li>水平方向留出 {@value #BAKE_MARGIN} 格内边距，确保灯口前方的染色玻璃与近墙完整落在体素窗内；</li>
     *   <li>垂直方向落在 256 格高度窗口内；</li>
     *   <li>灯口所在的 16×16×16 区块段已经上传到 GPU 3D 纹理（防止刚切区块/刚进世界瞬间发白漏遮挡）。</li>
     * </ul>
     */
    public boolean coversForBake(double worldX, double worldY, double worldZ) {
        if (!isReady()) {
            return false;
        }
        if (worldX < minBlockX + BAKE_MARGIN || worldX > maxBlockX + 1.0 - BAKE_MARGIN
                || worldZ < minBlockZ + BAKE_MARGIN || worldZ > maxBlockZ + 1.0 - BAKE_MARGIN
                || worldY < minBlockY || worldY > maxBlockY + 1.0) {
            return false;
        }
        int cx = floorToInt(worldX) >> 4;
        int cy = floorToInt(worldY) >> 4;
        int cz = floorToInt(worldZ) >> 4;
        Section section = sections.get(sectionKey(cx, cy, cz));
        return section != null && section.uploaded;
    }

    public int textureId() {
        return texture;
    }

    public int textureUnit() {
        return TEXTURE_UNIT;
    }

    public int shapePaletteTextureId() {
        return shapePaletteTexture;
    }

    public int shapePaletteUnit() {
        return SHAPE_PALETTE_UNIT;
    }

    public int shapeCount() {
        return nextShapeCode - FIRST_SHAPE_CODE;
    }

    public int minBlockX() {
        return minBlockX;
    }

    public int minBlockY() {
        return minBlockY;
    }

    public int minBlockZ() {
        return minBlockZ;
    }

    /** 有效世界包围盒最大 X（含）。 */
    public int maxBlockX() {
        return maxBlockX;
    }

    /** 有效世界包围盒最大 Y（含）。 */
    public int maxBlockY() {
        return maxBlockY;
    }

    /** 有效世界包围盒最大 Z（含）。 */
    public int maxBlockZ() {
        return maxBlockZ;
    }

    public int texelBaseX() {
        return texelBaseX;
    }

    public int texelBaseY() {
        return texelBaseY;
    }

    public int texelBaseZ() {
        return texelBaseZ;
    }

    public int uploadedSections() {
        return uploadedSections;
    }

    public long uploadedBytes() {
        return uploadedBytes;
    }

    public long lastSweepNanos() {
        return lastSweepNanos;
    }

    public int windowSections() {
        return sections.size();
    }

    private void resetWindow() {
        windowValid = false;
        if (activeInstance == this) {
            activeInstance = null;
        }
        centerChunkX = 0;
        centerChunkZ = 0;
        centerSectionY = 0;
        minChunkX = 0;
        minChunkZ = 0;
        minSectionY = 0;
        minBlockX = 0;
        minBlockY = 0;
        minBlockZ = 0;
        maxBlockX = 0;
        maxBlockY = 0;
        maxBlockZ = 0;
        texelBaseX = 0;
        texelBaseY = 0;
        texelBaseZ = 0;
    }

    /** 删除 3D 纹理（世界卸载 / 管线销毁 / 客户端退出）。 */
    public void destroy() {
        if (texture > 0) {
            try {
                GlStateManager._deleteTexture(texture);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            texture = -1;
        }
        if (shapePaletteTexture > 0) {
            try {
                GlStateManager._deleteTexture(shapePaletteTexture);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            shapePaletteTexture = -1;
        }
        sections.clear();
        queue.clear();
        sortScratch.clear();
        glassCache.clear();
        shapeKeyToCode.clear();
        nextShapeCode = FIRST_SHAPE_CODE;
        shapePaletteDirty = false;
        level = null;
        windowValid = false;
        if (activeInstance == this) {
            activeInstance = null;
        }
        failed = false;
        announcedWindow = false;
        announcedFailure = false;
        uploadedSections = 0;
        uploadedBytes = 0;
        lastSweepNanos = 0L;
    }

    private static long sectionKey(int chunkX, int sectionY, int chunkZ) {
        return ((long) (chunkX & 0x1FFFFF) << 43)
                | ((long) (chunkZ & 0x1FFFFF) << 22)
                | (sectionY & 0x3FFFFF);
    }

    private static int floorToInt(double value) {
        int truncated = (int) value;
        return value < truncated ? truncated - 1 : truncated;
    }

    private static int clamp(int value, int min, int max) {
        if (max < min) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }

    /** 一个已登记 / 待上传的区块段切片。 */
    private static final class Section {
        private final int chunkX;
        private final int sectionY;
        private final int chunkZ;
        private final long key;
        private long hash;
        private long distanceSq;
        private volatile boolean uploaded;

        private Section(int chunkX, int sectionY, int chunkZ, long key) {
            this.chunkX = chunkX;
            this.sectionY = sectionY;
            this.chunkZ = chunkZ;
            this.key = key;
            this.hash = Long.MIN_VALUE;
        }

        private boolean inWindow(GpuVoxelGrid grid) {
            return chunkX >= grid.minChunkX && chunkX < grid.minChunkX + SECTIONS_X
                    && chunkZ >= grid.minChunkZ && chunkZ < grid.minChunkZ + SECTIONS_Z
                    && sectionY >= grid.minSectionY
                    && sectionY < grid.minSectionY + grid.windowSectionCount;
        }

        private int texelX(GpuVoxelGrid grid) {
            return (chunkX * SECTION) & (SIZE_X - 1);
        }

        private int texelY(GpuVoxelGrid grid) {
            return (sectionY * SECTION) & (SIZE_Y - 1);
        }

        private int texelZ(GpuVoxelGrid grid) {
            return (chunkZ * SECTION) & (SIZE_Z - 1);
        }
    }
}
