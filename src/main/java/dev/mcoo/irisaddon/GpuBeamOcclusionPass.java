package dev.mcoo.irisaddon;

import dev.mcoo.irisaddon.graphics.ShaderSource;

import java.nio.ByteBuffer;
import java.util.List;

import com.mojang.blaze3d.opengl.GlStateManager;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.AABB;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 纯 OpenGL 3.3 GPU DDA 遮挡 / 染色图烘焙 Pass（Round 2A）。
 *
 * <p>维护一个可复用的 {@code G×G} MRT FBO（{@code G = beam.gridSize}，默认 64，可选
 * 32 / 64 / 128；尺寸变化自动重建），3 个 {@code RGBA32F} 颜色附件：</p>
 * <ul>
 *   <li>{@code color0} ({@code uOccCutTex})：{@code (cut, cross0, cross1, primaryShare)}；</li>
 *   <li>{@code color1} ({@code uOccCol1Tex})：{@code (col1.rgb, splitDepth)}，主光束在此深度后与折射光路分摊能量；</li>
 *   <li>{@code color2} ({@code uOccCol2Tex})：{@code (col2.rgb, 1.0)}。</li>
 * </ul>
 *
 * <p>全屏三角形片元着色器对每一条射线执行 <b>Amanatides &amp; Woo 3D 网格 DDA</b>：
 * 从灯口沿 {@code normalize(axis + tanHalf*(ux*side + uy*side2))} 步进
 * {@link GpuVoxelGrid} 的 3D 体素纹理，命中实心块（code 1）即为 {@code cut}；
 * 穿过染色玻璃（code 3..18）记录最多两层交点与颜色（第二层与第一层相乘并重新拉满亮度，
 * 与原 {@code BeamOcclusion.multiplyTint} 一致）。</p>
 *
 * <h2>为什么不会漂移</h2>
 * <p>灯口世界坐标在 CPU 侧先用 {@code double} 减去滑窗整数原点，只把“相对滑窗”的小数值
 * 传给着色器；纹素坐标再用 {@code (localCell + texelBase) & (255/127/255)} 还原，
 * 单精度浮点在 20 万格外依然精确。</p>
 *
 * <h2>为什么没有边界黑边</h2>
 * <p>片元把 {@code vUV} 转成圆盘坐标后，超出半径 1.04 的分量沿径向夹紧到 1.04，
 * 相当于天然 radial clamp：{@code GL_LINEAR} 永远不会采到“圆外未发射射线”的零值。</p>
 */
public final class GpuBeamOcclusionPass {
    private static final Logger LOGGER = LoggerFactory.getLogger(McooLightIrisAddon.MOD_ID);

    /** 射线步数硬上限（与着色器一致）。 */
    private static final int MAX_DDA_STEPS = 260;
    private static final int[] DRAW_BUFFERS = {
            GL30.GL_COLOR_ATTACHMENT0, GL30.GL_COLOR_ATTACHMENT1, GL30.GL_COLOR_ATTACHMENT2
    };

    private static final String VERTEX_SHADER = ShaderSource.load("beam/occlusion.vsh");

    private static final String FRAGMENT_SHADER = ShaderSource.load("beam/occlusion.fsh");
    private int program = -1;
    private int vao = -1;
    private int framebuffer = -1;
    // Store world-space maps only. Never use camera direction or lamp visibility for admission.
    private record Key(double x, double y, double z, Vector3f axis, float range, float angle,
                       float offset, float parallelRadius, float aspect, Vector3f side, Vector4f clip, boolean refraction) {
        Key(VolumetricBeam b) {
            this(b.originX(), b.originY(), b.originZ(), new Vector3f(b.axis()), b.range(),
                    b.angleDeg(), b.startOffset(), b.isLaser() ? b.apertureRadius() : 0f, b.aspectY(),
                    b.sideHint() == null ? null : new Vector3f(b.sideHint()),
                    b.clipPlane() == null ? null : new Vector4f(b.clipPlane()),
                    IrisAddonConfig.beamRefractionEnabled());
        }
    }
    private record Target(int fbo, int[] ids) {}
    private static final class Entry {
        final Target target;
        final AABB bounds;
        long generation;
        long volumeVersion;
        int frame;
        Entry(Target target, long generation, AABB bounds, int frame) {
            this.target = target;
            this.generation = generation;
            this.bounds = bounds;
            this.frame = frame;
        }
    }
    private final java.util.LinkedHashMap<Key, Entry> maps = new java.util.LinkedHashMap<>(16, .75f, true);
    private final java.util.LinkedHashSet<Key> recent = new java.util.LinkedHashSet<>();
    private Target scratch;
    private long hits, draws;
    private static final boolean BENCH_LOG = Boolean.getBoolean("mcoo.irisaddon.benchLog");
    private long statsStart;
    private long nearGpu, farGpu, cpuForced, gpuUnavailable, waitingSection, waitingPages, bakeFailure, offscreen;
    private boolean reusedMap;

    void recordOffscreen() {
        if (BENCH_LOG) offscreen++;
    }

    boolean reusedMap() { return reusedMap; }

    void recordLamp(boolean bound, boolean paged, boolean eligible, boolean inWindow, boolean covered) {
        if (!BENCH_LOG) return;
        if (bound) {
            if (paged) farGpu++;
            else nearGpu++;
        } else if (!IrisAddonConfig.beamOcclusionGpu()) cpuForced++;
        else if (!eligible) gpuUnavailable++;
        else if (covered || paged) bakeFailure++;
        else if (inWindow) waitingSection++;
        else waitingPages++;
    }

    // A light with no secondary rays never reaches the dynamic optics logger.
    void reportRoutes() {
        if (!BENCH_LOG) return;
        long now = System.nanoTime();
        if (statsStart == 0) statsStart = now;
        if (now - statsStart < 2_000_000_000L) return;
        LOGGER.info("[OCCLUSION] gpuNear={} gpuFar={} cpuForced={} gpuUnavailable={} cpuPendingSection={} cpuPendingPages={} cpuBakeFailure={} offscreen={}",
                nearGpu, farGpu, cpuForced, gpuUnavailable, waitingSection, waitingPages, bakeFailure, offscreen);
        nearGpu = farGpu = cpuForced = gpuUnavailable = waitingSection = waitingPages = bakeFailure = 0;
        offscreen = 0;
        statsStart = now;
    }

    private static final boolean FULL_COLOR = Boolean.getBoolean("mcoo.irisaddon.fullColor32");
    private static final boolean NO_CACHE = Boolean.getBoolean("mcoo.irisaddon.noMapCache");
    private final boolean skipEmptySections;

    public GpuBeamOcclusionPass() {
        this(!Boolean.getBoolean("mcoo.irisaddon.noEmptySectionSkip"));
    }

    GpuBeamOcclusionPass(boolean skipEmptySections) {
        this.skipEmptySections = skipEmptySections;
    }

    private void select(Target target) {
        framebuffer = target.fbo();
        textures = target.ids();
    }

    private boolean selectMap(VolumetricBeam beam, GpuVoxelGrid grid, boolean eligible, long version) {
        if (scratch == null) scratch = new Target(framebuffer, textures);
        select(scratch);
        if (!eligible || NO_CACHE) return false;
        Key key = new Key(beam);
        Entry entry = maps.get(key);
        long gen = grid.modificationGeneration();
        int frame = VolumetricBeamCollector.frame();
        if (entry != null && entry.volumeVersion == version
                && (version != 0 || grid.unchanged(entry.generation, entry.bounds))) {
            select(entry.target);
            entry.generation = gen;
            entry.frame = frame;
            hits++;
            return true;
        }
        // Moving beams share the scratch framebuffer until they repeat a pose.
        if (entry == null && recent.add(key)) {
            if (recent.size() > 256) recent.removeFirst();
            return false;
        }
        Target target;
        if (entry != null) {
            target = entry.target;
        } else if (maps.size() >= Math.min(32, (96 << 20) / (size * size * (FULL_COLOR ? 48 : 32)))) {
            // A cyclic scan of N+1 fixed lights would evict every one of N maps
            // just before reuse. Keep the current and previous frame resident.
            // Overflow still bakes to scratch at exactly the same resolution.
            if (frame - maps.firstEntry().getValue().frame <= 1) return false;
            target = maps.pollFirstEntry().getValue().target;
        } else {
            framebuffer = -1;
            textures = new int[] {-1,-1,-1};
            try {
                for (int i = 0; i < 3; i++) textures[i] = createTargetTexture(size, i);
                createFramebuffer(size);
                target = new Target(framebuffer, textures);
            } catch (RuntimeException failure) {
                releaseTarget(new Target(framebuffer, textures));
                select(scratch);
                return false;
            }
        }
        select(target);
        double extra = (Math.max(1, beam.aspectY()) * 1.04 - 1) * beam.coneLength() * beam.tanHalf();
        Entry next = new Entry(target, gen, BeamEntityOccluder.coneBounds(beam).inflate(extra + 2), frame);
        next.volumeVersion = version;
        maps.put(key, next);
        return false;
    }

    private static void releaseTarget(Target target) {
        if (target.fbo() > 0) GlStateManager._glDeleteFramebuffers(target.fbo());
        for (int id : target.ids()) if (id > 0) GlStateManager._deleteTexture(id);
    }

    private int[] textures = {-1, -1, -1};
    private int size = -1;
    private boolean failed;
    private boolean loggedBake;
    private long lastBakeNanos;

    private int uniformVoxelTex = -1;
    private int uniformShapePalette = -1;
    private int uniformTexelBase = -1;
    private int uniformBoxMin = -1;
    private int uniformLampTable = -1;
    private int uniformBoxMax = -1;
    private int uniformWorldOrigin = -1;
    private int uniformAxis = -1;
    private int uniformSide = -1;
    private int uniformSide2 = -1;
    private int uniformAspectY = -1;
    private int uniformParallelRadius = -1;
    private int uniformTanHalf = -1;
    private int uniformConeLen = -1;
    private int uniformAxialOrigin = -1;
    private int uniformRefractionEnabled = -1;
    private int uniformHasClipPlane = -1;
    private int uniformClipPlaneWorld = -1;
    private int uniformEntityCount = -1;
    private final int[] uniformEntityMin = new int[BeamEntityOccluder.MAX_ENTITIES];
    private final int[] uniformEntityMax = new int[BeamEntityOccluder.MAX_ENTITIES];
    private int uniformEntityShadowTex = -1, uniformEmptySections = -1, uniformSkipEmptySections = -1;
    private int uniformHasEntityShadow = -1;

    /**
     * 确保程序 / FBO / 3 张 RGBA32F 附件就绪；{@code gridSize} 变化时重建附件。
     */
    public boolean ensureInitialized(int gridSize) {
        if (failed) {
            return false;
        }
        int baseGrid = gridSize <= 0 ? IrisAddonConfig.DEFAULT_GRID_SIZE : gridSize;
        // GPU 4× 超采样（默认 64 -> 256×256，128 -> 512×512）：把墙面实体/方块阴影与彩色玻璃
        // 投影分辨率提升 16 倍，彻底消除低分辨率遮挡图的锯齿台阶，同时显存仅 3~12 MB。
        int requested = Math.max(64, Math.min(512, baseGrid * 4));
        try {
            if (program <= 0) {
                int vertexShader = GlShaders.compile(GL20.GL_VERTEX_SHADER,
                        "mcoo_gpu_dda.vsh", VERTEX_SHADER);
                int fragmentShader = GlShaders.compile(GL20.GL_FRAGMENT_SHADER,
                        "mcoo_gpu_dda.fsh", FRAGMENT_SHADER);
                program = GlShaders.link("mcoo_gpu_dda", vertexShader, fragmentShader);
                uniformVoxelTex = GlStateManager._glGetUniformLocation(program, "uVoxelTex");
                uniformShapePalette = GlStateManager._glGetUniformLocation(program, "uShapePalette");
                uniformTexelBase = GlStateManager._glGetUniformLocation(program, "uTexelBase");
                uniformBoxMin = GlStateManager._glGetUniformLocation(program, "uBoxMin");
                uniformLampTable = GlStateManager._glGetUniformLocation(program, "uLampTable");
                uniformEmptySections = GlStateManager._glGetUniformLocation(program, "uEmptySections");
                uniformSkipEmptySections = GlStateManager._glGetUniformLocation(program, "uSkipEmptySections");
                uniformBoxMax = GlStateManager._glGetUniformLocation(program, "uBoxMax");
                uniformWorldOrigin = GlStateManager._glGetUniformLocation(program, "uWorldOrigin");
                uniformAxis = GlStateManager._glGetUniformLocation(program, "uAxis");
                uniformSide = GlStateManager._glGetUniformLocation(program, "uSide");
                uniformSide2 = GlStateManager._glGetUniformLocation(program, "uSide2");
                uniformAspectY = GlStateManager._glGetUniformLocation(program, "uAspectY");
                uniformParallelRadius = GlStateManager._glGetUniformLocation(program, "uParallelRadius");
            uniformTanHalf = GlStateManager._glGetUniformLocation(program, "uTanHalf");
                uniformConeLen = GlStateManager._glGetUniformLocation(program, "uConeLen");
                uniformAxialOrigin = GlStateManager._glGetUniformLocation(program, "uAxialOrigin");
                uniformRefractionEnabled = GlStateManager._glGetUniformLocation(program, "uRefractionEnabled");
                uniformHasClipPlane = GlStateManager._glGetUniformLocation(program, "uHasClipPlane");
                uniformClipPlaneWorld = GlStateManager._glGetUniformLocation(program, "uClipPlaneWorld");
                uniformEntityCount = GlStateManager._glGetUniformLocation(program, "uEntityCount");
                uniformEntityShadowTex = GlStateManager._glGetUniformLocation(program, "uEntityShadowTex");
                uniformHasEntityShadow = GlStateManager._glGetUniformLocation(program, "uHasEntityShadow");
                for (int i = 0; i < BeamEntityOccluder.MAX_ENTITIES; i++) {
                    uniformEntityMin[i] = GlStateManager._glGetUniformLocation(
                            program, "uEntityMin[" + i + "]");
                    uniformEntityMax[i] = GlStateManager._glGetUniformLocation(
                            program, "uEntityMax[" + i + "]");
                }
                if (program <= 0 || uniformVoxelTex < 0 || uniformShapePalette < 0 || uniformTexelBase < 0 || uniformBoxMin < 0
                        || uniformLampTable < 0 || uniformEmptySections < 0 || uniformSkipEmptySections < 0
                        || uniformBoxMax < 0 || uniformWorldOrigin < 0 || uniformAxis < 0
                        || uniformSide < 0 || uniformSide2 < 0 || uniformAspectY < 0 || uniformParallelRadius < 0 || uniformTanHalf < 0
                        || uniformConeLen < 0 || uniformAxialOrigin < 0 || uniformRefractionEnabled < 0
                        || uniformHasClipPlane < 0
                        || uniformClipPlaneWorld < 0 || uniformEntityCount < 0
                        || uniformEntityShadowTex < 0 || uniformHasEntityShadow < 0
                        || uniformEntityMin[0] < 0 || uniformEntityMax[0] < 0) {
                    throw new IllegalStateException("GPU DDA 程序 / uniform 缺失 program=" + program);
                }
                vao = GlStateManager._glGenVertexArrays();
                if (vao <= 0) {
                    throw new IllegalStateException("GPU DDA VAO 创建失败");
                }
            }
            if (framebuffer > 0 && size == requested) {
                return true;
            }
            destroyTargets();
            for (int i = 0; i < 3; i++) {
                textures[i] = createTargetTexture(requested, i);
            }
            createFramebuffer(requested);
            size = requested;
            LOGGER.info("GPU DDA 遮挡 Pass 就绪：{}×{} 圆盘射线，3 MRT (32F depth, 16F/32F color)（GL_LINEAR / "
                            + "GL_CLAMP_TO_EDGE），最多 {} 步 Amanatides & Woo DDA",
                    requested, requested, MAX_DDA_STEPS);
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("GPU DDA 遮挡 Pass 初始化失败，本体灯具改用 CPU 遮挡，管线重建后重试", throwable);
            destroy();
            failed = true;
            return false;
        }
    }

    private static int createTargetTexture(int targetSize, int attachment) {
        int texture = GlStateManager._genTexture();
        if (texture <= 0) {
            throw new IllegalStateException("GPU DDA glGenTextures 返回 0");
        }
        GlStateManager._activeTexture(GL13.GL_TEXTURE1);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, attachment == 0 || FULL_COLOR ? GL30.GL_RGBA32F : GL30.GL_RGBA16F, targetSize, targetSize,
                0, GL11.GL_RGBA, GL11.GL_FLOAT, (ByteBuffer) null);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        return texture;
    }

    private void createFramebuffer(int targetSize) throws IllegalStateException {
        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            framebuffer = GlStateManager.glGenFramebuffers();
            if (framebuffer <= 0) {
                throw new IllegalStateException("GPU DDA glGenFramebuffers 返回 0");
            }
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, framebuffer);
            for (int i = 0; i < 3; i++) {
                GlStateManager._glFramebufferTexture2D(GL30.GL_FRAMEBUFFER,
                        GL30.GL_COLOR_ATTACHMENT0 + i, GL11.GL_TEXTURE_2D, textures[i], 0);
            }
            GL20.glDrawBuffers(DRAW_BUFFERS);
            GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
            int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
            if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("GPU DDA FBO incomplete: 0x" + Integer.toHexString(status)
                        + " size=" + targetSize);
            }
        } finally {
            // Never leak the bake FBO into the caller's screen-space pass.
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
        }
    }

    /**
     * 用 GPU DDA 实时烘焙一盏灯的遮挡 / 染色图。成功返回 {@code true}，随后
     * {@link #cutTexture()} / {@link #color1Texture()} / {@link #color2Texture()} 可直接绑定采样。
     */
    public boolean bake(VolumetricBeam beam, GpuVoxelGrid grid) {
        return bake(beam, grid, 0, true);
    }

    /**
     * @param entityShadowTexture    v1.11.0 entity model light-space shadow map texture id, or 0
     * @param allowEntityBoxFallback when no model shadow map is supplied, use the legacy 32-AABB
     *                               test (only after a failed bake; no entities = skip)
     */
    public boolean bake(VolumetricBeam beam, GpuVoxelGrid grid,
                        int entityShadowTexture, boolean allowEntityBoxFallback) {
        return bake(beam, grid, entityShadowTexture, allowEntityBoxFallback, null);
    }

    boolean bake(VolumetricBeam beam, GpuVoxelGrid grid, int entityShadowTexture,
                 boolean allowEntityBoxFallback, LampVoxelPages.Volume volume) {
        reusedMap = false;
        if (beam == null || grid == null || !grid.isReady()) {
            return false;
        }
        // 灯口在 GPU 3D 体素滑窗外（例如水平 >120 格、高空俯视地面机场，或所在区块段尚未上传完）时返回 false，
        // 让调用方无缝回落到覆盖更远的 CPU ConeOcclusion2D，避免突然丢失染色与遮挡！
        if (volume == null && !grid.coversForBake(beam.originX(), beam.originY(), beam.originZ())) {
            return false;
        }
        if (!ensureInitialized(IrisAddonConfig.beamGridSize())) {
            return false;
        }
        try {
            if (selectMap(beam, grid, entityShadowTexture <= 0 && !allowEntityBoxFallback,
                    volume == null ? 0 : volume.version)) {
                reusedMap = true;
                return true;
            }
            draws++;
            long started = System.nanoTime();
            Vector3f axis = new Vector3f(beam.axis()).normalize();
            Vector3f[] basis = beam.basis();
            Vector3f side = basis[0];
            Vector3f side2 = basis[1];
            float aspectY = Math.max(0.25F, beam.aspectY());
            float tanHalf = beam.tanHalf();
            if (!Float.isFinite(tanHalf) || (tanHalf <= 0.0F && !beam.isLaser())) {
                return false;
            }
            float coneLen = beam.coneLength();
            float axialOrigin = -beam.startOffset();
            int minX = volume == null ? grid.minBlockX() : volume.x * 16;
            int minY = volume == null ? grid.minBlockY() : volume.y * 16;
            int minZ = volume == null ? grid.minBlockZ() : volume.z * 16;
            float originX = (float) (beam.originX() - minX);
            float originY = (float) (beam.originY() - minY);
            float originZ = (float) (beam.originZ() - minZ);
            float boxMaxX = volume == null ? grid.maxBlockX() - minX + 1 : volume.nx * 16;
            float boxMaxY = volume == null ? grid.maxBlockY() - minY + 1 : volume.ny * 16;
            float boxMaxZ = volume == null ? grid.maxBlockZ() - minZ + 1 : volume.nz * 16;

            int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
            int[] viewport = new int[4];
            GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
            int previousProgram = GlStateManager._getInteger(GL20.GL_CURRENT_PROGRAM);
            int previousVao = GlStateManager._getInteger(GL30.GL_VERTEX_ARRAY_BINDING);
            int emptyTexture = volume == null && skipEmptySections ? grid.emptySections.texture() : 0;
            int previousEmpty = 0;
            Minecraft minecraft = Minecraft.getInstance();
            boolean hasEntityShadow = entityShadowTexture > 0;
            List<AABB> entityBoxes = (!hasEntityShadow && allowEntityBoxFallback && minecraft != null)
                    ? BeamEntityOccluder.collect(minecraft.level, beam) : List.of();
            try {
                GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
                GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, framebuffer);
                GlStateManager._viewport(0, 0, size, size);
                GlStateManager._disableScissorTest();
                GlStateManager._disableDepthTest();
                GlStateManager._depthMask(false);
                GlStateManager._disableBlend(0);
                GlStateManager._disableCull();
                GlStateManager._colorMask(0, 0xF);

                GlStateManager._glUseProgram(program);
                GL20.glUniform1i(uniformVoxelTex, grid.textureUnit());
                GL20.glUniform1i(uniformLampTable, volume == null ? -1 : volume.table);
                GL20.glUniform1i(uniformEmptySections, EmptyVoxelSections.UNIT);
                GL20.glUniform1i(uniformSkipEmptySections, skipEmptySections && (volume != null || emptyTexture > 0) ? 1 : 0);
                GL20.glUniform1i(uniformShapePalette, grid.shapePaletteUnit());
                GL20.glUniform3i(uniformTexelBase,
                        grid.texelBaseX(), grid.texelBaseY(), grid.texelBaseZ());
                GL20.glUniform3f(uniformBoxMin, 0.0F, 0.0F, 0.0F);
                GL20.glUniform3f(uniformBoxMax, boxMaxX, boxMaxY, boxMaxZ);
                GL20.glUniform3f(uniformWorldOrigin, originX, originY, originZ);
                GL20.glUniform3f(uniformAxis, axis.x, axis.y, axis.z);
                GL20.glUniform3f(uniformSide, side.x, side.y, side.z);
                GL20.glUniform3f(uniformSide2, side2.x, side2.y, side2.z);
                GL20.glUniform1f(uniformAspectY, aspectY);
                GL20.glUniform1f(uniformTanHalf, tanHalf);
                GL20.glUniform1f(uniformParallelRadius, beam.isLaser() ? beam.apertureRadius() : 0f);
                GL20.glUniform1f(uniformConeLen, coneLen);
                GL20.glUniform1f(uniformAxialOrigin, axialOrigin);
                GL20.glUniform1i(uniformRefractionEnabled,
                        !beam.isLaser() && IrisAddonConfig.beamRefractionEnabled() ? 1 : 0);
                Vector4f clipPlane = beam.clipPlane();
                if (clipPlane != null) {
                    // Shader ray coordinates are relative to the voxel window's min corner;
                    // shift the world plane constant into that local frame.
                    float clipW = (float) (clipPlane.x * minX
                            + clipPlane.y * minY
                            + clipPlane.z * minZ + clipPlane.w);
                    GL20.glUniform1i(uniformHasClipPlane, 1);
                    GL20.glUniform4f(uniformClipPlaneWorld,
                            clipPlane.x, clipPlane.y, clipPlane.z, clipW);
                } else {
                    GL20.glUniform1i(uniformHasClipPlane, 0);
                    GL20.glUniform4f(uniformClipPlaneWorld, 0.0F, 0.0F, 0.0F, 0.0F);
                }
                GL20.glUniform1i(uniformEntityShadowTex, EntityModelShadowPass.TEXTURE_UNIT);
                GL20.glUniform1i(uniformHasEntityShadow, hasEntityShadow ? 1 : 0);
                GL20.glUniform1i(uniformEntityCount, entityBoxes.size());
                for (int i = 0; i < entityBoxes.size(); i++) {
                    AABB box = entityBoxes.get(i);
                    GL20.glUniform4f(uniformEntityMin[i],
                            (float) (box.minX - beam.originX()),
                            (float) (box.minY - beam.originY()),
                            (float) (box.minZ - beam.originZ()), 0.0F);
                    GL20.glUniform4f(uniformEntityMax[i],
                            (float) (box.maxX - beam.originX()),
                            (float) (box.maxY - beam.originY()),
                            (float) (box.maxZ - beam.originZ()), 0.0F);
                }

                GlStateManager._activeTexture(GL13.GL_TEXTURE0 + grid.textureUnit());
                GL11.glBindTexture(GL12.GL_TEXTURE_3D, volume == null ? grid.textureId() : grid.lampPages.texture());
                if (emptyTexture > 0) {
                    GlStateManager._activeTexture(GL13.GL_TEXTURE0 + EmptyVoxelSections.UNIT);
                    previousEmpty = GL11.glGetInteger(GL12.GL_TEXTURE_BINDING_3D);
                    GL11.glBindTexture(GL12.GL_TEXTURE_3D, emptyTexture);
                }
                if (hasEntityShadow) {
                    GlStateManager._activeTexture(GL13.GL_TEXTURE0 + EntityModelShadowPass.TEXTURE_UNIT);
                    GlStateManager._bindTexture(0);
                    GlStateManager._bindTexture(entityShadowTexture);
                }
                GlStateManager._activeTexture(GL13.GL_TEXTURE0 + grid.shapePaletteUnit());
                GlStateManager._bindTexture(0);
                GlStateManager._bindTexture(grid.shapePaletteTextureId());
                GlStateManager._glBindVertexArray(vao);
                GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);
            } finally {
                if (emptyTexture > 0) {
                    GlStateManager._activeTexture(GL13.GL_TEXTURE0 + EmptyVoxelSections.UNIT);
                    GL11.glBindTexture(GL12.GL_TEXTURE_3D, previousEmpty);
                }
                GlStateManager._activeTexture(GL13.GL_TEXTURE0 + EntityModelShadowPass.TEXTURE_UNIT);
                GlStateManager._bindTexture(0);
                GlStateManager._activeTexture(GL13.GL_TEXTURE0 + grid.shapePaletteUnit());
                GlStateManager._bindTexture(0);
                GlStateManager._activeTexture(GL13.GL_TEXTURE0 + grid.textureUnit());
                GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
                GlStateManager._activeTexture(GL13.GL_TEXTURE0);
                GlStateManager._glBindVertexArray(previousVao > 0 ? previousVao : 0);
                GlStateManager._glUseProgram(previousProgram > 0 ? previousProgram : 0);
                GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
                GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
                GlStateManager._viewport(viewport[0], viewport[1], viewport[2], viewport[3]);
                GlStateManager._depthMask(true);
                GlStateManager._enableDepthTest();
                GlStateManager._enableCull();
                GlStateManager._colorMask(0, 0xF);
                // The caller re-applies beginBeamState(), but restore blend here too so a
                // failed bake can never leave the following beam draw in overwrite mode.
                GlStateManager._enableBlend(0);
                GlStateManager._blendFuncSeparate(
                        GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR,
                        GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR);
            }
            lastBakeNanos = System.nanoTime() - started;
            if (!loggedBake) {
                loggedBake = true;
                LOGGER.info("GPU DDA 遮挡烘焙已激活：grid={}×{}，体素滑窗包围盒 [{},{}]×[{},{}]×[{},{}]，"
                                + "首帧耗时 {} µs",
                        size, size,
                        grid.minBlockX(), grid.maxBlockX(), grid.minBlockY(), grid.maxBlockY(),
                        grid.minBlockZ(), grid.maxBlockZ(), lastBakeNanos / 1000L);
            }
            return true;
        } catch (Throwable throwable) {
            failed = true;
            LOGGER.error("GPU DDA 烘焙失败，本体灯具改用 CPU 遮挡，管线重建后重试", throwable);
            return false;
        }
    }

    boolean failed() {
        return failed;
    }

    public int cutTexture() {
        return textures[0];
    }

    public int color1Texture() {
        return textures[1];
    }

    public int color2Texture() {
        return textures[2];
    }

    public int gridSize() {
        return size;
    }

    public long lastBakeNanos() {
        return lastBakeNanos;
    }

    String drainStats() {
        String result = "mapHits=" + hits + " mapDraws=" + draws + " maps=" + maps.size();
        hits = draws = 0;
        return result;
    }

    private void destroyTargets() {
        if (scratch != null) select(scratch);
        scratch = null;
        for (Entry entry : maps.values()) releaseTarget(entry.target);
        maps.clear();
        recent.clear();
        if (framebuffer > 0) {
            try {
                GlStateManager._glDeleteFramebuffers(framebuffer);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            framebuffer = -1;
        }
        for (int i = 0; i < 3; i++) {
            if (textures[i] > 0) {
                try {
                    GlStateManager._deleteTexture(textures[i]);
                } catch (Throwable ignored) {
                    // GL context may already be gone.
                }
                textures[i] = -1;
            }
        }
        size = -1;
    }

    public void destroy() {
        destroyTargets();
        if (vao > 0) {
            try {
                GL30.glDeleteVertexArrays(vao);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            vao = -1;
        }
        if (program > 0) {
            try {
                GlStateManager.glDeleteProgram(program);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            program = -1;
        }
        uniformVoxelTex = -1;
        uniformTexelBase = -1;
        uniformBoxMin = -1;
        uniformBoxMax = -1;
        uniformWorldOrigin = -1;
        uniformAxis = -1;
        uniformSide = -1;
        uniformSide2 = -1;
        uniformAspectY = -1;
        uniformTanHalf = -1;
        uniformConeLen = -1;
        uniformAxialOrigin = -1;
        uniformRefractionEnabled = -1;
        uniformHasClipPlane = -1;
        uniformClipPlaneWorld = -1;
        uniformEntityCount = -1;
        uniformEntityShadowTex = -1;
        uniformHasEntityShadow = -1;
        java.util.Arrays.fill(uniformEntityMin, -1);
        java.util.Arrays.fill(uniformEntityMax, -1);
        loggedBake = false;
        failed = false;
        lastBakeNanos = 0L;
    }
}
