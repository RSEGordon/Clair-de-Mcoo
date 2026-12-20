package dev.mcoo.irisaddon;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.textures.GpuTexture;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.RenderTargets;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.FloatBuffer;

/**
 * 飞机灯罩自发光 Pass（Round 2B）。
 *
 * <p>{@code renderLampFaces} 给出的每个 4 顶点 {@code BBFace} 都已经在 {@link FlyMeLightBridge}
 * 里乘过 {@code poseMatrix}（相机相对坐标）并带上纯色 {@code rgb × clamp(brightness)}。
 * 本 Pass 把这些真实三角面画到最终画面：</p>
 * <ul>
 *   <li>用 {@code depthtex0} 做深度贴合：只有真正露在表面的灯罩像素才亮，
 *       被机身/机翼挡住的灯罩面 100% 丢弃（不会浮在模型外面）；</li>
 *   <li>Screen Blend 只加光、不产生黑边；颜色写掩码 {@code 0x7}；</li>
 *   <li>同一份顶点流还会被 {@link EmissionMaskRenderer} 的纯色发光路径喂进 HDR Bloom，
 *       让机翼灯罩与驾驶室发光面自然带上光晕。</li>
 * </ul>
 */
public final class IrisLampFaceRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger(McooLightIrisAddon.MOD_ID);

    private static final int FLOATS_PER_VERTEX = IrisLampFaceCollector.FLOATS_PER_VERTEX;
    /** 灯罩面与不透明深度的贴合基准上限（格）；片元内按距离自适应收紧，防止薄翼子板透光。 */
    private static final float DEPTH_TOLERANCE = 0.045F;
    /** 灯罩自发光在最终画面上的增益（另有一套 HDR Bloom 增益，避免双重过曝）。 */
    private static final float SCREEN_GAIN = 1.35F;

    private static final String VERTEX_SHADER = """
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

    private static final String FRAGMENT_SHADER = """
            #version 330 core

            in vec3 vColor;
            in float vLinearZ;
            out vec4 fragColor;

            uniform sampler2D uSceneDepth;
            uniform mat4 uInvProj;
            uniform vec2 uResolution;
            uniform int uReverseZ;
            uniform float uTolerance;
            uniform float uGain;
            uniform int uPhoto;

            float linearViewZ(vec2 ndcXY, float ndcZ) {
                vec4 view = uInvProj * vec4(ndcXY, ndcZ, 1.0);
                if (abs(view.w) < 1.0e-6) {
                    return -1.0;
                }
                return -(view.z / view.w);
            }

            void main() {
                vec2 screenUv = gl_FragCoord.xy / uResolution;
                float sceneDepth = texture(uSceneDepth, screenUv).r;
                float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
                if (abs(sceneDepth - farValue) > 1.0e-7) {
                    vec2 ndcXY = screenUv * 2.0 - 1.0;
                    float sceneNdcZ = (uReverseZ != 0)
                            ? (1.0 - sceneDepth) * 2.0 - 1.0
                            : sceneDepth * 2.0 - 1.0;
                    float sceneLinearZ = linearViewZ(ndcXY, sceneNdcZ);
                    // 按距离自适应收紧贴合容差（近距 0.006~0.012 格），既防露面 Z-fighting 又杜绝薄翼子板透出内部尾灯
                    float tol = clamp(vLinearZ * 0.0025, 0.006, uTolerance);
                    if (sceneLinearZ > 0.0 && vLinearZ > sceneLinearZ + tol) {
                        discard;
                    }
                }

                vec3 col = vColor * uGain;
                if (uPhoto != 0) {
                    fragColor = vec4(max(col * 1.35, vec3(0.0)), 0.0);
                    return;
                }
                col = 1.0 - exp(-col * 1.35);
                col = min(col, vec3(0.94));
                if (max(max(col.r, col.g), col.b) < 1.0e-4) {
                    discard;
                }
                fragColor = vec4(col, 0.0);
            }
            """;

    private int program = -1;
    private int vao = -1;
    private int vbo = -1;
    private boolean initialized;
    private boolean failed;

    private int uniformViewProj = -1;
    private int uniformSceneDepth = -1;
    private int uniformInvProj = -1;
    private int uniformResolution = -1;
    private int uniformReverseZ = -1;
    private int uniformTolerance = -1;
    private int uniformGain = -1;
    private int uniformPhoto;

    private FloatBuffer uploadBuffer = BufferUtils.createFloatBuffer(0);
    private final FloatBuffer matrixBuffer = BufferUtils.createFloatBuffer(16);

    private boolean loggedFirstDraw;
    private boolean loggedDepthUnavailable;
    private boolean loggedGlError;

    public boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            int vertexShader = compileShader(GL20.GL_VERTEX_SHADER, "mcoo_iris_lampface.vsh", VERTEX_SHADER);
            int fragmentShader = compileShader(GL20.GL_FRAGMENT_SHADER, "mcoo_iris_lampface.fsh", FRAGMENT_SHADER);
            program = linkProgram("mcoo_iris_lampface", vertexShader, fragmentShader);
            uniformViewProj = GlStateManager._glGetUniformLocation(program, "uViewProj");
            uniformSceneDepth = GlStateManager._glGetUniformLocation(program, "uSceneDepth");
            uniformInvProj = GlStateManager._glGetUniformLocation(program, "uInvProj");
            uniformResolution = GlStateManager._glGetUniformLocation(program, "uResolution");
            uniformReverseZ = GlStateManager._glGetUniformLocation(program, "uReverseZ");
            uniformTolerance = GlStateManager._glGetUniformLocation(program, "uTolerance");
            uniformGain = GlStateManager._glGetUniformLocation(program, "uGain");
            uniformPhoto = GlStateManager._glGetUniformLocation(program, "uPhoto");
            if (program <= 0 || uniformViewProj < 0 || uniformSceneDepth < 0 || uniformInvProj < 0
                    || uniformResolution < 0 || uniformReverseZ < 0 || uniformTolerance < 0
                    || uniformGain < 0) {
                throw new IllegalStateException("IrisLampFaceRenderer uniform/program 缺失");
            }
            vao = GlStateManager._glGenVertexArrays();
            vbo = GlStateManager._glGenBuffers();
            if (vao <= 0 || vbo <= 0) {
                throw new IllegalStateException("IrisLampFaceRenderer VAO/VBO 创建失败");
            }
            int stride = FLOATS_PER_VERTEX * Float.BYTES;
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false, stride, 0L);
            GlStateManager._vertexAttribPointer(1, 3, GL11.GL_FLOAT, false, stride, 3L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(0);
            GlStateManager._enableVertexAttribArray(1);
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            initialized = true;
            LOGGER.info("[clair_de_mcoo] IrisLampFaceRenderer: 灯罩自发光程序编译完成 "
                    + "(program={}, vao={}, vbo={}, tolerance={})", program, vao, vbo, DEPTH_TOLERANCE);
            return true;
        } catch (Throwable throwable) {
            failed = true;
            LOGGER.error("[clair_de_mcoo] IrisLampFaceRenderer 初始化失败，灯罩自发光停用", throwable);
            destroy();
            return false;
        }
    }

    public void render(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets) {
        if (!IrisLampFaceCollector.hasGeometry() || pipeline == null || renderTargets == null) {
            return;
        }
        if (!IrisAddonConfig.flymeEnabled() || !ensureInitialized()) {
            IrisLampFaceCollector.clear();
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.gameRenderer == null) {
            IrisLampFaceCollector.clear();
            return;
        }
        RenderTarget mainTarget = minecraft.gameRenderer.mainRenderTarget();
        Camera camera = minecraft.gameRenderer.mainCamera();
        if (mainTarget == null || camera == null || mainTarget.width <= 0 || mainTarget.height <= 0) {
            IrisLampFaceCollector.clear();
            return;
        }
        int width = mainTarget.width;
        int height = mainTarget.height;
        RenderTargets targets = IrisPipelineAccess.renderTargets(pipeline);
        if (targets == null) {
            IrisLampFaceCollector.clear();
            return;
        }
        // 优先采样 depthtex1（不透明深度）：透明灯壳玻璃不挡内部发光灯芯，实心铁皮翼子板与墙体严格挡光
        GpuTexture depthTexture = targets.getDepthTextureNoTranslucents();
        if (depthTexture == null || depthTexture.isClosed()) {
            depthTexture = targets.getDepthTexture();
        }
        if (!(depthTexture instanceof GlTexture glDepth) || glDepth.glId() <= 0 || depthTexture.isClosed()) {
            if (!loggedDepthUnavailable) {
                loggedDepthUnavailable = true;
                LOGGER.warn("[clair_de_mcoo] IrisLampFaceRenderer: 深度纹理不可用: {}",
                        IrisPipelineAccess.describeTexture(depthTexture));
            }
            IrisLampFaceCollector.clear();
            return;
        }
        int depthId = glDepth.glId();

        Matrix4fc projection = IrisPipelineAccess.projection();
        boolean reverseZ = IrisPipelineAccess.reverseZ(pipeline);
        if (projection == null || !finite(projection)) {
            projection = fallbackProjection(camera, width, height);
            reverseZ = false;
        }
        Matrix4f inverseProjection;
        try {
            inverseProjection = new Matrix4f(projection).invert();
        } catch (Throwable throwable) {
            IrisLampFaceCollector.clear();
            return;
        }
        Matrix4f viewProjection = new Matrix4f(projection)
                .mul(IrisPipelineAccess.viewMatrix(camera));

        int floatCount = IrisLampFaceCollector.meshFloatCount();
        int vertexCount = IrisLampFaceCollector.vertexCount();
        if (uploadBuffer.capacity() < floatCount) {
            uploadBuffer = BufferUtils.createFloatBuffer(Math.max(floatCount, 1024));
        }
        uploadBuffer.clear();
        uploadBuffer.put(IrisLampFaceCollector.mesh(), 0, floatCount);
        uploadBuffer.flip();

        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        GlFramebuffer screenTarget = renderTargets.screenFramebuffer();
        if (screenTarget == null) {
            IrisLampFaceCollector.clear();
            return;
        }
        try {
            IrisPipelineAccess.forceBindFramebuffer(screenTarget);
            GlStateManager._viewport(0, 0, width, height);
            GlStateManager._disableScissorTest();

            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(depthId);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL30.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);

            GlStateManager._colorMask(0, 0x7);
            GlStateManager._disableDepthTest();
            GlStateManager._depthMask(false);
            GlStateManager._disableCull();
            GlStateManager._enableBlend(0);
            GlStateManager._blendFuncSeparate(
                    GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR,
                    GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR);

            GlStateManager._glUseProgram(program);
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, uploadBuffer, GL15.GL_STREAM_DRAW);

            matrixBuffer.clear();
            viewProjection.get(matrixBuffer);
            GL20.glUniformMatrix4fv(uniformViewProj, false, matrixBuffer);
            matrixBuffer.clear();
            inverseProjection.get(matrixBuffer);
            GL20.glUniformMatrix4fv(uniformInvProj, false, matrixBuffer);
            GL20.glUniform1i(uniformSceneDepth, 0);
            GL20.glUniform2f(uniformResolution, (float) width, (float) height);
            GL20.glUniform1i(uniformReverseZ, reverseZ ? 1 : 0);
            GL20.glUniform1f(uniformTolerance, DEPTH_TOLERANCE);
            GL20.glUniform1f(uniformGain, SCREEN_GAIN);

            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, vertexCount);
            var scene = HdrPhotoFrame.scene();
            if (scene != null) scene.draw(uniformPhoto, 1, vertexCount);

            int glError = IrisPipelineAccess.drainGlErrors();
            if (glError != 0 && !loggedGlError) {
                loggedGlError = true;
                LOGGER.warn("[clair_de_mcoo] IrisLampFaceRenderer 产生 GL 错误：0x{}",
                        Integer.toHexString(glError));
            }
            if (!loggedFirstDraw) {
                loggedFirstDraw = true;
                LOGGER.info("[clair_de_mcoo] 飞机灯罩自发光 Pass 已激活：quads={} vertices={} "
                                + "depthSource=depthtex0(id={}) target={}x{} reverseZ={} tolerance={} gain={}",
                        IrisLampFaceCollector.quadCount(), vertexCount, depthId, width, height,
                        reverseZ, DEPTH_TOLERANCE, SCREEN_GAIN);
            }
        } catch (Throwable throwable) {
            LOGGER.error("[clair_de_mcoo] 飞机灯罩自发光 Pass 绘制失败（已捕获）", throwable);
        } finally {
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            GlStateManager._glUseProgram(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._colorMask(0, 0xF);
            GlStateManager._depthMask(true);
            GlStateManager._enableDepthTest();
            GlStateManager._disableBlend(0);
            GlStateManager._enableCull();
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
        }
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
        uniformSceneDepth = -1;
        uniformInvProj = -1;
        uniformResolution = -1;
        uniformReverseZ = -1;
        uniformTolerance = -1;
        uniformGain = -1;
        initialized = false;
        failed = false;
        loggedFirstDraw = false;
        loggedDepthUnavailable = false;
        loggedGlError = false;
        uploadBuffer = BufferUtils.createFloatBuffer(0);
    }
}
