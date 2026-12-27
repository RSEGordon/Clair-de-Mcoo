package dev.mcoo.irisaddon;

import dev.mcoo.irisaddon.graphics.ShaderSource;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.textures.GpuTexture;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.RenderTargets;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.FloatBuffer;
import java.util.List;

/**
 * 通用体积光锥 GPU Pass（探照灯 + Round 2 飞机探照灯共用）。
 *
 * <h2>执行时机</h2>
 * <p>{@code IrisStageHooks#onAfterFinalPass}：{@code FinalPassRenderer.renderFinalPass()} 之后、
 * HUD/GUI 之前。此时完整世界画面（地形/天空/云/水/玻璃/色调映射）已经在
 * {@code gameRenderer.mainRenderTarget().getColorTexture()} 里，Iris 的 {@code depthtex1}
 * （不透明深度）仍然完好。</p>
 *
 * <h2>Round 1 相对 Phase 2 的关键重制</h2>
 * <ol>
 *   <li><b>删除 {@code midCut} 单扇区硬平面截断</b>：光程区间 {@code [tEnter, tExit]} 只由
 *       圆锥解析交点与场景欧氏深度 {@code tScene} 决定。天空刀切线 / 交叉暗楔块的根因被移除。</li>
 *   <li><b>自适应积分</b>：沿可见光程分配采样区间，复用相邻端点，
 *       在遮挡和染色边界补采样，避免逐像素随机抖动在暗部产生亮点。</li>
 *   <li><b>2D 圆盘遮挡图 + 柔和半影</b>：{@code ConeOcclusion2D} 提供的 {@code G×G} 圆盘数据
 *       用硬件 {@code GL_LINEAR} 采样；{@code cut} 处用随轴向变宽的 {@code smoothstep} 半影，
 *       遮挡阴影不再是刀切。</li>
 *   <li><b>利落探照灯轮廓</b>：{@code rim = 1 - smoothstep(edgeStart, 1, rNorm)}，
 *       {@code edgeStart = beam.edgeSharpness}（默认 0.72）。内部饱满、外缘干净收边。</li>
 *   <li><b>三张独立遮挡纹理</b>（{@code cut/cross}/{@code color1}/{@code color2}），
 *       绝不拼在同一张纹理不同行，杜绝 {@code GL_LINEAR} 跨行串色。</li>
 * </ol>
 *
 * <h2>混合</h2>
 * <p>Screen Blend：{@code src*1 + dst*(1-src)}（{@code GL_ONE, GL_ONE_MINUS_SRC_COLOR}），
 * 片元只写 RGB。多束光交叉严格单调增亮，绝不会变暗或产生黑边。
 * Beer-Lambert {@code (1-exp(-radiance)) * uMaxOpacity} 保证最亮也只吃掉配置上限的背光，
 * 石砖纹理 / 玻璃格线 / 星空始终清晰透出。</p>
 */
public final class VolumetricBeamRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger(McooLightIrisAddon.MOD_ID);

    /** 单位圆锥侧面 + 封盖的分段数（固定 32；与遮挡射线栅格解耦）。 */
    private static final int CONE_SEGMENTS = 32;
    private static final int FLOATS_PER_VERTEX = 3;
    private static final int CONE_VERTEX_COUNT = CONE_SEGMENTS * 6;

    /** 贴墙软交界宽度（格）。 */
    private static final float SOFT_DEPTH = 0.65F;
    /** 渲染长度不超过远平面的这个比例，避免远端封盖被裁剪。 */
    private static final float FAR_PLANE_MARGIN = 0.92F;
    private static final float MIN_RENDER_LENGTH = 0.05F;
    private static final int INTERVALS = 32;
    private static final float[] CLEAR_BEAMS = {0, 0, 0, 0};
    /** Monotonic animation clock origin for underwater caustics / light curtains. */
    private static final long TIME_ORIGIN_NANOS = System.nanoTime();

    private static final String VERTEX_SHADER = ShaderSource.load("beam/volume.vsh");

    private static final String FRAGMENT_SHADER = ShaderSource.load("beam/volume.fsh")
            .replace("BEAM_INTERVALS", Integer.toString(INTERVALS));

    private int program = -1;
    private int resolveProgram = -1;
    private int vao = -1;
    private int vbo = -1;
    private int occCutTexture = -1;
    private int occCol1Texture = -1;
    private int occCol2Texture = -1;
    private int occlusionSize = -1;
    private boolean initialized;
    private boolean failed;

    /** Round 2A：GPU 3D 体素滑窗 + GPU DDA 遮挡烘焙 Pass。 */
    private final GpuVoxelGrid voxelGrid;
    private final boolean ownsGrid;

    public VolumetricBeamRenderer() {
        voxelGrid = new GpuVoxelGrid();
        ownsGrid = true;
    }

    VolumetricBeamRenderer(GpuVoxelGrid sharedGrid) {
        voxelGrid = sharedGrid;
        ownsGrid = false;
    }

    private final GpuBeamOcclusionPass gpuOcclusion = new GpuBeamOcclusionPass();
    /** v1.11.0: true 3D articulated entity model light-space shadow map. */
    private final EntityModelShadowPass entityShadowPass = new EntityModelShadowPass();
    /** v1.12.0: true dynamic per-ray volumetric optical engine (refraction/reflection/dispersion). */
    private static final java.util.Comparator<VolumetricBeam> SECONDARY_ORDER =
            java.util.Comparator.nullsLast(java.util.Comparator.comparingDouble(VolumetricBeam::originX)
                    .thenComparingDouble(VolumetricBeam::originY)
                    .thenComparingDouble(VolumetricBeam::originZ)
                    .thenComparingDouble(b -> b.axis().x)
                    .thenComparingDouble(b -> b.axis().y)
                    .thenComparingDouble(b -> b.axis().z)
                    .thenComparingDouble(VolumetricBeam::range)
                    .thenComparingDouble(VolumetricBeam::angleDeg));
    private final java.util.ArrayList<VolumetricBeam> batch = new java.util.ArrayList<>();
    private long lastOpticalError;
    private final DynamicOpticalRayPass dynamicOptics = new DynamicOpticalRayPass();

    // Vertex shader uniforms
    private int uniformViewProj = -1;
    private int uniformApex = -1;
    private int uniformSideScaled = -1;
    private int uniformSide2Scaled = -1;
    private int uniformAxisScaled = -1;
    // Fragment shader uniforms
    private int uniformSceneDepth = -1;
    private final MirrorTiles mirrorTiles = new MirrorTiles();
    private int uniformMirrorPass, uniformMirrorData, uniformMirrorTiles, uniformHdrCapture;
    private int uniformFullDepth = -1;
    private int uniformPromoteFullDepth = -1;
    private int uniformVoxelTex = -1;
    private int uniformHasVoxelGrid = -1;
    private int uniformCamMinusVoxelMin = -1;
    private int uniformVoxelSize = -1;
    private int uniformTexelBase = -1;
    private int uniformOccCutTex = -1;
    private int uniformOccCol1Tex = -1;
    private int uniformOccCol2Tex = -1;
    private int uniformSceneColor = -1;
    private int uniformInvView = -1;
    private int uniformSurfaceLightEnabled = -1;
    private int uniformSurfaceLightIntensity = -1;
    private int uniformWorldOriginCamRel = -1;
    private static final int LASER_VERTICES = 36;
    // Narrow shafts cover very few mask texels before the three blur levels.
    private static final float LASER_BLOOM_GAIN = 5f;
    private final LaserOptics laserOptics = new LaserOptics();
    private final java.util.ArrayList<VolumetricBeam> laserSources = new java.util.ArrayList<>();
    private int uniformLaserStartRadius;
    private int startSurface, startDivider, endSurface, endDivider;
    private int uniformLaserCoreIntensity;
    private int uniformLaserBloomGain;
    private int uniformResolution = -1;
    private int uniformReverseZ = -1;
    private int uniformInvProj = -1;
    private int uniformFogColor = -1;
    private int uniformSoftDepth = -1;
    private int uniformIntensity = -1;
    private int uniformMaxOpacity = -1;
    private final EmitterVisibility emitterVisibility = new EmitterVisibility();
    private int uniformEmitter, uniformPhotometry, uniformBoundary;
    private int uniformProfile = -1;
    private int uniformEdgeSharpness = -1;
    private int uniformHasOcclusion = -1;
    private int uniformAxis = -1;
    private int uniformSide = -1;
    private int uniformSide2 = -1;
    private int uniformCosHalf = -1;
    private int uniformTanHalf = -1;
    private int uniformConeLen = -1;
    private int uniformAxialStart = -1;
    private int uniformAxialOrigin = -1;
    private int uniformBrightness = -1;
    private int uniformBaseColor = -1;
    private int uniformTime = -1;
    private int uniformWaterScatterBoost = -1;
    private int uniformBeamUnderwater = -1;
    private int uniformHasClipPlane = -1;
    private int uniformClipPlane = -1;
    private int uniformHasClipPlane2 = -1;
    private int uniformClipPlane2 = -1;
    private int uniformGlassInterior = -1;
    private int uniformCamWorld = -1;
    private int uniformAxialPathOffset = -1;
    private int uniformTotalRange = -1;
    private int uniformApertureRadius = -1;
    private int uniformNormOverride = -1;
    private int uniformAspectY = -1;

    private final FloatBuffer matrixBuffer = BufferUtils.createFloatBuffer(16);
    private final FloatBuffer matrix3Buffer = BufferUtils.createFloatBuffer(9);
    private final Vector3f fogColor = new Vector3f();

    private boolean loggedFirstDraw;
    private boolean loggedDepthUnavailable;
    private boolean loggedFallbackProjection;
    private boolean loggedDepthFallback;

    public boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            int vertexShader = compileShader(GL20.GL_VERTEX_SHADER, "mcoo_iris_beam.vsh", VERTEX_SHADER);
            int fragmentShader = compileShader(GL20.GL_FRAGMENT_SHADER, "mcoo_iris_beam.fsh", FRAGMENT_SHADER);
            program = linkProgram("mcoo_iris_beam", vertexShader, fragmentShader);
            resolveProgram = linkProgram("beam resolve",
                    compileShader(GL20.GL_VERTEX_SHADER, "beam resolve vs", ShaderSource.load("optics/composite.vsh")),
                    compileShader(GL20.GL_FRAGMENT_SHADER, "beam resolve fs", ShaderSource.load("beam/resolve.fsh")));

            uniformEmitter = GL20.glGetUniformLocation(program,"uEmitter");
            uniformPhotometry = GL20.glGetUniformLocation(program,"uPhotometry");
            uniformBoundary = GL20.glGetUniformLocation(program,"uBoundary");
            uniformViewProj = GlStateManager._glGetUniformLocation(program, "uViewProj");
            uniformApex = GlStateManager._glGetUniformLocation(program, "uApex");
            uniformSideScaled = GlStateManager._glGetUniformLocation(program, "uSideScaled");
            uniformSide2Scaled = GlStateManager._glGetUniformLocation(program, "uSide2Scaled");
            uniformAxisScaled = GlStateManager._glGetUniformLocation(program, "uAxisScaled");

            uniformSceneDepth = GlStateManager._glGetUniformLocation(program, "uSceneDepth");
            uniformMirrorPass = GlStateManager._glGetUniformLocation(program, "uMirrorPass");
            startSurface = GlStateManager._glGetUniformLocation(program, "uStartSurface");
            startDivider = GlStateManager._glGetUniformLocation(program, "uStartDivider");
            endSurface = GlStateManager._glGetUniformLocation(program, "uEndSurface");
            endDivider = GlStateManager._glGetUniformLocation(program, "uEndDivider");
            uniformLaserStartRadius = GlStateManager._glGetUniformLocation(program, "uLaserStartRadius");
            uniformLaserCoreIntensity = GlStateManager._glGetUniformLocation(program, "uLaserCoreIntensity");
            uniformLaserBloomGain = GlStateManager._glGetUniformLocation(program, "uLaserBloomGain");
            uniformHdrCapture = GlStateManager._glGetUniformLocation(program, "uHdrCapture");
            uniformMirrorData = GlStateManager._glGetUniformLocation(program, "uMirrorData");
            uniformMirrorTiles = GlStateManager._glGetUniformLocation(program, "uMirrorTiles");
            uniformFullDepth = GlStateManager._glGetUniformLocation(program, "uFullDepth");
            uniformPromoteFullDepth = GlStateManager._glGetUniformLocation(program, "uPromoteFullDepth");
            uniformVoxelTex = GlStateManager._glGetUniformLocation(program, "uVoxelTex");
            uniformHasVoxelGrid = GlStateManager._glGetUniformLocation(program, "uHasVoxelGrid");
            uniformCamMinusVoxelMin = GlStateManager._glGetUniformLocation(program, "uCamMinusVoxelMin");
            uniformVoxelSize = GlStateManager._glGetUniformLocation(program, "uVoxelSize");
            uniformTexelBase = GlStateManager._glGetUniformLocation(program, "uTexelBase");
            uniformOccCutTex = GlStateManager._glGetUniformLocation(program, "uOccCutTex");
            uniformOccCol1Tex = GlStateManager._glGetUniformLocation(program, "uOccCol1Tex");
            uniformOccCol2Tex = GlStateManager._glGetUniformLocation(program, "uOccCol2Tex");
            uniformSceneColor = GlStateManager._glGetUniformLocation(program, "uSceneColor");
            uniformInvView = GlStateManager._glGetUniformLocation(program, "uInvView");
            uniformSurfaceLightEnabled = GlStateManager._glGetUniformLocation(program, "uSurfaceLightEnabled");
            uniformSurfaceLightIntensity = GlStateManager._glGetUniformLocation(program, "uSurfaceLightIntensity");
            uniformWorldOriginCamRel = GlStateManager._glGetUniformLocation(program, "uWorldOriginCamRel");
            uniformResolution = GlStateManager._glGetUniformLocation(program, "uResolution");
            uniformReverseZ = GlStateManager._glGetUniformLocation(program, "uReverseZ");
            uniformInvProj = GlStateManager._glGetUniformLocation(program, "uInvProj");
            uniformFogColor = GlStateManager._glGetUniformLocation(program, "uFogColor");
            uniformSoftDepth = GlStateManager._glGetUniformLocation(program, "uSoftDepth");
            uniformIntensity = GlStateManager._glGetUniformLocation(program, "uIntensity");
            uniformMaxOpacity = GlStateManager._glGetUniformLocation(program, "uMaxOpacity");
            uniformProfile = GlStateManager._glGetUniformLocation(program, "uProfile");
            uniformEdgeSharpness = GlStateManager._glGetUniformLocation(program, "uEdgeSharpness");
            uniformHasOcclusion = GlStateManager._glGetUniformLocation(program, "uHasOcclusion");
            uniformAxis = GlStateManager._glGetUniformLocation(program, "uAxis");
            uniformSide = GlStateManager._glGetUniformLocation(program, "uSide");
            uniformSide2 = GlStateManager._glGetUniformLocation(program, "uSide2");
            uniformCosHalf = GlStateManager._glGetUniformLocation(program, "uCosHalf");
            uniformTanHalf = GlStateManager._glGetUniformLocation(program, "uTanHalf");
            uniformConeLen = GlStateManager._glGetUniformLocation(program, "uConeLen");
            uniformAxialStart = GlStateManager._glGetUniformLocation(program, "uAxialStart");
            uniformAxialOrigin = GlStateManager._glGetUniformLocation(program, "uAxialOrigin");
            uniformBrightness = GlStateManager._glGetUniformLocation(program, "uBrightness");
            uniformBaseColor = GlStateManager._glGetUniformLocation(program, "uBaseColor");
            uniformTime = GlStateManager._glGetUniformLocation(program, "uTime");
            uniformWaterScatterBoost = GlStateManager._glGetUniformLocation(program, "uWaterScatterBoost");
            uniformBeamUnderwater = GlStateManager._glGetUniformLocation(program, "uBeamUnderwater");
            uniformHasClipPlane = GlStateManager._glGetUniformLocation(program, "uHasClipPlane");
            uniformClipPlane = GlStateManager._glGetUniformLocation(program, "uClipPlane");
            uniformHasClipPlane2 = GlStateManager._glGetUniformLocation(program, "uHasClipPlane2");
            uniformClipPlane2 = GlStateManager._glGetUniformLocation(program, "uClipPlane2");
            uniformGlassInterior = GlStateManager._glGetUniformLocation(program, "uGlassInterior");
            uniformCamWorld = GlStateManager._glGetUniformLocation(program, "uCamWorld");
            uniformAxialPathOffset = GlStateManager._glGetUniformLocation(program, "uAxialPathOffset");
            uniformTotalRange = GlStateManager._glGetUniformLocation(program, "uTotalRange");
            uniformApertureRadius = GlStateManager._glGetUniformLocation(program, "uApertureRadius");
            uniformNormOverride = GlStateManager._glGetUniformLocation(program, "uNormOverride");
            uniformAspectY = GlStateManager._glGetUniformLocation(program, "uAspectY");

            if (program <= 0) {
                throw new IllegalStateException("VolumetricBeamRenderer program creation failed");
            }
            if (uniformViewProj < 0 || uniformApex < 0 || uniformSideScaled < 0
                    || uniformSide2Scaled < 0 || uniformAxisScaled < 0
                    || uniformSceneDepth < 0 || uniformFullDepth < 0 || uniformVoxelTex < 0
                    || uniformHasVoxelGrid < 0 || uniformCamMinusVoxelMin < 0
                    || uniformVoxelSize < 0 || uniformTexelBase < 0
                    || uniformOccCutTex < 0 || uniformOccCol1Tex < 0
                    || uniformOccCol2Tex < 0 || uniformLaserBloomGain < 0 || uniformResolution < 0 || uniformReverseZ < 0
                    || uniformInvProj < 0 || uniformFogColor < 0 || uniformSoftDepth < 0
                    || startSurface < 0 || startDivider < 0 || endSurface < 0 || endDivider < 0
                    || uniformLaserStartRadius < 0 || uniformLaserCoreIntensity < 0 || uniformIntensity < 0 || uniformMaxOpacity < 0 || uniformProfile < 0 || uniformEdgeSharpness < 0
                    || uniformHasOcclusion < 0 || uniformAxis < 0 || uniformSide < 0
                    || uniformSide2 < 0 || uniformCosHalf < 0 || uniformTanHalf < 0
                    || uniformConeLen < 0 || uniformAxialStart < 0 || uniformAxialOrigin < 0
                    || uniformBrightness < 0 || uniformBaseColor < 0
                    || uniformTime < 0 || uniformWaterScatterBoost < 0 || uniformBeamUnderwater < 0
                    || uniformHasClipPlane < 0 || uniformClipPlane < 0
                    || uniformHasClipPlane2 < 0 || uniformClipPlane2 < 0
                    || uniformGlassInterior < 0 || uniformCamWorld < 0
                    || uniformAxialPathOffset < 0 || uniformTotalRange < 0
                    || uniformNormOverride < 0 || uniformAspectY < 0
                    || uniformSceneColor < 0 || uniformInvView < 0
                    || uniformSurfaceLightEnabled < 0 || uniformSurfaceLightIntensity < 0
                    || uniformWorldOriginCamRel < 0) {
                throw new IllegalStateException("VolumetricBeamRenderer shader uniform missing");
            }

            FloatBuffer cone = buildUnitCone();
            int coneFloats = cone.remaining();
            vao = GlStateManager._glGenVertexArrays();
            vbo = GlStateManager._glGenBuffers();
            if (vao <= 0 || vbo <= 0) {
                throw new IllegalStateException("VolumetricBeamRenderer VAO/VBO creation failed");
            }
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, cone, GL15.GL_STATIC_DRAW);
            GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false,
                    FLOATS_PER_VERTEX * Float.BYTES, 0L);
            GlStateManager._enableVertexAttribArray(0);
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);

            ensureOcclusionTextures(IrisAddonConfig.beamGridSize());

            initialized = true;
            LOGGER.info("VolumetricBeamRenderer: 通用体积光锥程序编译完成（program={}, vao={}, vbo={}, "
                            + "coneFloats={}, coneVertices={}, segments={}, occTex={}/{}/{} {}x{} RGBA32F GL_LINEAR）",
                    program, vao, vbo, coneFloats, CONE_VERTEX_COUNT, CONE_SEGMENTS,
                    occCutTexture, occCol1Texture, occCol2Texture, occlusionSize, occlusionSize);
            return true;
        } catch (Throwable throwable) {
            failed = true;
            LOGGER.error("VolumetricBeamRenderer: 初始化失败，Iris 光束停用", throwable);
            destroy();
            return false;
        }
    }

    /**
     * 单位圆锥：顶点 (0,0,0)，底面 z=1、半径 1；侧面 + 远端封盖。
     * 逆时针外法线（CCW），配合 {@code glCullFace(GL_FRONT)} 只画背面。
     */
    private static FloatBuffer buildUnitCone() {
        FloatBuffer buffer = BufferUtils.createFloatBuffer(CONE_VERTEX_COUNT * FLOATS_PER_VERTEX);
        float[] cos = new float[CONE_SEGMENTS];
        float[] sin = new float[CONE_SEGMENTS];
        for (int i = 0; i < CONE_SEGMENTS; i++) {
            double angle = Math.PI * 2.0 * i / CONE_SEGMENTS;
            cos[i] = (float) Math.cos(angle);
            sin[i] = (float) Math.sin(angle);
        }
        for (int i = 0; i < CONE_SEGMENTS; i++) {
            int j = (i + 1) % CONE_SEGMENTS;
            buffer.put(0.0F).put(0.0F).put(0.0F);
            buffer.put(cos[j]).put(sin[j]).put(1.0F);
            buffer.put(cos[i]).put(sin[i]).put(1.0F);
        }
        for (int i = 0; i < CONE_SEGMENTS; i++) {
            int j = (i + 1) % CONE_SEGMENTS;
            buffer.put(cos[i]).put(sin[i]).put(1.0F);
            buffer.put(cos[j]).put(sin[j]).put(1.0F);
            buffer.put(0.0F).put(0.0F).put(1.0F);
        }
        buffer.flip();
        return buffer;
    }

    /** 三张独立 G×G RGBA32F 遮挡纹理；尺寸变化（beam.gridSize 热重载）时重建。 */
    private void ensureOcclusionTextures(int size) {
        if (size <= 0) {
            size = IrisAddonConfig.DEFAULT_GRID_SIZE;
        }
        if (occlusionSize == size
                && occCutTexture > 0 && occCol1Texture > 0 && occCol2Texture > 0) {
            return;
        }
        destroyOcclusionTextures();
        occCutTexture = createOcclusionTexture("mcoo_beam_occ_cut", size);
        occCol1Texture = createOcclusionTexture("mcoo_beam_occ_col1", size);
        occCol2Texture = createOcclusionTexture("mcoo_beam_occ_col2", size);
        occlusionSize = size;
        LOGGER.info("光束遮挡纹理已分配：3 张独立 {}×{} RGBA32F（GL_LINEAR / GL_CLAMP_TO_EDGE）", size, size);
    }

    private int createOcclusionTexture(String label, int size) {
        int texture = GlStateManager._genTexture();
        if (texture <= 0) {
            throw new IllegalStateException(label + " glGenTextures returned 0");
        }
        // Bypass GlStateManager's binding cache: bind 0 first, then the real texture.
        GlStateManager._activeTexture(GL13.GL_TEXTURE1);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        if (prevPbo != 0) {
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        }
        try {
            resetUnpackState();
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA32F, size, size,
                    0, GL11.GL_RGBA, GL11.GL_FLOAT, (FloatBuffer) null);
        } finally {
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            if (prevPbo != 0) {
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
            }
        }
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        return texture;
    }

    private void destroyOcclusionTextures() {
        occCutTexture = deleteTexture(occCutTexture);
        occCol1Texture = deleteTexture(occCol1Texture);
        occCol2Texture = deleteTexture(occCol2Texture);
        occlusionSize = -1;
    }

    private static int deleteTexture(int texture) {
        if (texture > 0) {
            try {
                GlStateManager._deleteTexture(texture);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
        }
        return -1;
    }

    /** 共享 3D 体素网格（供 Bloom EmissionMask 共用，区分玻璃/水与半透明玩家实体）。 */
    public GpuVoxelGrid voxelGrid() {
        return voxelGrid;
    }

    /** 每帧在主渲染前按需更新一次 3D 环绕体素滑窗。 */
    public void syncVoxelGrid(Minecraft minecraft) {
        voxelGrid.sync(minecraft);
    }

    /** 在 final pass 之后绘制本帧全部光束。无候选时立即返回（零 GPU 开销）。 */
    public void render(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets) {
        List<VolumetricBeam> candidates = VolumetricBeamCollector.candidates();
        if (candidates.isEmpty() || pipeline == null || renderTargets == null) {
            return;
        }
        try {
            renderCandidates(pipeline, renderTargets, candidates);
        } finally {
            VolumetricBeamCollector.clear();
        }
    }

    void renderCandidates(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets,
                          List<VolumetricBeam> candidates) {
        var editor = EditorOptics.collect();
        var editorLights = editor.lights();
        if (candidates.isEmpty() && editorLights.isEmpty()) return;
        if (!editorLights.isEmpty() && !FrameContext.needsVoxelGrid()) {
            voxelGrid.sync(Minecraft.getInstance());
        }
        if (!IrisAddonConfig.beamEnabled()) {
            return;
        }
        if (!ensureInitialized()) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.gameRenderer == null) {
            return;
        }
        RenderTarget mainTarget = minecraft.gameRenderer.mainRenderTarget();
        Camera camera = minecraft.gameRenderer.mainCamera();
        if (mainTarget == null || camera == null) {
            return;
        }
        int width = mainTarget.width;
        int height = mainTarget.height;
        if (width <= 0 || height <= 0) {
            return;
        }
        RenderTargets targets = IrisPipelineAccess.renderTargets(pipeline);
        if (targets == null) {
            return;
        }
        GpuTexture depthTexture = selectDepthTexture(targets);
        if (!(depthTexture instanceof GlTexture glDepth) || glDepth.glId() <= 0) {
            logDepthUnavailable("深度纹理不可用: " + IrisPipelineAccess.describeTexture(depthTexture));
            return;
        }
        int depthId = glDepth.glId();
        GpuTexture fullDepthTexture = targets.getDepthTexture();
        int fullDepthId = (fullDepthTexture instanceof GlTexture glFull && !fullDepthTexture.isClosed() && glFull.glId() > 0)
                ? glFull.glId() : depthId;
        String depthSource = depthTexture == targets.getDepthTextureNoTranslucents()
                ? "depthtex1(noTranslucents)" : "depthtex0(scene)";
        if ("depthtex0(scene)".equals(depthSource) && !loggedDepthFallback) {
            loggedDepthFallback = true;
            LOGGER.warn("VolumetricBeamRenderer: depthtex1 不可用，遮挡采样退回 depthtex0");
        }

        Matrix4fc projection = IrisPipelineAccess.projection();
        boolean reverseZ = IrisPipelineAccess.reverseZ(pipeline);
        if (projection == null || !finite(projection)) {
            projection = fallbackProjection(camera, width, height);
            reverseZ = false;
            if (!loggedFallbackProjection) {
                loggedFallbackProjection = true;
                LOGGER.warn("VolumetricBeamRenderer: Iris 捕获投影矩阵不可用，改用 Camera FOV 标准 Z 投影");
            }
        }
        Matrix4f inverseProjection;
        try {
            inverseProjection = new Matrix4f(projection).invert();
        } catch (Throwable throwable) {
            LOGGER.warn("VolumetricBeamRenderer: 投影矩阵不可逆", throwable);
            return;
        }
        Matrix4f viewMatrix = IrisPipelineAccess.viewMatrix(camera);
        Matrix4f invView;
        try {
            invView = new Matrix4f(viewMatrix).invert();
        } catch (Throwable throwable) {
            viewMatrix = camera.getViewRotationMatrix(new Matrix4f());
            invView = new Matrix4f(viewMatrix).invert();
        }
        Matrix4f viewProjection = new Matrix4f(projection).mul(viewMatrix);
        float farPlane = farPlane(inverseProjection, IrisPipelineAccess.projectionReverseZ(projection));

        Vec3 eye = camera.position();
        readFogColor(minecraft.level, fogColor);

        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        GlFramebuffer screenTarget = renderTargets.screenFramebuffer();
        if (screenTarget == null) {
            return;
        }
        boolean laserBloom = IrisAddonConfig.bloomLaserHaloEnabled()
                && candidates.stream().anyMatch(b -> b != null && b.isLaser())
                && renderTargets.ensureBloomTargets(width, height, IrisAddonConfig.bloomResolutionScale());
        if (editor.grid() != null && !emitterVisibility.ready()) editorLights = java.util.List.of();
        boolean editorBloom = !editorLights.isEmpty() && IrisAddonConfig.bloomEnabled()
                && IrisAddonConfig.bloomStrength() > 0 && editorLights.stream().anyMatch(e -> e.volume() > 0)
                && renderTargets.ensureBloomTargets(width, height, IrisAddonConfig.bloomResolutionScale());
        int drawnBeams = 0;
        int mirror = 0;
        int tileCount = 0;
        int previousTileTexture = -1;
        try {
            ensureOcclusionTextures(IrisAddonConfig.beamGridSize());
            boolean entityDepthAuthoritative = false;
            if (IrisAddonConfig.beamEntityOcclusionEnabled()) {
                entityShadowPass.beginFrame(minecraft, minecraft.level, BeamEntityOccluder.currentPartialTick());
                if (depthId != fullDepthId && depthTexture.getWidth(0) == width && depthTexture.getHeight(0) == height) {
                    depthId = entityShadowPass.mergeSceneDepth(minecraft.level, camera, eye, viewProjection,
                            depthId, width, height, reverseZ);
                    entityDepthAuthoritative = entityShadowPass.hasAuthoritativeSceneDepth();
                }
            }
            // Screen blending is associative. Accumulate the light layer over black
            // in FP16 so coincident cones cannot round to the same 8-bit step per lamp.
            GlFramebuffer beamTarget = candidates.size() + editorLights.size() > 1 ? renderTargets.beamFramebuffer() : screenTarget;
            IrisPipelineAccess.forceBindFramebuffer(screenTarget);
            GlStateManager._viewport(0, 0, width, height);
            GlStateManager._disableScissorTest();

            // Iris opaque depth -> unit 0
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(depthId);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL30.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);

            // Occlusion textures -> units 1..3 (three separate textures, never rows).
            bindTextureUnit(GL13.GL_TEXTURE1, occCutTexture);
            bindTextureUnit(GL13.GL_TEXTURE2, occCol1Texture);
            bindTextureUnit(GL13.GL_TEXTURE3, occCol2Texture);

            // Full depth (depthtex0, includes translucent players) -> unit 6
            GlStateManager._activeTexture(GL13.GL_TEXTURE6);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(fullDepthId);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL30.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);

            // 3D voxel grid -> unit 5 (for distinguishing glass/water vs translucent players)
            boolean voxelReady = voxelGrid.isReady();
            if (voxelReady) {
                GlStateManager._activeTexture(GL13.GL_TEXTURE5);
                GL11.glBindTexture(GL12.GL_TEXTURE_3D, voxelGrid.textureId());
            }
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);

            // Round 2A: copy the finished scene colour once, before any beam writes to
            // mainRenderTarget, so the deferred spot light can read the real block
            // texture without ever reading and writing the same target.
            boolean sceneCopied = false;
            if (IrisAddonConfig.beamSurfaceLightEnabled()) {
                sceneCopied = renderTargets.ensureSceneColorCopy(width, height)
                        && renderTargets.copySceneColor(width, height);
            }

            mirror = mirrorTexture(pipeline, targets, width, height);
            if (mirror > 0) bindTextureUnit(GL13.GL_TEXTURE9, mirror);
            if (mirror > 0 && candidates.size() >= 6 && !HdrLightCapture.active()) {
                GlStateManager._activeTexture(GL13.GL_TEXTURE10);
                previousTileTexture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
                tileCount = mirrorTiles.prepare(width, height, vao);
                GlStateManager._viewport(0, 0, width, height);
            }
            IrisPipelineAccess.forceBindFramebuffer(beamTarget);
            if (beamTarget != screenTarget) {
                GlStateManager._colorMask(0, 0xF);
                GL30.glClearBufferfv(GL11.GL_COLOR, 0, CLEAR_BEAMS);
            }
            beginBeamState();
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glUseProgram(program);
            matrixBuffer.clear();
            viewProjection.get(matrixBuffer);
            GL20.glUniform4f(uniformEmitter,0,0,0,0);
            GL20.glUniformMatrix4fv(uniformViewProj, false, matrixBuffer);
            matrixBuffer.clear();
            inverseProjection.get(matrixBuffer);
            GL20.glUniformMatrix4fv(uniformInvProj, false, matrixBuffer);
            matrixBuffer.clear();
            invView.get(matrixBuffer);
            GL20.glUniformMatrix4fv(uniformInvView, false, matrixBuffer);
            GL20.glUniform1i(uniformSceneDepth, 0);
            GL20.glUniform1i(uniformFullDepth, 6);
            if (uniformPromoteFullDepth >= 0) {
                GL20.glUniform1i(uniformPromoteFullDepth, entityDepthAuthoritative ? 0 : 1);
            }
            GL20.glUniform1i(uniformMirrorPass, 0);
            GL20.glUniform1i(uniformMirrorData, 9);
            GL20.glUniform1i(uniformMirrorTiles, 10);
            GL20.glUniform1i(uniformVoxelTex, 5);
            GL20.glUniform1i(uniformHasVoxelGrid, voxelReady ? 1 : 0);
            if (voxelReady) {
                GL20.glUniform3f(uniformCamMinusVoxelMin,
                        (float) (eye.x - voxelGrid.minBlockX()),
                        (float) (eye.y - voxelGrid.minBlockY()),
                        (float) (eye.z - voxelGrid.minBlockZ()));
                GL20.glUniform3i(uniformVoxelSize,
                        voxelGrid.maxBlockX() - voxelGrid.minBlockX() + 1,
                        voxelGrid.maxBlockY() - voxelGrid.minBlockY() + 1,
                        voxelGrid.maxBlockZ() - voxelGrid.minBlockZ() + 1);
                GL20.glUniform3i(uniformTexelBase,
                        voxelGrid.texelBaseX(), voxelGrid.texelBaseY(), voxelGrid.texelBaseZ());
            }
            GL20.glUniform1i(uniformOccCutTex, 1);
            GL20.glUniform1i(uniformOccCol1Tex, 2);
            GL20.glUniform1i(uniformOccCol2Tex, 3);
            GL20.glUniform1i(uniformSceneColor, 4);
            GL20.glUniform1i(uniformSurfaceLightEnabled, sceneCopied ? 1 : 0);
            GL20.glUniform1f(uniformSurfaceLightIntensity, IrisAddonConfig.beamSurfaceLightIntensity());
            GL20.glUniform2f(uniformResolution, (float) width, (float) height);
            GL20.glUniform1i(uniformReverseZ, reverseZ ? 1 : 0);
            GL20.glUniform3f(uniformFogColor, fogColor.x, fogColor.y, fogColor.z);
            GL20.glUniform1f(uniformSoftDepth, SOFT_DEPTH);
            GL20.glUniform1f(uniformLaserCoreIntensity, IrisAddonConfig.laserCoreIntensity());
            GL20.glUniform1f(uniformIntensity, BeamProfile.intensity());
            GL20.glUniform1f(uniformMaxOpacity, IrisAddonConfig.beamMaxOpacity());
            GL20.glUniform1f(uniformEdgeSharpness, IrisAddonConfig.beamEdgeSharpness());
            GL20.glUniform1f(uniformTime,
                    EditorOptics.time(TIME_ORIGIN_NANOS));
            GL20.glUniform1f(uniformWaterScatterBoost, IrisAddonConfig.beamWaterScatterBoost());
            GL20.glUniform3f(uniformCamWorld,
                    (float) (eye.x - Math.floor(eye.x / 4096.0) * 4096.0),
                    (float) (eye.y - Math.floor(eye.y / 4096.0) * 4096.0),
                    (float) (eye.z - Math.floor(eye.z / 4096.0) * 4096.0));

            boolean gpuMode = IrisAddonConfig.beamOcclusionGpu() && voxelGrid.isReady();
            // Entity shadow capture may re-enter renderer callbacks. Freeze the batch
            // for both passes so nested submissions cannot invalidate iteration.
            batch.clear();
            laserOptics.beginFrame();
            LabMaterials.beginFrame();
            boolean traceLasers = IrisAddonConfig.laserRefraction() || IrisAddonConfig.laserReflection();
            laserSources.clear();
            for (VolumetricBeam source : candidates) {
                if (source != null && source.isLaser() && traceLasers) laserSources.add(source);
                else batch.add(source);
            }
            // Keep parallel paths out of the cone tracer's sampling budget.
            int primaryCount = batch.size();
            for (VolumetricBeam source : laserSources) {
                int first = batch.size();
                try {
                    laserOptics.trace(source, minecraft.level, voxelGrid, entityShadowPass, batch);
                } catch (RuntimeException failure) {
                    batch.subList(first, batch.size()).clear();
                    batch.add(source);
                    long now = System.nanoTime();
                    if (lastOpticalError == 0 || now - lastOpticalError > 5_000_000_000L) {
                        lastOpticalError = now;
                        LOGGER.warn("激光追踪失败，回退到直线遮挡", failure);
                    }
                }
            }
            int drawCount = batch.size();
            for (int i = 0; i < drawCount; i++) {
                VolumetricBeam beam = batch.get(i);
                if (beam == null) {
                    continue;
                }
                boolean gpuBaked = false;
                if (gpuMode && laserOptics.shaft(beam) == null && voxelGrid.coversForBake(beam.originX(), beam.originY(), beam.originZ())) {
                    int entityShadowStatus = EntityModelShadowPass.SHADOW_NONE;
                    if (IrisAddonConfig.beamEntityOcclusionEnabled()) {
                        entityShadowStatus = entityShadowPass.bakeForBeam(beam, minecraft.level);
                    }
                    int entityShadowTexture = entityShadowStatus == EntityModelShadowPass.SHADOW_TEXTURE
                            ? entityShadowPass.textureId() : 0;
                    boolean allowEntityBoxFallback =
                            entityShadowStatus == EntityModelShadowPass.SHADOW_FAILED;
                    gpuBaked = gpuOcclusion.bake(beam, voxelGrid, entityShadowTexture,
                            allowEntityBoxFallback);
                    // The bake pass rebinds FBO / program / VAO and disables cull, blend
                    // and depth: restore everything the cone draw relies on (also after a
                    // failed bake, which may have touched GL state already).
                    IrisPipelineAccess.forceBindFramebuffer(beamTarget);
                    GlStateManager._viewport(0, 0, width, height);
                    GlStateManager._glUseProgram(program);
                    GlStateManager._glBindVertexArray(vao);
                    beginBeamState();
                    if (gpuBaked) {
                        bindTextureUnit(GL13.GL_TEXTURE1, gpuOcclusion.cutTexture());
                        bindTextureUnit(GL13.GL_TEXTURE2, gpuOcclusion.color1Texture());
                        bindTextureUnit(GL13.GL_TEXTURE3, gpuOcclusion.color2Texture());
                    }
                    if (voxelReady) {
                        GlStateManager._activeTexture(GL13.GL_TEXTURE5);
                        GL11.glBindTexture(GL12.GL_TEXTURE_3D, voxelGrid.textureId());
                        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
                    }
                }
                if (drawBeam(beam, eye, farPlane, gpuBaked, null)) {
                    drawnBeams++;
                    if (laserBloom && beam.isLaser()) {
                        seedBeamBloom(renderTargets, beamTarget, width, height, LASER_VERTICES,
                                LASER_BLOOM_GAIN * IrisAddonConfig.bloomStrength() * IrisAddonConfig.laserHaloStrength());
                    }
                    if (mirror > 0) {
                        GL20.glUniform1i(uniformMirrorPass, tileCount > 0 ? 2 : 1);
                        try {
                            if (tileCount > 0) {
                                GL31.glDrawArraysInstanced(GL11.GL_TRIANGLE_STRIP, 0, 4, tileCount);
                            } else {
                                GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);
                                HdrLightCapture.replay(uniformHdrCapture, 3);
                            }
                        } finally {
                            GL20.glUniform1i(uniformMirrorPass, 0);
                        }
                    }
                }
            }
            // No secondary probe, material lookup or trace may interrupt primary draws.
            dynamicOptics.beginFrame(primaryCount + editorLights.size());
            dynamicOptics.mapStats = gpuOcclusion;

            if (IrisAddonConfig.beamRefractionEnabled() || IrisAddonConfig.reflection()) {
                // Submission order can change with camera orientation. At saturation
                // a stationary light must not randomly lose its share to a different lamp.
                if (primaryCount > 1) batch.subList(0, primaryCount).sort(SECONDARY_ORDER);
                for (int i = 0; i < primaryCount && !dynamicOptics.segmentBudgetFull(); i++) {
                    VolumetricBeam beam = batch.get(i);
                    if (beam == null || beam.isLaser()) continue;
                    try {
                        dynamicOptics.traceSecondary(beam, minecraft.level, voxelGrid, entityShadowPass, eye);
                    } catch (RuntimeException failure) {
                        long now = System.nanoTime();
                        if (lastOpticalError == 0 || now - lastOpticalError > 5_000_000_000L) {
                            lastOpticalError = now;
                            LOGGER.warn("跳过异常灯具的次级光线，保留入射光", failure);
                        }
                    }
                }
            }
            // All direct emitter shapes pass through the same Clair program,
            // including the same scene copy, volume, surface, HDR and bloom taps.
            for (var light : editorLights) {
                boolean transmitted = false;
                if (light.secondary() && !dynamicOptics.segmentBudgetFull() && voxelReady) {
                    try {
                        light = light.checkGlass(minecraft.level, voxelGrid);
                        transmitted = dynamicOptics.traceEditor(light, minecraft.level, voxelGrid, entityShadowPass, eye);
                    } catch (RuntimeException failure) {
                        LOGGER.warn("回放灯次级光路失败，保留直射光", failure);
                    }
                }
                GlStateManager._glUseProgram(program);
                GlStateManager._glBindVertexArray(vao);
                boolean shadow = editor.grid() != null && light.shadow() > 0;
                boolean clip = transmitted && light.refract();
                if (shadow) {
                    int atlas = emitterVisibility.bake(editor.grid(), light, width, height, clip);
                    bindTextureUnit(GL13.GL_TEXTURE1, atlas);
                }
                GL20.glUniform4f(uniformEmitter,light.kind().ordinal()+1,light.width()*.5f,light.height()*.5f,light.waterDrop());
                GL20.glUniform4f(uniformPhotometry,light.volume(),light.shadow(),light.softness(),light.samples());
                GL20.glUniform1i(uniformBoundary,clip ? 1 : 0);
                if (!drawBeam(light.beam(),eye,farPlane,shadow,light)) continue;
                drawnBeams++;
                if (editorBloom && light.volume() > 0)
                    seedBeamBloom(renderTargets,beamTarget,width,height,3,.15f * IrisAddonConfig.bloomStrength());
                if (mirror > 0 && light.reflection() > 0) {
                    GL20.glUniform1i(uniformMirrorPass,1);
                    try {
                        GlStateManager._drawArrays(GL11.GL_TRIANGLES,0,3);
                        HdrLightCapture.replay(uniformHdrCapture,3);
                    } finally { GL20.glUniform1i(uniformMirrorPass,0); }
                }
            }
            if (dynamicOptics.hasGeometry()) {
                // Secondary rays share the same light layer as the primary cones.
                dynamicOptics.renderAndComposite(width, height, depthId,
                        entityDepthAuthoritative ? depthId : fullDepthId,
                        sceneCopied ? renderTargets.sceneColorCopyTexture() : 0,
                        viewProjection, inverseProjection, invView, reverseZ,
                        voxelGrid, eye, fogColor, beamTarget, sceneCopied);
            }
            if (beamTarget != screenTarget) {
                IrisPipelineAccess.forceBindFramebuffer(screenTarget);
                beginBeamState();
                GlStateManager._disableCull();
                GlStateManager._glBindVertexArray(vao);
                GlStateManager._glUseProgram(resolveProgram);
                bindTextureUnit(GL13.GL_TEXTURE0, renderTargets.beamColorTexture());
                GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);
            }

            if (!editorLights.isEmpty()) EditorOptics.submitted();
            if (!loggedFirstDraw && drawnBeams > 0) {
                loggedFirstDraw = true;
                LOGGER.info("Iris 通用体积光锥 Pass 已激活：candidates={} drawnBeams={} intervals={} "
                                + "target=mainRenderTarget({}x{}) depthSource={} reverseZ={} farPlane={} "
                                + "occlusionMode={} grid={} surfaceLight={} intensity={} edgeSharpness={} maxOpacity={}",
                        candidates.size() + editorLights.size(), drawnBeams, INTERVALS, width, height, depthSource, reverseZ,
                        farPlane, gpuMode ? "gpu(3d-voxel-dda)" : "cpu(2d-disk)",
                        gpuMode ? gpuOcclusion.gridSize() : occlusionSize,
                        sceneCopied, IrisAddonConfig.beamIntensity(),
                        IrisAddonConfig.beamEdgeSharpness(), IrisAddonConfig.beamMaxOpacity());
            }
        } catch (Throwable throwable) {
            EditorOptics.clear();
            HdrLightCapture.invalidate();
            LOGGER.error("Iris 光束 Pass 绘制失败（已捕获，不影响 HUD/GUI）", throwable);
        } finally {
            voxelGrid.clearTraceSections();
            batch.clear();
            if (previousTileTexture >= 0) bindTextureUnit(GL13.GL_TEXTURE10, previousTileTexture);
            if (mirror > 0) {
                GlStateManager._activeTexture(GL13.GL_TEXTURE9);
                GlStateManager._bindTexture(0);
            }
            endBeamState();
            GlStateManager._activeTexture(GL13.GL_TEXTURE6);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE5);
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
        }
    }

    // Complementary stores world normals and the square root of the reflection weight in colortex4.
    private static int mirrorTexture(IrisRenderingPipeline pipeline, RenderTargets targets, int w, int h) {
        if (!IrisAddonConfig.beamMirror() || !IrisAddonConfig.pbr() || targets.getRenderTargetCount() <= 4) return 0;
        String pack = IrisPipelineAccess.packName().toLowerCase(java.util.Locale.ROOT);
        if (!pack.contains("complementary") && !pack.contains("euphoria")) return 0;
        var data = targets.get(4);
        if (data == null || data.getWidth() != w || data.getHeight() != h
                || !"RGBA8_SNORM".equals(data.getInternalFormat().toString())) return 0;
        return pipeline.getFlippedAfterTranslucent().contains(4) ? data.getAltTexture() : data.getMainTexture();
    }

    private static void bindTextureUnit(int unit, int texture) {
        GlStateManager._activeTexture(unit);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
    }

    // Replay while this emitter's shadow maps and depth textures are bound.
    private void seedBeamBloom(IrisRenderTargets targets, GlFramebuffer beamTarget, int width, int height, int vertices, float gain) {
        int w = targets.emissionMaskWidth(), h = targets.emissionMaskHeight();
        try {
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, targets.emissionMaskFbo());
            GlStateManager._viewport(0, 0, w, h);
            if (!targets.laserMaskReady) {
                GlStateManager._colorMask(0, 0xF);
                GL30.glClearBufferfv(GL11.GL_COLOR, 0, CLEAR_BEAMS);
                GlStateManager._colorMask(0, 0x7);
            }
            GL20.glUniform2f(uniformResolution, w, h);
            GL20.glUniform1f(uniformLaserBloomGain, gain);
            GlStateManager._blendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE, GL11.GL_ZERO, GL11.GL_ONE);
            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, vertices);
            targets.laserMaskReady = true;
        } finally {
            GL20.glUniform1f(uniformLaserBloomGain, 0f);
            GL20.glUniform2f(uniformResolution, width, height);
            IrisPipelineAccess.forceBindFramebuffer(beamTarget);
            GlStateManager._viewport(0, 0, width, height);
            beginBeamState();
        }
    }

    private static void uploadJoint(LaserOptics.Joint joint, Vec3 eye, int surface, int divider) {
        if (joint == null) {
            GL20.glUniform4f(surface, 0, 0, 0, 0);
            return;
        }
        Vec3 offset = eye.subtract(joint.point());
        uploadPlane(surface, joint.inward(), offset);
        uploadPlane(divider, joint.tangent(), offset);
    }

    private static void uploadPlane(int uniform, Vec3 normal, Vec3 offset) {
        GL20.glUniform4f(uniform, (float)normal.x, (float)normal.y, (float)normal.z, (float)normal.dot(offset));
    }

    /** Draw a fixture mesh or an analytic editor emitter with the current shadow map. */
    private boolean drawBeam(VolumetricBeam beam, Vec3 eye, float farPlane, boolean gpuOcclusionBound, EditorOptics.Emitter light) {
        float brightness = beam.brightness();
        if (!(brightness > 0.0F) || Float.isNaN(brightness)) {
            return false;
        }
        Vector3f axis = new Vector3f(beam.axis()).normalize();
        Vector3f[] basis = beam.basis();
        Vector3f side = basis[0];
        Vector3f side2 = basis[1];
        float aspectY = Math.max(0.25F, beam.aspectY());

        float tanHalf = beam.tanHalf();
        if (!Float.isFinite(tanHalf) || (tanHalf <= 0.0F && !beam.isLaser())) {
            return false;
        }
        float cosHalf = (float) (1.0 / Math.sqrt(1.0 + (double) tanHalf * tanHalf));
        float coneLen = beam.coneLength();
        float renderLength = Math.min(coneLen, farPlane * FAR_PLANE_MARGIN);
        renderLength = Math.max(renderLength, MIN_RENDER_LENGTH);

        Vector3f apex = new Vector3f(
                (float) (beam.originX() - eye.x),
                (float) (beam.originY() - eye.y),
                (float) (beam.originZ() - eye.z))
                .fma(beam.startOffset(), axis);
        Vector3f originCamRel = new Vector3f(apex).fma(-beam.startOffset(), axis);

        float radiusScale = beam.isLaser() ? beam.apertureRadius() : tanHalf * renderLength;
        Vector3f sideScaled = new Vector3f(side).mul(radiusScale);
        Vector3f side2Scaled = new Vector3f(side2).mul(radiusScale * aspectY);
        Vector3f axisScaled = new Vector3f(axis).mul(renderLength);

        GL20.glUniform3f(uniformApex, apex.x, apex.y, apex.z);
        GL20.glUniform3f(uniformSideScaled, sideScaled.x, sideScaled.y, sideScaled.z);
        GL20.glUniform3f(uniformSide2Scaled, side2Scaled.x, side2Scaled.y, side2Scaled.z);
        GL20.glUniform3f(uniformAxisScaled, axisScaled.x, axisScaled.y, axisScaled.z);

        GL20.glUniform3f(uniformAxis, axis.x, axis.y, axis.z);
        GL20.glUniform3f(uniformSide, side.x, side.y, side.z);
        GL20.glUniform3f(uniformSide2, side2.x, side2.y, side2.z);
        GL20.glUniform1f(uniformCosHalf, cosHalf);
        GL20.glUniform1f(uniformTanHalf, tanHalf);
        GL20.glUniform1f(uniformConeLen, coneLen);
        float axialOrigin = Math.max(0.0F, -beam.startOffset());
        float axialStart = axialOrigin;
        if (beam.clipPlane() != null) {
            // A tilted water/glass interface plane cuts the cone mouth obliquely: the
            // upstream half of the elliptical mouth lies behind the perpendicular mouth
            // plane (axial < -startOffset). Extend the geometry bound back toward the
            // apex so the analytic clip plane - not the axial slab - shapes the mouth.
            float mouthR = axialOrigin * tanHalf * Math.max(aspectY, 1.0F);
            axialStart = Math.max(0.0F, axialOrigin - mouthR * 3.5F - 0.5F);
        }
        GL20.glUniform1f(uniformAxialStart, axialStart);
        GL20.glUniform1f(uniformAxialOrigin, axialOrigin);
        GL20.glUniform1f(uniformBrightness, brightness);
        GL20.glUniform3f(uniformBaseColor, beam.baseR(), beam.baseG(), beam.baseB());
        GL20.glUniform3f(uniformWorldOriginCamRel,
                originCamRel.x, originCamRel.y, originCamRel.z);
        GL20.glUniform1f(uniformAxialPathOffset, beam.axialPathOffset());
        GL20.glUniform1f(uniformTotalRange, Math.max(1.0F, beam.totalRange()));
        GL20.glUniform1f(uniformNormOverride, beam.normOverride());
        LaserOptics.Shaft shaft = laserOptics.shaft(beam);
        GL20.glUniform1f(uniformLaserStartRadius, shaft == null ? 0f : shaft.radius);
        if (shaft != null) {
            uploadJoint(shaft.start, eye, startSurface, startDivider);
            uploadJoint(shaft.end, eye, endSurface, endDivider);
        }
        BeamProfile profile = BeamProfile.forLight(beam, light);
        GL20.glUniform4f(uniformProfile, profile.inner(), profile.focus(), profile.gain(), profile.head());
        GL20.glUniform1f(uniformApertureRadius, beam.apertureRadius());
        GL20.glUniform1f(uniformAspectY, aspectY);
        GL20.glUniform1i(uniformBeamUnderwater, beam.underwater() ? 1 : 0);
        Vector4f clip = beam.clipPlane();
        if (clip != null) {
            float clipW = (float) (clip.x * eye.x + clip.y * eye.y + clip.z * eye.z + clip.w);
            GL20.glUniform1i(uniformHasClipPlane, 1);
            GL20.glUniform4f(uniformClipPlane, clip.x, clip.y, clip.z, clipW);
        } else {
            GL20.glUniform1i(uniformHasClipPlane, 0);
            GL20.glUniform4f(uniformClipPlane, 0.0f, 0.0f, 0.0f, 0.0f);
        }
        Vector4f clip2 = beam.clipPlane2();
        if (clip2 != null) {
            float clipW2 = (float) (clip2.x * eye.x + clip2.y * eye.y + clip2.z * eye.z + clip2.w);
            GL20.glUniform1i(uniformHasClipPlane2, 1);
            GL20.glUniform4f(uniformClipPlane2, clip2.x, clip2.y, clip2.z, clipW2);
        } else {
            GL20.glUniform1i(uniformHasClipPlane2, 0);
            GL20.glUniform4f(uniformClipPlane2, 0.0f, 0.0f, 0.0f, 0.0f);
        }
        GL20.glUniform1i(uniformGlassInterior, beam.glassInterior() ? 1 : 0);

        if (gpuOcclusionBound) {
            // The caller baked + bound this beam's GPU DDA occlusion map already.
            GL20.glUniform1i(uniformHasOcclusion, 1);
        } else {
            ConeOcclusion2D.Grid grid = beam.occlusion();
            if (grid != null && grid.size() == occlusionSize) {
                GL20.glUniform1i(uniformHasOcclusion, 1);
                uploadOcclusion(grid);
            } else {
                GL20.glUniform1i(uniformHasOcclusion, 0);
            }
        }

        int vertices = light != null ? 3 : beam.isLaser() ? LASER_VERTICES : CONE_VERTEX_COUNT;
        GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, vertices);
        HdrLightCapture.replay(uniformHdrCapture, vertices);
        return true;
    }

    private FloatBuffer occUploadBuffer = BufferUtils.createFloatBuffer(0);

    private static void resetUnpackState() {
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
        GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
        GL12.glPixelStorei(GL12.GL_UNPACK_IMAGE_HEIGHT, 0);
        GL12.glPixelStorei(GL12.GL_UNPACK_SKIP_IMAGES, 0);
    }

    /** 把一盏灯的 2D 圆盘数据写进三张独立纹理（每帧每灯 3 次 glTexSubImage2D）。 */
    private void uploadOcclusion(ConeOcclusion2D.Grid grid) {
        int size = grid.size();
        int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        if (prevPbo != 0) {
            // ImmediatelyFast / Sodium / MC 26.2 可能残留已绑定的 PBO，不解绑直接传客户端指针会在驱动内崩溃！
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        }
        try {
            resetUnpackState();
            uploadTextureUnit(GL13.GL_TEXTURE1, occCutTexture, grid.cutCross(), size);
            uploadTextureUnit(GL13.GL_TEXTURE2, occCol1Texture, grid.color1(), size);
            uploadTextureUnit(GL13.GL_TEXTURE3, occCol2Texture, grid.color2(), size);
        } finally {
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            if (prevPbo != 0) {
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
            }
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        }
    }

    private void uploadTextureUnit(int unit, int texture, float[] data, int size) {
        int expected = size * size * 4;
        if (data == null || data.length < expected || texture <= 0) {
            return;
        }
        if (occUploadBuffer.capacity() < expected) {
            occUploadBuffer = BufferUtils.createFloatBuffer(expected);
        }
        occUploadBuffer.clear();
        occUploadBuffer.put(data, 0, expected);
        occUploadBuffer.flip();
        GlStateManager._activeTexture(unit);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, size, size,
                GL11.GL_RGBA, GL11.GL_FLOAT, occUploadBuffer);
    }

    private GpuTexture selectDepthTexture(RenderTargets targets) {
        GpuTexture noTranslucents = targets.getDepthTextureNoTranslucents();
        if (noTranslucents != null && !noTranslucents.isClosed()) {
            return noTranslucents;
        }
        return targets.getDepthTexture();
    }

    private void readFogColor(ClientLevel level, Vector3f out) {
        out.set(0.02F, 0.03F, 0.05F);
        if (level == null) {
            return;
        }
        try {
            Integer fog = level.environmentAttributes().getDimensionValue(EnvironmentAttributes.FOG_COLOR);
            Integer sky = level.environmentAttributes().getDimensionValue(EnvironmentAttributes.SKY_COLOR);
            if (fog != null) {
                out.set(((fog >> 16) & 0xFF) / 255.0F, ((fog >> 8) & 0xFF) / 255.0F, (fog & 0xFF) / 255.0F);
            }
            if (sky != null) {
                Vector3f skyColor = new Vector3f(((sky >> 16) & 0xFF) / 255.0F,
                        ((sky >> 8) & 0xFF) / 255.0F, (sky & 0xFF) / 255.0F);
                out.lerp(skyColor, 0.25F);
            }
            float skyDarken = level.getSkyDarken();
            float dark = 1.0F - Math.min(1.0F, skyDarken / 15.0F) * 0.45F;
            out.mul(dark);
        } catch (Throwable ignored) {
            // Dimension without those attributes / API drift: keep the safe colour.
        }
    }

    private void logDepthUnavailable(String reason) {
        if (loggedDepthUnavailable) {
            return;
        }
        loggedDepthUnavailable = true;
        LOGGER.warn("VolumetricBeamRenderer: 无法取得深度纹理，跳过光束绘制：{}", reason);
    }

    /** 从逆投影反推远平面距离（标准 Z 取 NDC +1，Reverse-Z 取 NDC -1）。 */
    private static float farPlane(Matrix4f inverseProjection, boolean reverseZ) {
        try {
            Vector4f far = new Vector4f(0.0F, 0.0F, reverseZ ? -1.0F : 1.0F, 1.0F);
            inverseProjection.transform(far);
            if (Math.abs(far.w) > 1.0e-6F) {
                float distance = Math.abs(far.z / far.w);
                if (Float.isFinite(distance) && distance > 1.0F && distance < 1.0e6F) {
                    return distance;
                }
            }
        } catch (Throwable ignored) {
            // Fall through to the safe value.
        }
        return 2048.0F;
    }

    static int compileShader(int type, String label, String source) {
        int shader = GlStateManager.glCreateShader(type);
        GlStateManager.glShaderSource(shader, source);
        GlStateManager.glCompileShader(shader);
        if (GlStateManager.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) == 0) {
            String log = GlStateManager.glGetShaderInfoLog(shader, 8192);
            GlStateManager.glDeleteShader(shader);
            throw new IllegalStateException(label + " compile failed: " + log);
        }
        return shader;
    }

    static int linkProgram(String label, int vertexShader, int fragmentShader) {
        int linked = GlStateManager.glCreateProgram();
        GlStateManager.glAttachShader(linked, vertexShader);
        GlStateManager.glAttachShader(linked, fragmentShader);
        GlStateManager.glLinkProgram(linked);
        GlStateManager.glDeleteShader(vertexShader);
        GlStateManager.glDeleteShader(fragmentShader);
        if (GlStateManager.glGetProgrami(linked, GL20.GL_LINK_STATUS) == 0) {
            String log = GlStateManager.glGetProgramInfoLog(linked, 8192);
            GlStateManager.glDeleteProgram(linked);
            throw new IllegalStateException(label + " link failed: " + log);
        }
        return linked;
    }

    private static boolean finite(Matrix4fc matrix) {
        float[] values = new float[16];
        new Matrix4f(matrix).get(values);
        for (float value : values) {
            if (!Float.isFinite(value)) {
                return false;
            }
        }
        return true;
    }

    private static Matrix4f fallbackProjection(Camera camera, int width, int height) {
        float fov = camera.getFov();
        if (!Float.isFinite(fov) || fov <= 1.0F) {
            fov = 70.0F;
        }
        float aspect = (float) width / (float) height;
        return new Matrix4f().perspective((float) Math.toRadians(fov), aspect, 0.05F, 1024.0F, false);
    }

    private static void beginBeamState() {
        GlStateManager._colorMask(0, 0x7); // RGB only, preserve scene alpha
        GlStateManager._enableCull();
        GL11.glCullFace(GL11.GL_FRONT); // convex cone: back faces only, exactly one hit
        GlStateManager._disableDepthTest();
        GlStateManager._depthMask(false);
        GlStateManager._enableBlend(0);
        GlStateManager._blendFuncSeparate(
                GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR,
                GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR);
    }

    private static void endBeamState() {
        GL11.glCullFace(GL11.GL_BACK);
        GlStateManager._disableBlend(0);
        GlStateManager._enableDepthTest();
        GlStateManager._depthMask(true);
        GlStateManager._enableCull();
        GlStateManager._colorMask(0, 0xF);
        GlStateManager._glUseProgram(0);
        GlStateManager._glBindVertexArray(0);
        GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
    }

    public void destroy() {
        if (resolveProgram > 0) GlStateManager.glDeleteProgram(resolveProgram);
        resolveProgram = -1;
        if (program != -1) {
            try {
                GlStateManager.glDeleteProgram(program);
            } catch (Throwable ignored) {
                // GL context may already be destroyed.
            }
            program = -1;
        }
        destroyOcclusionTextures();
        // Round 2A: release the 3D voxel texture and the GPU DDA MRT pass completely.
        emitterVisibility.destroy();
        gpuOcclusion.destroy();
        entityShadowPass.destroy();
        dynamicOptics.destroy();
        mirrorTiles.destroy();
        if (ownsGrid) voxelGrid.destroy();
        if (vbo != -1) {
            try {
                GlStateManager._glDeleteBuffers(vbo);
            } catch (Throwable ignored) {
                // GL context may already be destroyed.
            }
            vbo = -1;
        }
        if (vao != -1) {
            try {
                GL30.glDeleteVertexArrays(vao);
            } catch (Throwable ignored) {
                // GL context may already be destroyed.
            }
            vao = -1;
        }
        uniformViewProj = -1;
        uniformApex = -1;
        uniformSideScaled = -1;
        uniformSide2Scaled = -1;
        uniformAxisScaled = -1;
        uniformSceneDepth = -1;
        uniformFullDepth = -1;
        uniformVoxelTex = -1;
        uniformHasVoxelGrid = -1;
        uniformCamMinusVoxelMin = -1;
        uniformVoxelSize = -1;
        uniformTexelBase = -1;
        uniformOccCutTex = -1;
        uniformOccCol1Tex = -1;
        uniformOccCol2Tex = -1;
        uniformSceneColor = -1;
        uniformInvView = -1;
        uniformSurfaceLightEnabled = -1;
        uniformSurfaceLightIntensity = -1;
        uniformWorldOriginCamRel = -1;
        uniformResolution = -1;
        uniformReverseZ = -1;
        uniformInvProj = -1;
        uniformFogColor = -1;
        uniformSoftDepth = -1;
        uniformIntensity = -1;
        uniformMaxOpacity = -1;
        uniformProfile = -1;
        uniformEdgeSharpness = -1;
        uniformHasOcclusion = -1;
        uniformAxis = -1;
        uniformSide = -1;
        uniformSide2 = -1;
        uniformCosHalf = -1;
        uniformTanHalf = -1;
        uniformConeLen = -1;
        uniformAxialStart = -1;
        uniformAxialOrigin = -1;
        uniformBrightness = -1;
        uniformBaseColor = -1;
        uniformTime = -1;
        uniformWaterScatterBoost = -1;
        uniformBeamUnderwater = -1;
        uniformHasClipPlane = -1;
        uniformClipPlane = -1;
        uniformHasClipPlane2 = -1;
        uniformClipPlane2 = -1;
        uniformGlassInterior = -1;
        uniformCamWorld = -1;
        uniformAxialPathOffset = -1;
        uniformTotalRange = -1;
        uniformApertureRadius = -1;
        uniformNormOverride = -1;
        uniformAspectY = -1;
        loggedFirstDraw = false;
        loggedDepthUnavailable = false;
        loggedFallbackProjection = false;
        loggedDepthFallback = false;
        initialized = false;
        failed = false;
        VolumetricBeamCollector.clear();
    }
}
