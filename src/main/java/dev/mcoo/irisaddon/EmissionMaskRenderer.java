package dev.mcoo.irisaddon;

import java.nio.FloatBuffer;

import com.mojang.blaze3d.opengl.GlStateManager;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bloom 的第一阶段：把真实 Block Display 模型三角面画进低分辨率 HDR Emission Mask。
 *
 * <h2>几何来源</h2>
 * <p>顶点流由 {@link IrisBloomCollector} 在 {@code BlockDisplayRenderer#submitInner}
 * 阶段用真实 {@code BakedQuad} + 真实 UV + tint + 相机相对矩阵生成；本类只负责上传
 * 一个持久 VAO/VBO 并绘制。绝不使用包围盒，也绝不修改原对象材质。</p>
 *
 * <h2>深度遮挡</h2>
 * <p>FBO 自带本地 DEPTH_COMPONENT24，绘制时开启硬件深度测试与深度写，
 * 防止同一模型前后表面在半分辨率下重复叠加。同时 fragment shader 采样 Iris
 * {@code depthtex1}（不透明深度，兜底 {@code depthtex0}），把场景深度与当前片元
 * 都反投影成视图空间线性距离：</p>
 * <pre>
 *   if (fragLinearZ &gt; sceneLinearZ + bias) discard;
 * </pre>
 * <p>展示实体按深度纹素中心对齐发光面，避免固定大容差使薄灯壳背面的光源穿透。</p>
 */
public final class EmissionMaskRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Clair de Mcoo");

    /** 防自遮挡线性容差（格）。 */
    private static final float DEPTH_TOLERANCE = 0.10F;

    private static final String VERTEX_SHADER = """
            #version 330 core
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec2 aUV;
            layout(location = 2) in vec3 aTint;
            layout(location = 3) in float aIntensity;

            uniform mat4 uViewProj;

            out vec2 vUV;
            out vec3 vTint;
            out float vIntensity;
            out float vLinearZ;

            void main() {
                vUV = aUV;
                vTint = aTint;
                vIntensity = aIntensity;
                vec4 clip = uViewProj * vec4(aPos, 1.0);
                // 对任何透视投影矩阵，clip.w 恒等于精确线性视图深度 (-viewPos.z)，不受 Reverse-Z/ClipControl 影响。
                vLinearZ = clip.w;
                gl_Position = clip;
            }
            """;

    private static final String FRAGMENT_SHADER = """
            #version 330 core

            in vec2 vUV;
            in vec3 vTint;
            in float vIntensity;
            in float vLinearZ;
            out vec4 fragColor;

            uniform sampler2D uBlockAtlas;
            uniform sampler2D uSceneDepth;
            uniform sampler2D uFullDepth;
            uniform sampler3D uVoxelTex;
            uniform mat4 uInvProj;
            uniform mat4 uInvView;
            uniform int uHasVoxelGrid;
            uniform vec3 uCamMinusVoxelMin;
            uniform ivec3 uVoxelSize;
            uniform ivec3 uTexelBase;
            uniform vec2 uMaskResolution;
            uniform int uReverseZ;
            uniform float uDepthTolerance;
            uniform float uHdrGain;

            const ivec3 VOXEL_MASK = ivec3(255, 255, 255);

            int sampleWorldVoxel(vec3 camRelPos) {
                if (uHasVoxelGrid == 0) {
                    return 0;
                }
                ivec3 local = ivec3(floor(uCamMinusVoxelMin + camRelPos));
                if (any(lessThan(local, ivec3(0))) || any(greaterThanEqual(local, uVoxelSize))) {
                    return 0;
                }
                ivec3 texel = (local + uTexelBase) & VOXEL_MASK;
                vec2 rg = texelFetch(uVoxelTex, texel, 0).rg;
                return int(floor(rg.r * 255.0 + 0.5)) + (int(floor(rg.g * 255.0 + 0.5)) << 8);
            }

            /**
             * 把 depth 纹理的 [0,1] 值按 Z 约定转成 NDC z，再用逆投影反推视图空间
             * 位置与线性距离。
             */
            vec3 viewPosFromDepth(vec2 ndcXY, float depth, out bool valid) {
                float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
                if (abs(depth - farValue) < 1.0e-7) {
                    valid = false;
                    return vec3(0.0);
                }
                float ndcZ = (uReverseZ != 0) ? (1.0 - depth) * 2.0 - 1.0 : depth * 2.0 - 1.0;
                vec4 view = uInvProj * vec4(ndcXY, ndcZ, 1.0);
                if (abs(view.w) < 1.0e-6) {
                    valid = false;
                    return vec3(0.0);
                }
                valid = true;
                return view.xyz / view.w;
            }

            float effectiveSceneLinearZ(vec2 screenUv, vec2 ndcXY) {
                bool opOk;
                vec3 opPos = viewPosFromDepth(ndcXY, texture(uSceneDepth, screenUv).r, opOk);
                float opZ = opOk ? -opPos.z : 1.0e9;

                bool fullOk;
                vec3 fullPos = viewPosFromDepth(ndcXY, texture(uFullDepth, screenUv).r, fullOk);
                if (fullOk) {
                    float fullZ = -fullPos.z;
                    if (fullZ > 0.0 && fullZ + 0.002 < opZ) {
                        // depthtex0 is closer than depthtex1: either transmissive glass/water
                        // (clear glass 2, stained glass 3..18, water 19) or a translucent
                        // player/entity in air / sub-block solid (code < 2 || >= 20).
                        vec3 camOrigin = (uInvView * vec4(0.0, 0.0, 0.0, 1.0)).xyz;
                        vec3 pFull = (uInvView * vec4(fullPos, 1.0)).xyz;
                        int vCode = sampleWorldVoxel(pFull + normalize(pFull - camOrigin) * 0.04);
                        if (vCode < 2 || vCode >= 20) {
                            return fullZ;
                        }
                    }
                }
                return opOk ? opZ : -1.0;
            }

            void main() {
                vec4 tex = texture(uBlockAtlas, vUV);
                // The mask is downsampled, but depth is full resolution. Inverse view Z is
                // affine over a triangle: evaluate it at the exact sampled depth pixel centre.
                vec2 depthSize = vec2(textureSize(uSceneDepth, 0));
                vec2 pixel = gl_FragCoord.xy * depthSize / uMaskResolution;
                vec2 center = floor(pixel) + 0.5;
                float invZ = 1.0 / vLinearZ;
                vec2 slope = vec2(dFdx(invZ), dFdy(invZ));
                float alignedInvZ = invZ + dot(slope, (center - pixel) * uMaskResolution / depthSize);
                float lampZ = 1.0 / max(alignedInvZ, 1.0e-7);
                // 保留栅栏/灯笼/火把/自定义模型等镂空轮廓；彻底透明的像素不产生任何光。
                if (tex.a < 0.1) {
                    discard;
                }

                vec2 screenUv = center / depthSize;
                vec2 ndcXY = screenUv * 2.0 - 1.0;
                float sceneLinearZ = effectiveSceneLinearZ(screenUv, ndcXY);
                float bias = min(uDepthTolerance, 0.003 + 0.000002 * lampZ * lampZ);
                if (sceneLinearZ > 0.0 && lampZ > sceneLinearZ + bias) {
                    discard;
                }
                // A subpixel rear lens can land on the background texel just past a housing
                // silhouette. Only resolve neighbouring opaque depths when the centre missed
                // the emitting surface; a matched visible face keeps its full coverage.
                if (sceneLinearZ < 0.0 || sceneLinearZ > lampZ + bias) {
                    ivec2 hi = textureSize(uSceneDepth, 0) - 1;
                    ivec2 start = ivec2(floor(pixel - 0.5));
                    for (int i = 0; i < 4; ++i) {
                        ivec2 q = clamp(start + ivec2(i & 1, i >> 1), ivec2(0), hi);
                        bool valid;
                        vec3 neighbour = viewPosFromDepth((vec2(q)+0.5)/depthSize*2.0-1.0,
                                texelFetch(uSceneDepth, q, 0).r, valid);
                        if (valid && -neighbour.z + bias < vLinearZ) discard;
                    }
                }

                // 继承方块图集真实颜色 × tint × 连续亮度响应 × 适度 HDR 增益。
                fragColor = vec4(tex.rgb * vTint * vIntensity * uHdrGain, 1.0);
            }
            """;

    // ---------------------------------------------------------------------
    // Round 2B: untextured (solid colour) emissive faces — aircraft lamp lenses.
    // Same mask FBO / depth test as the textured path, but no atlas lookup:
    // the vertex colour IS the emission.
    // ---------------------------------------------------------------------
    /** pos(3) + rgb(3). */
    public static final int SOLID_FLOATS_PER_VERTEX = 6;

    private static final String SOLID_VERTEX_SHADER = """
            #version 330 core
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aColor;

            uniform mat4 uViewProj;

            out vec3 vColor;
            out float vLinearZ;

            void main() {
                vColor = aColor;
                vec4 clip = uViewProj * vec4(aPos, 1.0);
                vLinearZ = clip.w;
                gl_Position = clip;
            }
            """;

    private static final String SOLID_FRAGMENT_SHADER = """
            #version 330 core

            in vec3 vColor;
            in float vLinearZ;
            out vec4 fragColor;

            uniform sampler2D uSceneDepth;
            uniform mat4 uInvProj;
            uniform vec2 uMaskResolution;
            uniform int uReverseZ;
            uniform float uDepthTolerance;
            uniform float uHdrGain;

            float linearViewZ(vec2 ndcXY, float ndcZ) {
                vec4 view = uInvProj * vec4(ndcXY, ndcZ, 1.0);
                if (abs(view.w) < 1.0e-6) {
                    return -1.0;
                }
                return -view.z / view.w;
            }

            void main() {
                vec2 screenUv = gl_FragCoord.xy / uMaskResolution;
                float sceneDepth = texture(uSceneDepth, screenUv).r;
                float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
                bool skyOrFar = abs(sceneDepth - farValue) < 1.0e-7;
                if (!skyOrFar) {
                    vec2 ndcXY = screenUv * 2.0 - 1.0;
                    float sceneNdcZ = (uReverseZ != 0)
                            ? (1.0 - sceneDepth) * 2.0 - 1.0
                            : sceneDepth * 2.0 - 1.0;
                    float sceneLinearZ = linearViewZ(ndcXY, sceneNdcZ);
                    float tol = min(uDepthTolerance, clamp(vLinearZ * 0.004, 0.012, 0.06));
                    if (sceneLinearZ > 0.0 && vLinearZ > sceneLinearZ + tol) {
                        discard;
                    }
                }
                fragColor = vec4(vColor * uHdrGain, 1.0);
            }
            """;

    private int program = -1;
    private int vao = -1;
    private int vbo = -1;
    private int uniformViewProj = -1;
    private int uniformBlockAtlas = -1;
    private int uniformSceneDepth = -1;
    private int uniformFullDepth = -1;
    private int uniformVoxelTex = -1;
    private int uniformInvProj = -1;
    private int uniformInvView = -1;
    private int uniformHasVoxelGrid = -1;
    private int uniformCamMinusVoxelMin = -1;
    private int uniformVoxelSize = -1;
    private int uniformTexelBase = -1;
    private int uniformMaskResolution = -1;
    private int uniformReverseZ = -1;
    private int uniformDepthTolerance = -1;
    private int uniformHdrGain = -1;

    // Round 2B solid (untextured) emission path
    private int solidProgram = -1;
    private int solidVao = -1;
    private int solidVbo = -1;
    private int solidUniformViewProj = -1;
    private int solidUniformSceneDepth = -1;
    private int solidUniformInvProj = -1;
    private int solidUniformMaskResolution = -1;
    private int solidUniformReverseZ = -1;
    private int solidUniformDepthTolerance = -1;
    private int solidUniformHdrGain = -1;

    private boolean initialized;
    private boolean failed;
    private boolean loggedFirstDraw;
    private boolean loggedFirstSolidDraw;
    private FloatBuffer uploadBuffer = BufferUtils.createFloatBuffer(0);
    private FloatBuffer solidUploadBuffer = BufferUtils.createFloatBuffer(0);
    private final FloatBuffer matrixBuffer = BufferUtils.createFloatBuffer(16);

    public boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            int vertexShader = compileShader(GL20.GL_VERTEX_SHADER, "mcoo_bloom_mask.vsh", VERTEX_SHADER);
            int fragmentShader = compileShader(GL20.GL_FRAGMENT_SHADER, "mcoo_bloom_mask.fsh", FRAGMENT_SHADER);
            program = linkProgram("mcoo_bloom_mask", vertexShader, fragmentShader);
            uniformViewProj = GlStateManager._glGetUniformLocation(program, "uViewProj");
            uniformBlockAtlas = GlStateManager._glGetUniformLocation(program, "uBlockAtlas");
            uniformSceneDepth = GlStateManager._glGetUniformLocation(program, "uSceneDepth");
            uniformFullDepth = GlStateManager._glGetUniformLocation(program, "uFullDepth");
            uniformVoxelTex = GlStateManager._glGetUniformLocation(program, "uVoxelTex");
            uniformInvProj = GlStateManager._glGetUniformLocation(program, "uInvProj");
            uniformInvView = GlStateManager._glGetUniformLocation(program, "uInvView");
            uniformHasVoxelGrid = GlStateManager._glGetUniformLocation(program, "uHasVoxelGrid");
            uniformCamMinusVoxelMin = GlStateManager._glGetUniformLocation(program, "uCamMinusVoxelMin");
            uniformVoxelSize = GlStateManager._glGetUniformLocation(program, "uVoxelSize");
            uniformTexelBase = GlStateManager._glGetUniformLocation(program, "uTexelBase");
            uniformMaskResolution = GlStateManager._glGetUniformLocation(program, "uMaskResolution");
            uniformReverseZ = GlStateManager._glGetUniformLocation(program, "uReverseZ");
            uniformDepthTolerance = GlStateManager._glGetUniformLocation(program, "uDepthTolerance");
            uniformHdrGain = GlStateManager._glGetUniformLocation(program, "uHdrGain");
            if (program <= 0 || uniformViewProj < 0 || uniformBlockAtlas < 0 || uniformSceneDepth < 0
                    || uniformFullDepth < 0 || uniformVoxelTex < 0 || uniformInvProj < 0
                    || uniformInvView < 0 || uniformHasVoxelGrid < 0 || uniformCamMinusVoxelMin < 0
                    || uniformVoxelSize < 0 || uniformTexelBase < 0 || uniformMaskResolution < 0
                    || uniformReverseZ < 0 || uniformDepthTolerance < 0 || uniformHdrGain < 0) {
                throw new IllegalStateException("EmissionMaskRenderer uniform/program 缺失");
            }

            vao = GlStateManager._glGenVertexArrays();
            vbo = GlStateManager._glGenBuffers();
            if (vao <= 0 || vbo <= 0) {
                throw new IllegalStateException("EmissionMaskRenderer VAO/VBO 创建失败");
            }
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            int stride = IrisBloomCollector.FLOATS_PER_VERTEX * Float.BYTES;
            GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false, stride, 0L);
            GlStateManager._vertexAttribPointer(1, 2, GL11.GL_FLOAT, false, stride, 3L * Float.BYTES);
            GlStateManager._vertexAttribPointer(2, 3, GL11.GL_FLOAT, false, stride, 5L * Float.BYTES);
            GlStateManager._vertexAttribPointer(3, 1, GL11.GL_FLOAT, false, stride, 8L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(0);
            GlStateManager._enableVertexAttribArray(1);
            GlStateManager._enableVertexAttribArray(2);
            GlStateManager._enableVertexAttribArray(3);
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);

            // ---- Round 2B: untextured solid emission (aircraft lamp lenses) ----
            int solidVertex = compileShader(GL20.GL_VERTEX_SHADER, "mcoo_bloom_solid.vsh", SOLID_VERTEX_SHADER);
            int solidFragment = compileShader(GL20.GL_FRAGMENT_SHADER, "mcoo_bloom_solid.fsh", SOLID_FRAGMENT_SHADER);
            solidProgram = linkProgram("mcoo_bloom_solid", solidVertex, solidFragment);
            solidUniformViewProj = GlStateManager._glGetUniformLocation(solidProgram, "uViewProj");
            solidUniformSceneDepth = GlStateManager._glGetUniformLocation(solidProgram, "uSceneDepth");
            solidUniformInvProj = GlStateManager._glGetUniformLocation(solidProgram, "uInvProj");
            solidUniformMaskResolution = GlStateManager._glGetUniformLocation(solidProgram, "uMaskResolution");
            solidUniformReverseZ = GlStateManager._glGetUniformLocation(solidProgram, "uReverseZ");
            solidUniformDepthTolerance = GlStateManager._glGetUniformLocation(solidProgram, "uDepthTolerance");
            solidUniformHdrGain = GlStateManager._glGetUniformLocation(solidProgram, "uHdrGain");
            if (solidProgram <= 0 || solidUniformViewProj < 0 || solidUniformSceneDepth < 0
                    || solidUniformInvProj < 0 || solidUniformMaskResolution < 0
                    || solidUniformReverseZ < 0 || solidUniformDepthTolerance < 0
                    || solidUniformHdrGain < 0) {
                throw new IllegalStateException("EmissionMaskRenderer solid uniform/program 缺失");
            }
            solidVao = GlStateManager._glGenVertexArrays();
            solidVbo = GlStateManager._glGenBuffers();
            if (solidVao <= 0 || solidVbo <= 0) {
                throw new IllegalStateException("EmissionMaskRenderer solid VAO/VBO 创建失败");
            }
            int solidStride = SOLID_FLOATS_PER_VERTEX * Float.BYTES;
            GlStateManager._glBindVertexArray(solidVao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, solidVbo);
            GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false, solidStride, 0L);
            GlStateManager._vertexAttribPointer(1, 3, GL11.GL_FLOAT, false, solidStride, 3L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(0);
            GlStateManager._enableVertexAttribArray(1);
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);

            initialized = true;
            LOGGER.info("[clair_de_mcoo] EmissionMaskRenderer: 真实模型轮廓 Mask 程序编译完成 "
                    + "(program={}, vao={}, vbo={}) + 纯色发光面程序 (program={}, vao={}, vbo={})",
                    program, vao, vbo, solidProgram, solidVao, solidVbo);
            return true;
        } catch (Throwable throwable) {
            failed = true;
            LOGGER.error("[clair_de_mcoo] EmissionMaskRenderer 初始化失败，Bloom 停用", throwable);
            destroy();
            return false;
        }
    }

    /**
     * 绘制本帧全部候选到 {@link IrisRenderTargets#emissionMaskFbo()}。
     *
     * @param viewProjection   相机相对顶点 → clip
     * @param inverseProjection 用于片段里反投影深度
     * @param sceneDepthId     Iris depthtex1/depthtex0 的 GL 纹理 id
     * @param blockAtlasId     方块图集 GL 纹理 id
     */
    public boolean render(IrisRenderTargets targets, float[] mesh, int meshFloatCount, int vertexCount,
                          float[] solidMesh, int solidFloatCount, int solidVertexCount,
                          Matrix4f viewProjection, Matrix4f inverseProjection, Matrix4f inverseView, Vec3 eye,
                          int sceneDepthId, int fullDepthId, int blockAtlasId, GpuVoxelGrid voxelGrid,
                          boolean reverseZ, float hdrGain) {
        boolean hasTextured = meshFloatCount > 0 && vertexCount > 0;
        boolean hasSolid = solidFloatCount > 0 && solidVertexCount > 0;
        if (targets == null || (!hasTextured && !hasSolid)) {
            return false;
        }
        if (!ensureInitialized()) {
            return false;
        }
        int width = targets.emissionMaskWidth();
        int height = targets.emissionMaskHeight();
        if (width <= 0 || height <= 0) {
            return false;
        }
        if (hasTextured) {
            if (uploadBuffer.capacity() < meshFloatCount) {
                uploadBuffer = BufferUtils.createFloatBuffer(Math.max(meshFloatCount, 8192));
            }
            uploadBuffer.clear();
            uploadBuffer.put(mesh, 0, meshFloatCount);
            uploadBuffer.flip();
        }
        if (hasSolid) {
            if (solidUploadBuffer.capacity() < solidFloatCount) {
                solidUploadBuffer = BufferUtils.createFloatBuffer(Math.max(solidFloatCount, 8192));
            }
            solidUploadBuffer.clear();
            solidUploadBuffer.put(solidMesh, 0, solidFloatCount);
            solidUploadBuffer.flip();
        }

        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, targets.emissionMaskFbo());
            GlStateManager._viewport(0, 0, width, height);
            GlStateManager._disableScissorTest();
            GlStateManager._colorMask(0, 0xF);
            GlStateManager._depthMask(true);
            GlStateManager._enableDepthTest();
            // 本地 Emission Mask FBO 使用标准 Forward-Z 投影（uViewProj），深度测试恒用 GL_LEQUAL / 1.0；
            // reverseZ 仅表示 Iris 场景深度纹理（depthtex0/1）的反转约定（Iris 1.11.4+）。
            GlStateManager._depthFunc(GL11.GL_LEQUAL);
            GlStateManager._disableBlend(0);
            GlStateManager._disableCull();

            GL11.glClearColor(0.0F, 0.0F, 0.0F, 0.0F);
            GL11.glClearDepth(1.0);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);

            // 场景深度 -> unit 0（先绑 0 再绑目标，绕开 GlStateManager 绑定缓存）
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(sceneDepthId);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL30.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL30.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL30.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);

            // 方块图集 -> unit 1 (Round 2B: may be -1 when only solid lamp faces are drawn;
            // binding a negative name is GL_INVALID_OPERATION, so skip the bind entirely).
            GlStateManager._activeTexture(GL13.GL_TEXTURE1);
            GlStateManager._bindTexture(0);
            if (blockAtlasId > 0) {
                GlStateManager._bindTexture(blockAtlasId);
                GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
                GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL30.GL_CLAMP_TO_EDGE);
                GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL30.GL_CLAMP_TO_EDGE);
            }

            // 完整深度 (depthtex0, 含玩家实体) -> unit 2
            GlStateManager._activeTexture(GL13.GL_TEXTURE2);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(fullDepthId > 0 ? fullDepthId : sceneDepthId);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL30.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL30.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL30.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);

            // 3D 体素网格 -> unit 5（用于区分玻璃/水与半透明玩家实体）
            boolean voxelReady = voxelGrid != null && voxelGrid.isReady() && eye != null;
            if (voxelReady) {
                GlStateManager._activeTexture(GL13.GL_TEXTURE5);
                GL11.glBindTexture(GL12.GL_TEXTURE_3D, voxelGrid.textureId());
            }
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);

            if (hasTextured) {
            GlStateManager._glUseProgram(program);
            uploadMatrix(uniformViewProj, viewProjection);
            uploadMatrix(uniformInvProj, inverseProjection);
            uploadMatrix(uniformInvView, inverseView);
            GlStateManager._glUniform1i(uniformBlockAtlas, 1);
            GlStateManager._glUniform1i(uniformSceneDepth, 0);
            GlStateManager._glUniform1i(uniformFullDepth, 2);
            GlStateManager._glUniform1i(uniformVoxelTex, 5);
            GlStateManager._glUniform1i(uniformHasVoxelGrid, voxelReady ? 1 : 0);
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
            GL20.glUniform2f(uniformMaskResolution, (float) width, (float) height);
            GL20.glUniform1i(uniformReverseZ, reverseZ ? 1 : 0);
            GL20.glUniform1f(uniformDepthTolerance, DEPTH_TOLERANCE);
            GL20.glUniform1f(uniformHdrGain, hdrGain);

            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, uploadBuffer, GL15.GL_STREAM_DRAW);
            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, vertexCount);

            if (!loggedFirstDraw) {
                loggedFirstDraw = true;
                LOGGER.info("[clair_de_mcoo] Bloom Emission Mask 已激活：{} 个候选 / {} 个三角形，"
                                + "目标={}x{} RGBA16F+depth，blockAtlas={}，sceneDepth={}，reverseZ={}，"
                                + "depthTolerance={}，hdrGain={}",
                        IrisBloomCollector.size(), vertexCount / 3, width, height, blockAtlasId,
                        sceneDepthId, reverseZ, DEPTH_TOLERANCE, hdrGain);
            }
            }
            if (hasSolid) {
                // Round 2B: aircraft lamp lenses (untextured pure-colour emission).
                // Use unit 2 (depthtex0) so aircraft hull & players always occlude lamp lenses.
                GlStateManager._glUseProgram(solidProgram);
                uploadMatrix(solidUniformViewProj, viewProjection);
                uploadMatrix(solidUniformInvProj, inverseProjection);
                GlStateManager._glUniform1i(solidUniformSceneDepth, 2);
                GL20.glUniform2f(solidUniformMaskResolution, (float) width, (float) height);
                GL20.glUniform1i(solidUniformReverseZ, reverseZ ? 1 : 0);
                GL20.glUniform1f(solidUniformDepthTolerance, DEPTH_TOLERANCE);
                GL20.glUniform1f(solidUniformHdrGain, hdrGain);

                GlStateManager._glBindVertexArray(solidVao);
                GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, solidVbo);
                GL15.glBufferData(GL15.GL_ARRAY_BUFFER, solidUploadBuffer, GL15.GL_STREAM_DRAW);
                GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, solidVertexCount);

                if (!loggedFirstSolidDraw) {
                    loggedFirstSolidDraw = true;
                    LOGGER.info("[clair_de_mcoo] Bloom solid lamp faces active: {} triangles, "
                                    + "target={}x{}, sceneDepth={}, reverseZ={}, hdrGain={}",
                            solidVertexCount / 3, width, height, sceneDepthId, reverseZ, hdrGain);
                }
            }
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("[clair_de_mcoo] Bloom Emission Mask 绘制失败（已捕获）", throwable);
            return false;
        } finally {
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            GlStateManager._glUseProgram(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE5);
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE2);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE1);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._colorMask(0, 0xF);
            GlStateManager._depthMask(true);
            GlStateManager._enableDepthTest();
            GlStateManager._depthFunc(reverseZ ? GL11.GL_GEQUAL : GL11.GL_LEQUAL);
            GlStateManager._disableBlend(0);
            GlStateManager._enableCull();
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
        }
    }

    private void uploadMatrix(int location, Matrix4f matrix) {
        if (location < 0) {
            return;
        }
        matrixBuffer.clear();
        matrix.get(matrixBuffer);
        GL20.glUniformMatrix4fv(location, false, matrixBuffer);
    }

    private static int compileShader(int type, String label, String source) {
        int shader = GlStateManager.glCreateShader(type);
        GlStateManager.glShaderSource(shader, source);
        GlStateManager.glCompileShader(shader);
        if (GlStateManager.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) == 0) {
            String log = GlStateManager.glGetShaderInfoLog(shader, 8192);
            GlStateManager.glDeleteShader(shader);
            throw new IllegalStateException(label + " 编译失败: " + log);
        }
        return shader;
    }

    private static int linkProgram(String label, int vertexShader, int fragmentShader) {
        int linked = GlStateManager.glCreateProgram();
        GlStateManager.glAttachShader(linked, vertexShader);
        GlStateManager.glAttachShader(linked, fragmentShader);
        GlStateManager.glLinkProgram(linked);
        GlStateManager.glDeleteShader(vertexShader);
        GlStateManager.glDeleteShader(fragmentShader);
        if (GlStateManager.glGetProgrami(linked, GL20.GL_LINK_STATUS) == 0) {
            String log = GlStateManager.glGetProgramInfoLog(linked, 8192);
            GlStateManager.glDeleteProgram(linked);
            throw new IllegalStateException(label + " 链接失败: " + log);
        }
        return linked;
    }

    public void destroy() {
        if (program != -1) {
            try {
                GlStateManager.glDeleteProgram(program);
            } catch (Throwable ignored) {
                // GL 上下文可能已经销毁
            }
            program = -1;
        }
        if (solidProgram != -1) {
            try {
                GlStateManager.glDeleteProgram(solidProgram);
            } catch (Throwable ignored) {
                // GL 上下文可能已经销毁
            }
            solidProgram = -1;
        }
        if (solidVbo != -1) {
            try {
                GlStateManager._glDeleteBuffers(solidVbo);
            } catch (Throwable ignored) {
                // GL 上下文可能已经销毁
            }
            solidVbo = -1;
        }
        if (solidVao != -1) {
            try {
                GL30.glDeleteVertexArrays(solidVao);
            } catch (Throwable ignored) {
                // GL 上下文可能已经销毁
            }
            solidVao = -1;
        }
        solidUniformViewProj = -1;
        solidUniformSceneDepth = -1;
        solidUniformInvProj = -1;
        solidUniformMaskResolution = -1;
        solidUniformReverseZ = -1;
        solidUniformDepthTolerance = -1;
        solidUniformHdrGain = -1;
        loggedFirstSolidDraw = false;
        solidUploadBuffer = BufferUtils.createFloatBuffer(0);
        if (vbo != -1) {
            try {
                GlStateManager._glDeleteBuffers(vbo);
            } catch (Throwable ignored) {
                // GL 上下文可能已经销毁
            }
            vbo = -1;
        }
        if (vao != -1) {
            try {
                GL30.glDeleteVertexArrays(vao);
            } catch (Throwable ignored) {
                // GL 上下文可能已经销毁
            }
            vao = -1;
        }
        uniformViewProj = -1;
        uniformBlockAtlas = -1;
        uniformSceneDepth = -1;
        uniformInvProj = -1;
        uniformMaskResolution = -1;
        uniformReverseZ = -1;
        uniformDepthTolerance = -1;
        uniformHdrGain = -1;
        initialized = false;
        failed = false;
        loggedFirstDraw = false;
        uploadBuffer = BufferUtils.createFloatBuffer(0);
    }
}
