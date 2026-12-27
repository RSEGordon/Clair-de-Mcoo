package dev.mcoo.irisaddon;

import dev.mcoo.irisaddon.graphics.ShaderSource;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;

import com.mojang.blaze3d.opengl.GlStateManager;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;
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

import static dev.mcoo.irisaddon.OpticalRayTracer.SEG_STRIDE;
import static dev.mcoo.irisaddon.OpticalRayTracer.SPLAT_STRIDE;

/**
 * v1.12.0 — True Dynamic Per-Ray Volumetric Optical Engine.
 *
 * <p>For beams that actually encounter an optical interface (water, glass, or a specular
 * vanilla block), a Vogel-spiral bundle of up to 1024 rays is traced through
 * the real 3D block / 16³ micro-voxel grid and through the frame's real animated entity
 * model triangles. Each ray bounces through Snell refraction, Fresnel reflection, total
 * internal reflection, stained-glass Beacon mixing, and continuous 5-band prism dispersion
 * for up to {@value #MAX_BOUNCES} bounces. The traced geometry is uploaded as analytic
 * Gaussian capsules + deferred surface splash splats and rendered in three GPU passes:</p>
 * <ol>
 *   <li>Instanced analytic Gaussian capsules into a half-res linear RGBA16F HDR buffer,
 *       integrated over the visible chord of each tapered ray segment;</li>
 *   <li>Instanced deferred surface spotlights / underwater caustics into a half-res RGBA16F
 *       additive buffer;</li>
 *   <li>One unified Beer-Lambert screen-blend composite onto {@code mainRenderTarget}.</li>
 * </ol>
 */
public final class DynamicOpticalRayPass {
    private static final Logger LOGGER = LoggerFactory.getLogger(McooLightIrisAddon.MOD_ID);

    public static final int MAX_BOUNCES = 12;
    private static final int SEG_TEX_W = 256;
    private static final int SEG_TEX_H = OpticalRayTracer.MAX_SEGMENTS * SEG_STRIDE / (4 * SEG_TEX_W);
    private static final int SPLAT_TEX_W = 256;
    private static final int SPLAT_TEX_H = OpticalRayTracer.MAX_SPLATS * SPLAT_STRIDE / (4 * SPLAT_TEX_W);

    private static final long TIME_ORIGIN_NANOS = System.nanoTime();

    private final OpticalRayTracer tracer = new OpticalRayTracer();

    // ------------------------------------------------------------------
    // GL resources
    // ------------------------------------------------------------------

    private boolean initialized;
    private boolean failed;
    private int vaoBox = -1;
    private int vboBox = -1;
    private int vaoEmpty = -1;
    private final float[] previousSegments = new float[tracer.segments.length];
    private int segValid = -1;
    private int segTex = -1;
    private final float[] previousSplats = new float[tracer.splats.length];
    private int splatValid = -1;
    private int splatTex = -1;
    private int radianceFbo = -1;
    private int radianceTex = -1;
    private int surfaceFbo = -1;
    private int surfaceTex = -1;
    private int targetW = -1;
    private int targetH = -1;
    private boolean dense;
    private int programCapsule = -1;
    private int programSurface = -1;
    private int programComposite = -1;

    // Capsule program uniforms
    private int uCapSegData = -1;
    private int uCapViewProj = -1;
    private int uCapSceneDepth = -1;
    private int uCapFullDepth = -1;
    private int uCapVoxelTex = -1;
    private int uCapTexelBase = -1;
    private int uCapCamMinusVoxelMin = -1;
    private int uCapVoxelSize = -1;
    private int uCapHasVoxelGrid = -1;
    private int uCapResolution = -1;
    private int uCapReverseZ = -1;
    private int uCapInvProj = -1;
    private int uCapInvView = -1;
    private int uCapTime = -1;
    private int uCapWaterScatterBoost = -1;
    private int uCapCamWorld = -1;
    // Surface program uniforms
    private int uSurfSplatData = -1;
    private int uSurfViewProj = -1;
    private int uSurfSceneDepth = -1;
    private int uSurfFullDepth = -1;
    private int uSurfVoxelTex = -1;
    private int uSurfTexelBase = -1;
    private int uSurfCamMinusVoxelMin = -1;
    private int uSurfVoxelSize = -1;
    private int uSurfHasVoxelGrid = -1;
    private int uSurfResolution = -1;
    private int uSurfReverseZ = -1;
    private int uSurfInvProj = -1;
    private int uSurfInvView = -1;
    private int uSurfTime = -1;
    private int uSurfCamWorld = -1;
    // Composite program uniforms
    private int uCompHdrCapture;
    private int uCompRadianceTex = -1;
    private int uCompSurfaceLitTex = -1;
    private int uCompSceneColor = -1;
    private int uCompSceneDepth = -1;
    private int uCompInvProj = -1;
    private int uCompReverseZ = -1;
    private int uCompResolution = -1;
    private int uCompHalfRes = -1;
    private int uCompMaxOpacity = -1;
    private int uCompFogColor = -1;
    private int uCompSurfaceLightEnabled = -1;
    private int uCompSurfaceLightIntensity = -1;

    private static final boolean BENCH_LOG = Boolean.getBoolean("mcoo.irisaddon.benchLog");
    private long benchStartNanos;
    private int benchFrames;
    private long benchFrameTimeAccumNanos;
    private long lastFrameNanos;

    private final FloatBuffer matrixBuffer = BufferUtils.createFloatBuffer(16);
    private final FloatBuffer segUpload = BufferUtils.createFloatBuffer(SEG_TEX_W * SEG_TEX_H * 4);
    private final FloatBuffer splatUpload = BufferUtils.createFloatBuffer(SPLAT_TEX_W * SPLAT_TEX_H * 4);

    // ==================================================================
    // Shaders
    // ==================================================================

    private static final String CAPSULE_VERTEX_SHADER = ShaderSource.load("optics/capsule.vsh");

    private static final String CAPSULE_FRAGMENT_SHADER = ShaderSource.load("optics/capsule.fsh");

    private static final String SURFACE_VERTEX_SHADER = ShaderSource.load("optics/surface.vsh");

    private static final String SURFACE_FRAGMENT_SHADER = ShaderSource.load("optics/surface.fsh");

    private static final String COMPOSITE_VERTEX_SHADER = ShaderSource.load("optics/composite.vsh");

    private static final String COMPOSITE_FRAGMENT_SHADER = ShaderSource.load("optics/composite.fsh");

    // ==================================================================
    // Frame / beam API
    // ==================================================================

    private boolean loggedFirstComposite;
    GpuBeamOcclusionPass mapStats;

    public void beginFrame(int lightCount) {
        tracer.beginFrame(lightCount);
    }

    boolean segmentBudgetFull() {
        return tracer.segmentBudgetFull();
    }

    void traceSecondary(VolumetricBeam beam, ClientLevel level, GpuVoxelGrid grid,
                        EntityModelShadowPass shadows, Vec3 eye) {
        tracer.traceSecondary(beam, level, grid, shadows, eye);
    }

    boolean traceEditor(EditorOptics.Emitter light, ClientLevel level, GpuVoxelGrid grid,
                        EntityModelShadowPass shadows, Vec3 eye) {
        return tracer.traceEditor(light, level, grid, shadows, eye);
    }

    public boolean hasGeometry() { return tracer.hasGeometry(); }
    public int segmentCount() { return tracer.segmentCount(); }
    public int splatCount() { return tracer.splatCount(); }

    public boolean needsDynamicOptics(VolumetricBeam beam, ClientLevel level, GpuVoxelGrid grid) {
        return tracer.needsDynamicOptics(beam, level, grid);
    }

    public void traceBeam(VolumetricBeam beam, ClientLevel level, GpuVoxelGrid voxelGrid,
                          EntityModelShadowPass entityShadowPass, Vec3 eye) {
        tracer.traceBeam(beam, level, voxelGrid, entityShadowPass, eye);
    }

    // ==================================================================
    // GPU renderer
    // ==================================================================

    public boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        if (failed) {
            return false;
        }
        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            programCapsule = linkProgram("mcoo_dyn_capsule",
                    CAPSULE_VERTEX_SHADER, CAPSULE_FRAGMENT_SHADER);
            programSurface = linkProgram("mcoo_dyn_surface",
                    SURFACE_VERTEX_SHADER, SURFACE_FRAGMENT_SHADER);
            programComposite = linkProgram("mcoo_dyn_composite",
                    COMPOSITE_VERTEX_SHADER, COMPOSITE_FRAGMENT_SHADER);

            uCapSegData = GlStateManager._glGetUniformLocation(programCapsule, "uSegData");
            uCapViewProj = GlStateManager._glGetUniformLocation(programCapsule, "uViewProj");
            uCapSceneDepth = GlStateManager._glGetUniformLocation(programCapsule, "uSceneDepth");
            uCapFullDepth = GlStateManager._glGetUniformLocation(programCapsule, "uFullDepth");
            uCapVoxelTex = GlStateManager._glGetUniformLocation(programCapsule, "uVoxelTex");
            uCapTexelBase = GlStateManager._glGetUniformLocation(programCapsule, "uTexelBase");
            uCapCamMinusVoxelMin = GlStateManager._glGetUniformLocation(programCapsule, "uCamMinusVoxelMin");
            uCapVoxelSize = GlStateManager._glGetUniformLocation(programCapsule, "uVoxelSize");
            uCapHasVoxelGrid = GlStateManager._glGetUniformLocation(programCapsule, "uHasVoxelGrid");
            uCapResolution = GlStateManager._glGetUniformLocation(programCapsule, "uResolution");
            uCapReverseZ = GlStateManager._glGetUniformLocation(programCapsule, "uReverseZ");
            uCapInvProj = GlStateManager._glGetUniformLocation(programCapsule, "uInvProj");
            uCapInvView = GlStateManager._glGetUniformLocation(programCapsule, "uInvView");
            uCapTime = GlStateManager._glGetUniformLocation(programCapsule, "uTime");
            uCapWaterScatterBoost = GlStateManager._glGetUniformLocation(programCapsule, "uWaterScatterBoost");
            uCapCamWorld = GlStateManager._glGetUniformLocation(programCapsule, "uCamWorld");

            uSurfSplatData = GlStateManager._glGetUniformLocation(programSurface, "uSplatData");
            uSurfViewProj = GlStateManager._glGetUniformLocation(programSurface, "uViewProj");
            uSurfSceneDepth = GlStateManager._glGetUniformLocation(programSurface, "uSceneDepth");
            uSurfFullDepth = GlStateManager._glGetUniformLocation(programSurface, "uFullDepth");
            uSurfVoxelTex = GlStateManager._glGetUniformLocation(programSurface, "uVoxelTex");
            uSurfTexelBase = GlStateManager._glGetUniformLocation(programSurface, "uTexelBase");
            uSurfCamMinusVoxelMin = GlStateManager._glGetUniformLocation(programSurface, "uCamMinusVoxelMin");
            uSurfVoxelSize = GlStateManager._glGetUniformLocation(programSurface, "uVoxelSize");
            uSurfHasVoxelGrid = GlStateManager._glGetUniformLocation(programSurface, "uHasVoxelGrid");
            uSurfResolution = GlStateManager._glGetUniformLocation(programSurface, "uResolution");
            uSurfReverseZ = GlStateManager._glGetUniformLocation(programSurface, "uReverseZ");
            uSurfInvProj = GlStateManager._glGetUniformLocation(programSurface, "uInvProj");
            uSurfInvView = GlStateManager._glGetUniformLocation(programSurface, "uInvView");
            uSurfTime = GlStateManager._glGetUniformLocation(programSurface, "uTime");
            uSurfCamWorld = GlStateManager._glGetUniformLocation(programSurface, "uCamWorld");

            uCompRadianceTex = GlStateManager._glGetUniformLocation(programComposite, "uRadianceTex");
            uCompHdrCapture = GlStateManager._glGetUniformLocation(programComposite, "uHdrCapture");
            uCompSurfaceLitTex = GlStateManager._glGetUniformLocation(programComposite, "uSurfaceLitTex");
            uCompSceneColor = GlStateManager._glGetUniformLocation(programComposite, "uSceneColor");
            uCompSceneDepth = GlStateManager._glGetUniformLocation(programComposite, "uSceneDepth");
            uCompInvProj = GlStateManager._glGetUniformLocation(programComposite, "uInvProj");
            uCompReverseZ = GlStateManager._glGetUniformLocation(programComposite, "uReverseZ");
            uCompResolution = GlStateManager._glGetUniformLocation(programComposite, "uResolution");
            uCompHalfRes = GlStateManager._glGetUniformLocation(programComposite, "uHalfRes");
            uCompMaxOpacity = GlStateManager._glGetUniformLocation(programComposite, "uMaxOpacity");
            uCompFogColor = GlStateManager._glGetUniformLocation(programComposite, "uFogColor");
            uCompSurfaceLightEnabled = GlStateManager._glGetUniformLocation(programComposite, "uSurfaceLightEnabled");
            uCompSurfaceLightIntensity = GlStateManager._glGetUniformLocation(programComposite, "uSurfaceLightIntensity");

            if (programCapsule <= 0 || programSurface <= 0 || programComposite <= 0
                    || uCapSegData < 0 || uCapViewProj < 0 || uCapSceneDepth < 0
                    || uCapFullDepth < 0 || uCapVoxelTex < 0 || uCapTexelBase < 0
                    || uCapCamMinusVoxelMin < 0 || uCapVoxelSize < 0 || uCapHasVoxelGrid < 0
                    || uCapResolution < 0 || uCapReverseZ < 0 || uCapInvProj < 0
                    || uCapInvView < 0 || uCapTime < 0 || uCapWaterScatterBoost < 0
                    || uCapCamWorld < 0
                    || uSurfSplatData < 0 || uSurfViewProj < 0 || uSurfSceneDepth < 0
                    || uSurfFullDepth < 0 || uSurfVoxelTex < 0 || uSurfTexelBase < 0
                    || uSurfCamMinusVoxelMin < 0 || uSurfVoxelSize < 0 || uSurfHasVoxelGrid < 0
                    || uSurfResolution < 0 || uSurfReverseZ < 0 || uSurfInvProj < 0
                    || uSurfInvView < 0 || uSurfTime < 0 || uSurfCamWorld < 0
                    || uCompRadianceTex < 0 || uCompSurfaceLitTex < 0 || uCompSceneColor < 0
                    || uCompSceneDepth < 0 || uCompInvProj < 0 || uCompReverseZ < 0
                    || uCompResolution < 0 || uCompHalfRes < 0 || uCompMaxOpacity < 0
                    || uCompFogColor < 0 || uCompSurfaceLightEnabled < 0
                    || uCompSurfaceLightIntensity < 0) {
                throw new IllegalStateException("dynamic optical shader uniform missing");
            }

            // Unit box geometry (outward CCW winding, 36 vertices).
            FloatBuffer box = buildUnitBox();
            vboBox = GlStateManager._glGenBuffers();
            vaoBox = GlStateManager._glGenVertexArrays();
            vaoEmpty = GlStateManager._glGenVertexArrays();
            if (vaoBox <= 0 || vboBox <= 0 || vaoEmpty <= 0) {
                throw new IllegalStateException("dynamic optical VAO/VBO creation failed");
            }
            GlStateManager._glBindVertexArray(vaoBox);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vboBox);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, box, GL15.GL_STATIC_DRAW);
            GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false, 3 * Float.BYTES, 0L);
            GlStateManager._enableVertexAttribArray(0);
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);

            segValid = -1;
            segTex = createDataTexture("mcoo_dyn_seg", SEG_TEX_W, SEG_TEX_H);
            splatValid = -1;
            splatTex = createDataTexture("mcoo_dyn_splat", SPLAT_TEX_W, SPLAT_TEX_H);
            initialized = true;
            LOGGER.info("DynamicOpticalRayPass 已就绪：2 张 RGBA32F 数据纹理（{}×{} 段 / {}×{} 光斑），"
                    + "半分辨率 RGBA16F HDR 胶囊 + 表面光斑缓冲，4 点 Gauss-Legendre 解析积分",
                    SEG_TEX_W, SEG_TEX_H, SPLAT_TEX_W, SPLAT_TEX_H);
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("DynamicOpticalRayPass 初始化失败，动态光学路径停用", throwable);
            destroy();
            failed = true;
            return false;
        } finally {
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        }
    }

    private static FloatBuffer buildUnitBox() {
        float[][] faces = {
                // +X
                {1, -1, -1, 1, -1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, 1, -1, -1},
                // -X
                {-1, -1, 1, -1, -1, -1, -1, 1, -1, -1, 1, -1, -1, 1, 1, -1, -1, 1},
                // +Y
                {-1, 1, -1, 1, 1, -1, 1, 1, 1, 1, 1, 1, -1, 1, 1, -1, 1, -1},
                // -Y
                {-1, -1, 1, 1, -1, 1, 1, -1, -1, 1, -1, -1, -1, -1, -1, -1, -1, 1},
                // +Z
                {1, -1, 1, -1, -1, 1, -1, 1, 1, -1, 1, 1, 1, 1, 1, 1, -1, 1},
                // -Z
                {-1, -1, -1, 1, -1, -1, 1, 1, -1, 1, 1, -1, -1, 1, -1, -1, -1, -1}
        };
        FloatBuffer buffer = BufferUtils.createFloatBuffer(36 * 3);
        for (float[] face : faces) {
            buffer.put(face);
        }
        buffer.flip();
        return buffer;
    }

    private int createDataTexture(String label, int width, int height) {
        int texture = GlStateManager._genTexture();
        if (texture <= 0) {
            throw new IllegalStateException(label + " glGenTextures returned 0");
        }
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        resetUnpackState();
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA32F, width, height, 0,
                GL11.GL_RGBA, GL11.GL_FLOAT, (FloatBuffer) null);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
        GlStateManager._bindTexture(0);
        return texture;
    }

    private void ensureTargets(int halfW, int halfH) {
        if (radianceFbo > 0 && surfaceFbo > 0 && targetW == halfW && targetH == halfH) {
            return;
        }
        destroyTargets();
        // Create both half-res RGBA16F color targets + FBOs.
        radianceTex = createHdrTexture(halfW, halfH);
        radianceFbo = createColorFramebuffer("mcoo_dyn_radiance", radianceTex);
        surfaceTex = createHdrTexture(halfW, halfH);
        surfaceFbo = createColorFramebuffer("mcoo_dyn_surface", surfaceTex);
        targetW = halfW;
        targetH = halfH;
    }

    private int createHdrTexture(int width, int height) {
        int texture = GlStateManager._genTexture();
        if (texture <= 0) {
            throw new IllegalStateException("dynamic optical HDR texture allocation failed");
        }
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA16F, width, height, 0,
                GL11.GL_RGBA, GL30.GL_HALF_FLOAT, (ByteBuffer) null);
        GlStateManager._bindTexture(0);
        return texture;
    }

    private int createColorFramebuffer(String label, int colorTexture) {
        int fbo = GlStateManager.glGenFramebuffers();
        if (fbo <= 0) {
            throw new IllegalStateException(label + " glGenFramebuffers returned 0");
        }
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
        GlStateManager._glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                GL11.GL_TEXTURE_2D, colorTexture, 0);
        GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
        GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
        int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
        if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException(label + " FBO incomplete: 0x" + Integer.toHexString(status));
        }
        return fbo;
    }

    private void destroyTargets() {
        if (radianceFbo > 0) {
            try { GlStateManager._glDeleteFramebuffers(radianceFbo); } catch (Throwable ignored) { }
            radianceFbo = -1;
        }
        if (surfaceFbo > 0) {
            try { GlStateManager._glDeleteFramebuffers(surfaceFbo); } catch (Throwable ignored) { }
            surfaceFbo = -1;
        }
        if (radianceTex > 0) {
            try { GlStateManager._deleteTexture(radianceTex); } catch (Throwable ignored) { }
            radianceTex = -1;
        }
        if (surfaceTex > 0) {
            try { GlStateManager._deleteTexture(surfaceTex); } catch (Throwable ignored) { }
            surfaceTex = -1;
        }
        targetW = -1;
        targetH = -1;
    }

    private static void resetUnpackState() {
        GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
        GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
        GL12.glPixelStorei(GL12.GL_UNPACK_IMAGE_HEIGHT, 0);
        GL12.glPixelStorei(GL12.GL_UNPACK_SKIP_IMAGES, 0);
    }

    private void uploadSegmentData() {
        int floats = tracer.segmentCount * SEG_STRIDE;
        int rows = (floats + 1023) / 1024;
        int limit = rows * 1024;
        GlStateManager._activeTexture(GL13.GL_TEXTURE1);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(segTex);
        if (segValid == floats && java.util.Arrays.equals(tracer.segments,0,floats,previousSegments,0,floats)) return;
        segUpload.clear();
        segUpload.put(tracer.segments, 0, limit).flip();
        resetUnpackState();
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, SEG_TEX_W, rows,
                GL11.GL_RGBA, GL11.GL_FLOAT, segUpload);
        System.arraycopy(tracer.segments,0,previousSegments,0,floats);
        segValid = floats;
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
    }

    private void uploadSplatData() {
        int floats = tracer.splatCount * SPLAT_STRIDE;
        int rows = (floats + 1023) / 1024;
        int limit = rows * 1024;
        GlStateManager._activeTexture(GL13.GL_TEXTURE2);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(splatTex);
        if (splatValid == floats && java.util.Arrays.equals(tracer.splats,0,floats,previousSplats,0,floats)) return;
        splatUpload.clear();
        splatUpload.put(tracer.splats, 0, limit).flip();
        resetUnpackState();
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, SPLAT_TEX_W, rows,
                GL11.GL_RGBA, GL11.GL_FLOAT, splatUpload);
        System.arraycopy(tracer.splats,0,previousSplats,0,floats);
        splatValid = floats;
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
    }

    /**
     * Render all dynamic capsules + surface splats traced this frame and composite them
     * ONCE onto {@code mainRenderTarget} with a single unified Beer-Lambert tone-map.
     */
    private boolean composited;
    boolean composited() { return composited; }

    public void renderAndComposite(int width, int height,
                                   int depthId, int fullDepthId, int sceneColorTextureId,
                                   Matrix4f viewProjection, Matrix4f inverseProjection,
                                   Matrix4f invView, boolean reverseZ,
                                   GpuVoxelGrid voxelGrid, Vec3 eye, Vector3f fogColor,
                                   GlFramebuffer screenTarget, boolean sceneColorAvailable) {
        composited = false;
        if (!hasGeometry() || screenTarget == null || width <= 0 || height <= 0) {
            return;
        }
        if (!ensureInitialized()) {
            return;
        }
        // Keep the half-size allocation across shutter frames and tier changes. Only
        // the active viewport shrinks; composite clamps its taps to that rectangle.
        dense = OpticalRaySampling.dense(dense, tracer.contributingLights, tracer.segmentCount);
        int divisor = dense && !HdrLightCapture.active() && IrisAddonConfig.beamOpticalRays() < 256
                && Math.min(width, height) >= 720 ? 3 : 2;
        int halfW = (width + divisor - 1) / divisor;
        int halfH = (height + divisor - 1) / divisor;
        try {
            ensureTargets((width + 1) / 2, (height + 1) / 2);
        } catch (Throwable throwable) {
            LOGGER.error("DynamicOpticalRayPass 目标分配失败，本帧跳过动态光学合成", throwable);
            destroyTargets();
            return;
        }
        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        int previousProgram = GlStateManager._getInteger(GL20.GL_CURRENT_PROGRAM);
        int previousVao = GlStateManager._getInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int previousDepthFunc = GlStateManager._getInteger(GL11.GL_DEPTH_FUNC);
        int[] viewport = new int[4];
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        boolean voxelReady = voxelGrid != null && voxelGrid.isReady();
        float time = EditorOptics.time(TIME_ORIGIN_NANOS);
        float camWorldX = (float) (eye.x - Math.floor(eye.x / 4096.0) * 4096.0);
        float camWorldY = (float) (eye.y - Math.floor(eye.y / 4096.0) * 4096.0);
        float camWorldZ = (float) (eye.z - Math.floor(eye.z / 4096.0) * 4096.0);
        try {
            // Upload traced geometry into the RGBA32F data textures.
            if (tracer.segmentCount > 0) {
                uploadSegmentData();
            }
            if (tracer.splatCount > 0) {
                uploadSplatData();
            }

            // Shared depth / voxel textures.
            bindRawTexture2D(0, depthId, GL11.GL_NEAREST);
            bindRawTexture2D(6, fullDepthId, GL11.GL_NEAREST);
            if (voxelReady) {
                GlStateManager._activeTexture(GL13.GL_TEXTURE5);
                GL11.glBindTexture(GL12.GL_TEXTURE_3D, voxelGrid.textureId());
            }
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);

            GlStateManager._disableScissorTest();
            GlStateManager._disableDepthTest();
            GlStateManager._depthMask(false);
            GlStateManager._enableCull();
            // buildUnitBox() has inward-pointing normals, so GL_BACK culls the near faces
            // and draws ONLY the far faces — works both outside AND when camera is inside!
            GL11.glCullFace(GL11.GL_BACK);

            // ---- clear half-res HDR buffers ----
            clearTarget(radianceFbo, halfW, halfH);
            clearTarget(surfaceFbo, halfW, halfH);

            // ---- Pass 1: instanced analytic Gaussian capsules ----
            if (tracer.segmentCount > 0) {
                bindOwnFramebuffer(radianceFbo);
                GlStateManager._viewport(0, 0, halfW, halfH);
                GlStateManager._enableBlend(0);
                GlStateManager._blendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE,
                        GL11.GL_ONE, GL11.GL_ONE);
                GlStateManager._colorMask(0, 0xF);
                GlStateManager._glUseProgram(programCapsule);
                matrixBuffer.clear();
                viewProjection.get(matrixBuffer);
                GL20.glUniformMatrix4fv(uCapViewProj, false, matrixBuffer);
                matrixBuffer.clear();
                inverseProjection.get(matrixBuffer);
                GL20.glUniformMatrix4fv(uCapInvProj, false, matrixBuffer);
                matrixBuffer.clear();
                invView.get(matrixBuffer);
                GL20.glUniformMatrix4fv(uCapInvView, false, matrixBuffer);
                GL20.glUniform1i(uCapSegData, 1);
                GL20.glUniform1i(uCapSceneDepth, 0);
                GL20.glUniform1i(uCapFullDepth, 6);
                GL20.glUniform1i(uCapVoxelTex, 5);
                GL20.glUniform1i(uCapHasVoxelGrid, voxelReady ? 1 : 0);
                if (voxelReady) {
                    GL20.glUniform3f(uCapCamMinusVoxelMin,
                            (float) (eye.x - voxelGrid.minBlockX()),
                            (float) (eye.y - voxelGrid.minBlockY()),
                            (float) (eye.z - voxelGrid.minBlockZ()));
                    GL20.glUniform3i(uCapVoxelSize,
                            voxelGrid.maxBlockX() - voxelGrid.minBlockX() + 1,
                            voxelGrid.maxBlockY() - voxelGrid.minBlockY() + 1,
                            voxelGrid.maxBlockZ() - voxelGrid.minBlockZ() + 1);
                    GL20.glUniform3i(uCapTexelBase,
                            voxelGrid.texelBaseX(), voxelGrid.texelBaseY(), voxelGrid.texelBaseZ());
                }
                GL20.glUniform2f(uCapResolution, (float) halfW, (float) halfH);
                GL20.glUniform1i(uCapReverseZ, reverseZ ? 1 : 0);
                GL20.glUniform1f(uCapTime, time);
                GL20.glUniform1f(uCapWaterScatterBoost, IrisAddonConfig.beamWaterScatterBoost());
                GL20.glUniform3f(uCapCamWorld, camWorldX, camWorldY, camWorldZ);
                GlStateManager._glBindVertexArray(vaoBox);
                GL31.glDrawArraysInstanced(GL11.GL_TRIANGLES, 0, 36, tracer.segmentCount);
            }

            // ---- Pass 2: instanced deferred surface spotlights / caustics ----
            if (tracer.splatCount > 0) {
                bindOwnFramebuffer(surfaceFbo);
                GlStateManager._viewport(0, 0, halfW, halfH);
                GlStateManager._enableBlend(0);
                GlStateManager._blendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE,
                        GL11.GL_ONE, GL11.GL_ONE);
                GlStateManager._colorMask(0, 0xF);
                GlStateManager._glUseProgram(programSurface);
                matrixBuffer.clear();
                viewProjection.get(matrixBuffer);
                GL20.glUniformMatrix4fv(uSurfViewProj, false, matrixBuffer);
                matrixBuffer.clear();
                inverseProjection.get(matrixBuffer);
                GL20.glUniformMatrix4fv(uSurfInvProj, false, matrixBuffer);
                matrixBuffer.clear();
                invView.get(matrixBuffer);
                GL20.glUniformMatrix4fv(uSurfInvView, false, matrixBuffer);
                GL20.glUniform1i(uSurfSplatData, 2);
                GL20.glUniform1i(uSurfSceneDepth, 0);
                GL20.glUniform1i(uSurfFullDepth, 6);
                GL20.glUniform1i(uSurfVoxelTex, 5);
                GL20.glUniform1i(uSurfHasVoxelGrid, voxelReady ? 1 : 0);
                if (voxelReady) {
                    GL20.glUniform3f(uSurfCamMinusVoxelMin,
                            (float) (eye.x - voxelGrid.minBlockX()),
                            (float) (eye.y - voxelGrid.minBlockY()),
                            (float) (eye.z - voxelGrid.minBlockZ()));
                    GL20.glUniform3i(uSurfVoxelSize,
                            voxelGrid.maxBlockX() - voxelGrid.minBlockX() + 1,
                            voxelGrid.maxBlockY() - voxelGrid.minBlockY() + 1,
                            voxelGrid.maxBlockZ() - voxelGrid.minBlockZ() + 1);
                    GL20.glUniform3i(uSurfTexelBase,
                            voxelGrid.texelBaseX(), voxelGrid.texelBaseY(), voxelGrid.texelBaseZ());
                }
                GL20.glUniform2f(uSurfResolution, (float) halfW, (float) halfH);
                GL20.glUniform1i(uSurfReverseZ, reverseZ ? 1 : 0);
                GL20.glUniform1f(uSurfTime, time);
                GL20.glUniform3f(uSurfCamWorld, camWorldX, camWorldY, camWorldZ);
                GlStateManager._glBindVertexArray(vaoBox);
                GL31.glDrawArraysInstanced(GL11.GL_TRIANGLES, 0, 36, tracer.splatCount);
            }

            // ---- Pass 3: one unified screen-blend composite onto mainRenderTarget ----
            IrisPipelineAccess.forceBindFramebuffer(screenTarget);
            GlStateManager._viewport(0, 0, width, height);
            GlStateManager._disableCull();
            GlStateManager._disableDepthTest();
            GlStateManager._depthMask(false);
            GlStateManager._enableBlend(0);
            GlStateManager._blendFuncSeparate(
                    GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR,
                    GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR);
            GlStateManager._colorMask(0, 0x7);
            GlStateManager._glUseProgram(programComposite);
            bindTextureUnit(GL13.GL_TEXTURE3, radianceTex);
            bindTextureUnit(GL13.GL_TEXTURE7, surfaceTex);
            int sceneColor = sceneColorAvailable ? sceneColorTextureId : 0;
            bindTextureUnit(GL13.GL_TEXTURE4, sceneColor);
            GL20.glUniform1i(uCompRadianceTex, 3);
            GL20.glUniform1i(uCompSurfaceLitTex, 7);
            GL20.glUniform1i(uCompSceneColor, 4);
            GL20.glUniform1i(uCompSceneDepth, 0);
            matrixBuffer.clear();
            inverseProjection.get(matrixBuffer);
            GL20.glUniformMatrix4fv(uCompInvProj, false, matrixBuffer);
            GL20.glUniform1i(uCompReverseZ, reverseZ ? 1 : 0);
            GL20.glUniform2f(uCompResolution, (float) width, (float) height);
            GL20.glUniform2f(uCompHalfRes, (float) halfW, (float) halfH);
            GL20.glUniform1f(uCompMaxOpacity, IrisAddonConfig.beamMaxOpacity());
            GL20.glUniform3f(uCompFogColor, fogColor.x, fogColor.y, fogColor.z);
            boolean surfaceOn = sceneColorAvailable && IrisAddonConfig.beamSurfaceLightEnabled();
            if (!loggedFirstComposite) {
                loggedFirstComposite = true;
                LOGGER.info("DynamicOpticalRayPass 首次合成：segments={} splats={} (waterSplats={}) "
                                + "sceneColorAvailable={} surfaceOn={} halfTarget={}x{} full={}x{}",
                        tracer.segmentCount, tracer.splatCount, tracer.debugWaterSplats, sceneColorAvailable,
                        surfaceOn, halfW, halfH, width, height);
            }
            if (BENCH_LOG) {
                long now = System.nanoTime();
                if (lastFrameNanos > 0L) {
                    benchFrameTimeAccumNanos += (now - lastFrameNanos);
                    benchFrames++;
                }
                lastFrameNanos = now;
                if (benchStartNanos == 0L) {
                    benchStartNanos = now;
                } else if (now - benchStartNanos >= 2_000_000_000L && benchFrames > 0) {
                    double avgMs = (benchFrameTimeAccumNanos / (double) benchFrames) * 1.0e-6;
                    Minecraft mc = Minecraft.getInstance();
                    int mcFps = mc != null ? mc.getFps() : (int) Math.round(1000.0 / Math.max(0.1, avgMs));
                    LOGGER.info("[BENCH] fps={} avgFrameMs={} dynSegs={} dynSplats={} "
                                    + "traceHits={} traceMisses={} probeHits={} probeMisses={} {} {} halfTarget={}x{} full={}x{}",
                            mcFps, String.format(java.util.Locale.ROOT, "%.2f", avgMs),
                            tracer.segmentCount, tracer.splatCount, tracer.traceHits, tracer.traceMisses, tracer.probeHits, tracer.probeMisses,
                            mapStats == null ? "" : mapStats.drainStats(), LabMaterials.stats(),
                            halfW, halfH, width, height);
                    benchStartNanos = now;
                    tracer.traceHits = tracer.traceMisses = tracer.probeHits = tracer.probeMisses = 0;
                    benchFrames = 0;
                    benchFrameTimeAccumNanos = 0L;
                }
            }
            GL20.glUniform1i(uCompSurfaceLightEnabled, surfaceOn ? 1 : 0);
            GL20.glUniform1f(uCompSurfaceLightIntensity,
                    IrisAddonConfig.beamSurfaceLightIntensity());
            GlStateManager._glBindVertexArray(vaoEmpty);
            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);
            HdrLightCapture.replay(uCompHdrCapture, 3);
            composited = true;
        } catch (Throwable throwable) {
            HdrLightCapture.invalidate();
            LOGGER.error("DynamicOpticalRayPass 渲染失败（已捕获，不影响其他光束）", throwable);
        } finally {
            GlStateManager._glBindVertexArray(previousVao > 0 ? previousVao : 0);
            GlStateManager._glUseProgram(previousProgram > 0 ? previousProgram : 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
            GlStateManager._viewport(viewport[0], viewport[1], viewport[2], viewport[3]);
            GL11.glDepthFunc(previousDepthFunc);
            GL11.glCullFace(GL11.GL_BACK);
            GlStateManager._enableCull();
            GlStateManager._disableBlend(0);
            GlStateManager._enableDepthTest();
            GlStateManager._depthMask(true);
            GlStateManager._colorMask(0, 0xF);
            GlStateManager._activeTexture(GL13.GL_TEXTURE7);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE4);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE3);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE2);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE1);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        }
    }

    private static void clearTarget(int fbo, int width, int height) {
        bindOwnFramebuffer(fbo);
        GlStateManager._viewport(0, 0, width, height);
        GlStateManager._disableScissorTest();
        GlStateManager._disableBlend(0);
        GlStateManager._disableDepthTest();
        GlStateManager._depthMask(false);
        GlStateManager._colorMask(0, 0xF);
        GL11.glClearColor(0.0f, 0.0f, 0.0f, 0.0f);
        GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);
    }

    private static void bindOwnFramebuffer(int fbo) {
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
    }

    private static void bindRawTexture2D(int unit, int texture, int filter) {
        GlStateManager._activeTexture(GL13.GL_TEXTURE0 + unit);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, filter);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, filter);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL30.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
    }

    private static void bindTextureUnit(int unit, int texture) {
        GlStateManager._activeTexture(unit);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
    }

    private static int linkProgram(String label, String vertexSource, String fragmentSource) {
        int vertex = GlShaders.compile(GL20.GL_VERTEX_SHADER, label + ".vsh", vertexSource);
        int fragment = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, label + ".fsh", fragmentSource);
        return GlShaders.link(label, vertex, fragment);
    }

    public void destroy() {
        dense = false;
        tracer.reset();
        if (programCapsule > 0) {
            try { GlStateManager.glDeleteProgram(programCapsule); } catch (Throwable ignored) { }
        }
        if (programSurface > 0) {
            try { GlStateManager.glDeleteProgram(programSurface); } catch (Throwable ignored) { }
        }
        if (programComposite > 0) {
            try { GlStateManager.glDeleteProgram(programComposite); } catch (Throwable ignored) { }
        }
        programCapsule = -1;
        programSurface = -1;
        programComposite = -1;
        destroyTargets();
        if (segTex > 0) {
            try { GlStateManager._deleteTexture(segTex); } catch (Throwable ignored) { }
            segTex = -1;
        }
        if (splatTex > 0) {
            try { GlStateManager._deleteTexture(splatTex); } catch (Throwable ignored) { }
            splatTex = -1;
        }
        if (vboBox > 0) {
            try { GlStateManager._glDeleteBuffers(vboBox); } catch (Throwable ignored) { }
            vboBox = -1;
        }
        if (vaoBox > 0) {
            try { GL30.glDeleteVertexArrays(vaoBox); } catch (Throwable ignored) { }
            vaoBox = -1;
        }
        if (vaoEmpty > 0) {
            try { GL30.glDeleteVertexArrays(vaoEmpty); } catch (Throwable ignored) { }
            vaoEmpty = -1;
        }
        initialized = false;
        failed = false;
    }
}
