package dev.mcoo.irisaddon;

import java.nio.FloatBuffer;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.textures.GpuTexture;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.RenderTargets;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3fc;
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
 * Phase 1 验证专用探针（默认关闭，仅 {@code -Dmcoo.iris.probe=true} 激活）。
 *
 * <p>两个探针都在 {@code FinalPassRenderer.renderFinalPass()} <b>之后</b>、
 * HUD/GUI 之前执行，输出目标统一是
 * {@code Minecraft#gameRenderer.mainRenderTarget().getColorTexture()}：</p>
 * <ul>
 *   <li>{@link #render3d}：世界空间 2x2 条纹板。深度遮挡<b>不做硬件深度测试</b>，
 *       而是把 Iris 的 {@code depthtex1}（不透明深度）绑定到 {@code uSceneDepth}，
 *       在 fragment shader 里比较 {@code gl_FragCoord.z} 后 discard。这样 FBO 只挂
 *       主渲染目标的颜色附件，完全避开 render-scale / 分辨率缩放导致的 FBO incomplete；</li>
 *   <li>{@link #renderScreenOverlay}：右上角 48x48 青色指示块。</li>
 * </ul>
 *
 * <p>Iris 只把 colortex 暴露成 GL 纹理 id，深度纹理也是 {@link GlTexture}，因此这条
 * 路径用裸 GL + 最小 GLSL 程序绘制；所有状态修改都走 {@code GlStateManager}，
 * 绘制结束后统一恢复。</p>
 */
public final class IrisProbePass {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcoo_light_iris_addon/probe");

    private static final String VERTEX_3D = """
            #version 330 core
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec2 aUV;
            uniform mat4 uMVP;
            out vec2 vUV;
            void main() {
                vUV = aUV;
                gl_Position = uMVP * vec4(aPos, 1.0);
            }
            """;

    private static final String FRAGMENT_3D = """
            #version 330 core
            in vec2 vUV;
            out vec4 fragColor;
            uniform sampler2D uSceneDepth;
            uniform vec2 uResolution;
            uniform int uReverseZ;
            void main() {
                // 用 Iris 的不透明场景深度做遮挡（替代 FBO 挂载硬件深度）。
                vec2 screenUv = gl_FragCoord.xy / uResolution;
                float sceneDepth = texture(uSceneDepth, screenUv).r;
                float fragDepth = gl_FragCoord.z;
                if (uReverseZ != 0) {
                    // Reverse-Z: 近=1, 远=0；fragment 比场景更远时 discard。
                    if (fragDepth < sceneDepth) discard;
                } else {
                    // Standard-Z: 近=0, 远=1；fragment 比场景更远时 discard。
                    if (fragDepth > sceneDepth) discard;
                }

                float stripe = step(0.5, fract(vUV.x * 6.0));
                vec3 magenta = vec3(1.0, 0.05, 0.85);
                vec3 cyan    = vec3(0.0, 1.0, 1.0);
                vec3 color   = mix(magenta, cyan, stripe);

                float edge = max(abs(vUV.x - 0.5), abs(vUV.y - 0.5)) * 2.0;
                float border = step(0.96, edge);
                color = mix(color, vec3(1.0), border * 0.9);

                float alpha = mix(0.82, 0.95, border);
                fragColor = vec4(color, alpha);
            }
            """;

    private static final String VERTEX_SCREEN = """
            #version 330 core
            uniform vec2 uResolution;
            out vec2 vScreen;
            void main() {
                vec2 p = vec2(gl_VertexID == 1 ? 3.0 : -1.0,
                              gl_VertexID == 2 ? 3.0 : -1.0);
                vScreen = (p * 0.5 + 0.5) * uResolution;
                gl_Position = vec4(p, 0.0, 1.0);
            }
            """;

    private static final String FRAGMENT_SCREEN = """
            #version 330 core
            in vec2 vScreen;
            out vec4 fragColor;
            uniform vec4 uRect;    // x, y, width, height (pixels, bottom-left origin)
            uniform vec4 uColorA;  // bright cyan
            uniform vec4 uColorB;  // dark cyan
            void main() {
                vec2 rel = (vScreen - uRect.xy) / uRect.zw;
                if (rel.x < 0.0 || rel.y < 0.0 || rel.x > 1.0 || rel.y > 1.0) {
                    discard;
                }
                float border = 0.0;
                if (rel.x < 0.08 || rel.x > 0.92 || rel.y < 0.08 || rel.y > 0.92) {
                    border = 1.0;
                }
                vec3 color = mix(uColorB.rgb, uColorA.rgb, rel.y);
                color = mix(color, vec3(1.0), border * 0.85);
                float alpha = mix(uColorA.a, 0.92, border);
                fragColor = vec4(color, alpha);
            }
            """;

    private int program3d = -1;
    private int programScreen = -1;
    private int vao3d = -1;
    private int vbo3d = -1;
    private int vaoScreen = -1;
    private int uniformMvp = -1;
    private int uniformSceneDepth = -1;
    private int uniformResolution3d = -1;
    private int uniformReverseZ = -1;
    private int uniformResolution = -1;
    private int uniformRect = -1;
    private int uniformColorA = -1;
    private int uniformColorB = -1;

    private boolean initialized;
    private boolean failed;
    private boolean logged3d;
    private boolean logged3dTarget;
    private boolean loggedOverlay;
    private boolean loggedDepthUnavailable;
    private boolean loggedFallbackProjection;
    private boolean preferSceneDepth;
    private int draw3dCount;
    private int drawOverlayCount;

    /** 已经做过 GPU 回读验证的深度纹理 GL id，避免每帧 stall。 */
    private int validatedDepthTextureId = -1;

    private final FloatBuffer vertexBuffer = BufferUtils.createFloatBuffer(6 * 5);
    private final FloatBuffer matrixBuffer = BufferUtils.createFloatBuffer(16);

    public boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            int vs3d = compileShader(GL20.GL_VERTEX_SHADER, "mcoo_probe_3d.vsh", VERTEX_3D);
            int fs3d = compileShader(GL20.GL_FRAGMENT_SHADER, "mcoo_probe_3d.fsh", FRAGMENT_3D);
            program3d = linkProgram("mcoo_probe_3d", vs3d, fs3d);
            uniformMvp = GlStateManager._glGetUniformLocation(program3d, "uMVP");
            uniformSceneDepth = GlStateManager._glGetUniformLocation(program3d, "uSceneDepth");
            uniformResolution3d = GlStateManager._glGetUniformLocation(program3d, "uResolution");
            uniformReverseZ = GlStateManager._glGetUniformLocation(program3d, "uReverseZ");

            int vsScreen = compileShader(GL20.GL_VERTEX_SHADER, "mcoo_probe_screen.vsh", VERTEX_SCREEN);
            int fsScreen = compileShader(GL20.GL_FRAGMENT_SHADER, "mcoo_probe_screen.fsh", FRAGMENT_SCREEN);
            programScreen = linkProgram("mcoo_probe_screen", vsScreen, fsScreen);
            uniformResolution = GlStateManager._glGetUniformLocation(programScreen, "uResolution");
            uniformRect = GlStateManager._glGetUniformLocation(programScreen, "uRect");
            uniformColorA = GlStateManager._glGetUniformLocation(programScreen, "uColorA");
            uniformColorB = GlStateManager._glGetUniformLocation(programScreen, "uColorB");

            vao3d = GlStateManager._glGenVertexArrays();
            vbo3d = GlStateManager._glGenBuffers();
            vaoScreen = GlStateManager._glGenVertexArrays();

            if (program3d <= 0 || programScreen <= 0 || vao3d <= 0 || vbo3d <= 0 || vaoScreen <= 0) {
                throw new IllegalStateException("探针 GL 对象创建失败");
            }
            if (uniformSceneDepth < 0 || uniformResolution3d < 0 || uniformReverseZ < 0) {
                throw new IllegalStateException("3D 探针 shader 缺少深度比较 uniform: uSceneDepth="
                        + uniformSceneDepth + " uResolution=" + uniformResolution3d + " uReverseZ=" + uniformReverseZ);
            }
            initialized = true;
            LOGGER.info("[mcoo_light_iris_addon/probe] IrisProbePass: GLSL 探针程序编译完成 (3d={}, screen={}); uniforms 3d uMVP={} uSceneDepth={} uResolution={} uReverseZ={}, screen uResolution={} uRect={} uColorA={} uColorB={}",
                    program3d, programScreen, uniformMvp, uniformSceneDepth, uniformResolution3d, uniformReverseZ,
                    uniformResolution, uniformRect, uniformColorA, uniformColorB);
            return true;
        } catch (Throwable throwable) {
            failed = true;
            LOGGER.error("[mcoo_light_iris_addon/probe] IrisProbePass: 探针程序初始化失败，后续不再尝试", throwable);
            destroy();
            return false;
        }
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
        int program = GlStateManager.glCreateProgram();
        GlStateManager.glAttachShader(program, vertexShader);
        GlStateManager.glAttachShader(program, fragmentShader);
        GlStateManager.glLinkProgram(program);
        GlStateManager.glDeleteShader(vertexShader);
        GlStateManager.glDeleteShader(fragmentShader);
        if (GlStateManager.glGetProgrami(program, GL20.GL_LINK_STATUS) == 0) {
            String log = GlStateManager.glGetProgramInfoLog(program, 8192);
            GlStateManager.glDeleteProgram(program);
            throw new IllegalStateException(label + " 链接失败: " + log);
        }
        return program;
    }

    /**
     * 3D 场景探针：世界空间里相机前方 3.5 格的 2x2 条纹板。
     *
     * <p>输出到 {@code mainRenderTarget} 颜色附件；深度遮挡在 fragment shader 里用
     * {@code uSceneDepth} 采样 Iris 不透明深度完成，硬件深度测试关闭、深度写关闭。</p>
     */
    public void render3d(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets) {
        if (!ensureInitialized()) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.gameRenderer == null) {
            return;
        }
        RenderTarget mainTarget = minecraft.gameRenderer.mainRenderTarget();
        if (mainTarget == null) {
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

        Camera camera = minecraft.gameRenderer.mainCamera();
        if (camera == null) {
            return;
        }
        Matrix4fc projection = IrisPipelineAccess.projection();
        if (projection == null || !finite(projection)) {
            projection = fallbackProjection(camera, width, height);
            if (!loggedFallbackProjection) {
                loggedFallbackProjection = true;
                LOGGER.warn("[mcoo_light_iris_addon/probe] Iris 捕获的投影矩阵不可用（首帧 NaN/Inf），改用 Camera FOV 构造标准 Z 投影；后续帧仍优先使用 Iris 捕获值");
            }
        }
        boolean reverseZ = IrisPipelineAccess.reverseZ(pipeline);

        GpuTexture depthTexture = selectDepthTexture(targets);
        if (!(depthTexture instanceof GlTexture glDepth)) {
            logDepthUnavailable("深度纹理不是 GlTexture: " + IrisPipelineAccess.describeTexture(depthTexture));
            return;
        }
        int depthId = glDepth.glId();
        if (depthId <= 0) {
            logDepthUnavailable("深度纹理 GL id 无效: " + IrisPipelineAccess.describeTexture(depthTexture));
            return;
        }
        String depthSource = depthTexture == targets.getDepthTextureNoTranslucents()
                ? "depthtex1(noTranslucents)" : "depthtex0(scene)";

        Vec3 cameraPos = camera.position();
        Vector3fc forward = camera.forwardVector();
        Vector3fc up = camera.upVector();
        Vector3fc left = camera.leftVector();
        // 自己用 lookAt 构造 view：CapturedRenderingState 的 gbufferModelView 在
        // 这个时刻可能是上一帧/未初始化的值。
        Matrix4f view = new Matrix4f().lookAt(
                (float) cameraPos.x, (float) cameraPos.y, (float) cameraPos.z,
                (float) cameraPos.x + forward.x(), (float) cameraPos.y + forward.y(), (float) cameraPos.z + forward.z(),
                up.x(), up.y(), up.z());
        Matrix4f mvp = new Matrix4f(projection).mul(view);

        Vec3 eye = cameraPos;
        float distance = 8.0F;
        float half = 1.0F;
        // 抬高 1.5 格：让可见部分同时跨过天空与森林，同时保持右半被石墙深度遮挡。
        float verticalOffset = 1.5F;
        float centerX = (float) eye.x + forward.x() * distance + up.x() * verticalOffset;
        float centerY = (float) eye.y + forward.y() * distance + up.y() * verticalOffset;
        float centerZ = (float) eye.z + forward.z() * distance + up.z() * verticalOffset;

        // 相机右方向 = -left
        float rightX = -left.x();
        float rightY = -left.y();
        float rightZ = -left.z();

        float[] px = new float[4];
        float[] py = new float[4];
        float[] pz = new float[4];
        float[][][] sign = {
                {{-1, -1}, {0, 0}},
                {{1, -1}, {1, 0}},
                {{1, 1}, {1, 1}},
                {{-1, 1}, {0, 1}},
        };
        for (int i = 0; i < 4; i++) {
            float rs = sign[i][0][0] * half;
            float us = sign[i][0][1] * half;
            px[i] = centerX + rightX * rs + up.x() * us;
            py[i] = centerY + rightY * rs + up.y() * us;
            pz[i] = centerZ + rightZ * rs + up.z() * us;
        }

        vertexBuffer.clear();
        int[] order = {0, 1, 2, 2, 3, 0};
        for (int index : order) {
            vertexBuffer.put(px[index]).put(py[index]).put(pz[index]);
            vertexBuffer.put(sign[index][1][0]).put(sign[index][1][1]);
        }
        vertexBuffer.flip();

        if (!logged3d) {
            logged3d = true;
            LOGGER.info("[mcoo_light_iris_addon/probe] 3D probe setup: eye=({}, {}, {}) forward=({}, {}, {}) up=({}, {}, {}) left=({}, {}, {})",
                    eye.x, eye.y, eye.z,
                    forward.x(), forward.y(), forward.z(),
                    up.x(), up.y(), up.z(),
                    left.x(), left.y(), left.z());
            LOGGER.info("[mcoo_light_iris_addon/probe] 3D probe center=({}, {}, {}) reverseZ={} depthConvention={} depthSource={} depth={}",
                    centerX, centerY, centerZ, reverseZ,
                    IrisPipelineAccess.depthConvention(pipeline), depthSource,
                    IrisPipelineAccess.describeTexture(depthTexture));
            for (int i = 0; i < 4; i++) {
                org.joml.Vector4f clip = mvp.transform(new org.joml.Vector4f(px[i], py[i], pz[i], 1.0F));
                LOGGER.info("[mcoo_light_iris_addon/probe] 3D corner{} world=({}, {}, {}) clip=({}, {}, {}, {}) ndc=({}, {}, {})",
                        i, px[i], py[i], pz[i], clip.x, clip.y, clip.z, clip.w,
                        clip.x / clip.w, clip.y / clip.w, clip.z / clip.w);
            }
        }

        // 必须在 screenFramebuffer()（首次创建时 getStatus() 会改绑 FBO）之前读取。
        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        GlFramebuffer screenTarget = renderTargets.screenFramebuffer();
        if (screenTarget == null) {
            return;
        }
        try {
            IrisPipelineAccess.forceBindFramebuffer(screenTarget);
            GlStateManager._viewport(0, 0, width, height);
            GlStateManager._disableScissorTest();

            // Iris 深度纹理 -> GL_TEXTURE0。只挂颜色附件的 FBO 不需要深度 attachment。
            // 先绑 0 再绑目标：_bindTexture 带缓存，若 Iris 用自己的路径改过真实绑定，
            // 这个两步能让第二次一定真正执行 glBindTexture。
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(depthId);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            // 保证按普通 sampler2D 读取深度值，而不是 shadow compare 结果。
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL30.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);
            // 世界加载完成后（约 120 帧）才回读：避免把首帧/加载界面的空深度误判为“全天空”。
            if (draw3dCount == 120) {
                validateDepthTexture(depthId, depthTexture, depthSource, reverseZ);
            }

            beginProbeState(false, false, GL11.GL_LEQUAL);
            GlStateManager._glBindVertexArray(vao3d);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo3d);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, vertexBuffer, GL15.GL_DYNAMIC_DRAW);
            GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false, 5 * Float.BYTES, 0L);
            GlStateManager._vertexAttribPointer(1, 2, GL11.GL_FLOAT, false, 5 * Float.BYTES, 3L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(0);
            GlStateManager._enableVertexAttribArray(1);

            GlStateManager._glUseProgram(program3d);
            matrixBuffer.clear();
            mvp.get(matrixBuffer);
            GL20.glUniformMatrix4fv(uniformMvp, false, matrixBuffer);
            GL20.glUniform1i(uniformSceneDepth, 0);
            GL20.glUniform2f(uniformResolution3d, (float) width, (float) height);
            GL20.glUniform1i(uniformReverseZ, reverseZ ? 1 : 0);
            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 6);

            if (!logged3dTarget) {
                // 只打印一次，作为“3D 探针也写 mainRenderTarget”的实机证据。
                logged3dTarget = true;
                LOGGER.info("[mcoo_light_iris_addon/probe] 3D probe target=mainRenderTarget fbo={} color0={} status={} viewport={}x{} depthSource={} depthId={} depthFilter=NEAREST/CLAMP_TO_EDGE uReverseZ={}",
                        screenTarget.getId(), screenTarget.getColorAttachment(0), screenTarget.getStatus(),
                        width, height, depthSource, depthId, reverseZ ? 1 : 0);
            }
        } finally {
            endProbeState();
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
        }
        draw3dCount++;
        if (draw3dCount % 120 == 0) {
            LOGGER.info("[mcoo_light_iris_addon/probe] 3D probe frames={} (mainRT={}x{}, depthSource={}, depthId={}, reverseZ={}, eye=({}, {}, {}), forward=({}, {}, {}))",
                    draw3dCount, width, height, depthSource, depthId, reverseZ, eye.x, eye.y, eye.z,
                    forward.x(), forward.y(), forward.z());
        }
    }

    /**
     * 采样源优先级：Iris {@code depthtex1}（不透明深度）优先；为空或实测全 1.0 时退回
     * {@code depthtex0}（完整场景深度）。
     */
    private GpuTexture selectDepthTexture(RenderTargets targets) {
        if (!preferSceneDepth) {
            GpuTexture noTranslucents = targets.getDepthTextureNoTranslucents();
            if (noTranslucents != null && !noTranslucents.isClosed()) {
                return noTranslucents;
            }
        }
        return targets.getDepthTexture();
    }

    private void logDepthUnavailable(String reason) {
        if (loggedDepthUnavailable) {
            return;
        }
        loggedDepthUnavailable = true;
        LOGGER.warn("[mcoo_light_iris_addon/probe] 3D probe 无法取得可用深度纹理：{}", reason);
    }

    /**
     * 每个深度纹理只做一次 GPU 回读，确认 {@code depthtex1} 真的被 Iris 填充
     * （不是全为天空值），并把 min/max/非天空像素占比写进日志。
     */
    private void validateDepthTexture(int depthId, GpuTexture depth, String depthSource, boolean reverseZ) {
        if (depthId == validatedDepthTextureId) {
            return;
        }
        validatedDepthTextureId = depthId;
        int depthWidth = depth.getWidth(0);
        int depthHeight = depth.getHeight(0);
        long samples = (long) depthWidth * depthHeight;
        if (samples <= 0 || samples > 16L * 1024L * 1024L) {
            LOGGER.info("[mcoo_light_iris_addon/probe] depth validation skipped: {}x{} (samples={})", depthWidth, depthHeight, samples);
            return;
        }
        try {
            FloatBuffer buffer = BufferUtils.createFloatBuffer((int) samples);
            GL30.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, buffer);
            float min = Float.POSITIVE_INFINITY;
            float max = Float.NEGATIVE_INFINITY;
            int standardNonSky = 0;
            int reverseNonSky = 0;
            for (int i = 0; i < samples; i++) {
                float value = buffer.get(i);
                if (value < min) {
                    min = value;
                }
                if (value > max) {
                    max = value;
                }
                // Standard-Z: 天空=1.0；Reverse-Z: 天空=0.0。两种都统计，便于确认口径。
                if (value < 0.9999F) {
                    standardNonSky++;
                }
                if (value > 0.0001F) {
                    reverseNonSky++;
                }
            }
            int nonSky = reverseZ ? reverseNonSky : standardNonSky;
            LOGGER.info("[mcoo_light_iris_addon/probe] depth validation: source={} id={} label={} size={}x{} min={} max={} convention={} non-sky={}/{} ({}%), standardZ<1={} reverseZ>0={}, glError={}",
                    depthSource, depthId, depth.getLabel(), depthWidth, depthHeight, min, max,
                    reverseZ ? "REVERSE_Z" : "STANDARD_Z", nonSky, samples,
                    String.format(java.util.Locale.ROOT, "%.2f", 100.0 * nonSky / samples),
                    standardNonSky, reverseNonSky,
                    IrisPipelineAccess.drainGlErrors());
            if ("depthtex1(noTranslucents)".equals(depthSource) && nonSky == 0) {
                preferSceneDepth = true;
                validatedDepthTextureId = -1;
                LOGGER.warn("[mcoo_light_iris_addon/probe] depthtex1 回读全为天空值，下一帧起退回 depthtex0(scene)");
            }
        } catch (Throwable throwable) {
            LOGGER.warn("[mcoo_light_iris_addon/probe] depth validation 回读失败（不影响绘制，遮挡仍由 shader 采样完成）", throwable);
            LOGGER.warn("[mcoo_light_iris_addon/probe] depth validation glError={}", IrisPipelineAccess.drainGlErrors());
        }
    }

    /**
     * 屏幕空间合成探针：在 {@code FinalPassRenderer.renderFinalPass()} <b>之后</b>、
     * HUD/GUI 之前，把右上角 48x48 指示块直接写进
     * {@code gameRenderer.mainRenderTarget().getColorTexture()}。
     */
    public void renderScreenOverlay(IrisRenderTargets renderTargets) {
        if (!ensureInitialized()) {
            return;
        }
        // 必须在 screenFramebuffer()（首次创建时 getStatus() 会改绑 FBO）之前读取，
        // 否则“恢复”的是我们自己的 FBO 而不是进入本阶段时 MC / Iris 的绑定。
        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        GlFramebuffer framebuffer = renderTargets.screenFramebuffer();
        if (framebuffer == null) {
            return;
        }
        RenderTarget mainTarget = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        if (mainTarget == null) {
            return;
        }
        int width = mainTarget.width;
        int height = mainTarget.height;
        if (width <= 0 || height <= 0) {
            return;
        }

        float size = 48.0F;
        float margin = 16.0F;
        float rectX = Math.max(0.0F, width - size - margin);
        float rectY = Math.max(0.0F, height - size - margin);

        try {
            IrisPipelineAccess.forceBindFramebuffer(framebuffer);
            GlStateManager._viewport(0, 0, width, height);
            GlStateManager._disableScissorTest();

            beginProbeState(false, false, GL11.GL_LEQUAL);

            GlStateManager._glBindVertexArray(vaoScreen);
            GlStateManager._glUseProgram(programScreen);
            GL20.glUniform2f(uniformResolution, (float) width, (float) height);
            GL20.glUniform4f(uniformRect, rectX, rectY, size, size);
            GL20.glUniform4f(uniformColorA, 0.0F, 1.0F, 1.0F, 0.55F);
            GL20.glUniform4f(uniformColorB, 0.0F, 0.22F, 0.28F, 0.55F);
            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);

            if (!loggedOverlay) {
                loggedOverlay = true;
                LOGGER.info("[mcoo_light_iris_addon/probe] screen overlay setup: target=mainRenderTarget fbo={} color0={} status={} viewport={}x{} rect=({}, {}, {}, {}) previousFbo={}",
                        framebuffer.getId(), framebuffer.getColorAttachment(0), framebuffer.getStatus(),
                        width, height, rectX, rectY, size, size, previousFramebuffer);
            }
        } finally {
            endProbeState();
            // 恢复阶段进入时的 FBO：后续 MC HUD/GUI 用自己的 render pass 再绑，
            // 但这里必须让 GlStateManager 的 read/write 缓存与真实 GL 绑定一致。
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
        }

        drawOverlayCount++;
        if (drawOverlayCount % 120 == 0) {
            LOGGER.info("[mcoo_light_iris_addon/probe] screen overlay frames={} (mainRT={}x{}, rect=({}, {}, {}, {}), fbo={})",
                    drawOverlayCount, width, height, rectX, rectY, size, size, framebuffer.getId());
        }
    }

    private static boolean finite(Matrix4fc matrix) {
        Matrix4f copy = new Matrix4f(matrix);
        float[] values = new float[16];
        copy.get(values);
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
        // Iris 开 shaderpack 时已经由 UndoReverseZFour 把投影改成标准 Z（near=0, far=1），
        // 所以这里 zZeroToOne=false，深度比较用 LEQUAL。
        return new Matrix4f().perspective((float) Math.toRadians(fov), aspect, 0.05F, 1024.0F, false);
    }

    private static void beginProbeState(boolean depthTest, boolean depthWrite, int depthFunc) {
        GlStateManager._colorMask(0, 0x7); // RGB only: 不改场景 alpha
        GlStateManager._disableCull();
        GlStateManager._enableBlend(0);
        GlStateManager._blendFuncSeparate(
                GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA,
                GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
        if (depthTest) {
            GlStateManager._enableDepthTest();
            GlStateManager._depthFunc(depthFunc);
            GlStateManager._depthMask(depthWrite);
        } else {
            GlStateManager._disableDepthTest();
            GlStateManager._depthMask(false);
        }
    }

    private static void endProbeState() {
        GlStateManager._disableBlend(0);
        GlStateManager._enableDepthTest();
        GlStateManager._depthFunc(GL11.GL_LEQUAL);
        GlStateManager._depthMask(true);
        GlStateManager._enableCull();
        GlStateManager._colorMask(0, 0xF);
        GlStateManager._glUseProgram(0);
        GlStateManager._glBindVertexArray(0);
        GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
    }

    public void destroy() {
        if (program3d != -1) {
            try {
                GlStateManager.glDeleteProgram(program3d);
            } catch (Throwable ignored) {
                // GL 上下文可能已经销毁
            }
            program3d = -1;
        }
        if (programScreen != -1) {
            try {
                GlStateManager.glDeleteProgram(programScreen);
            } catch (Throwable ignored) {
                // GL 上下文可能已经销毁
            }
            programScreen = -1;
        }
        if (vbo3d != -1) {
            try {
                GlStateManager._glDeleteBuffers(vbo3d);
            } catch (Throwable ignored) {
                // GL 上下文可能已经销毁
            }
            vbo3d = -1;
        }
        if (vao3d != -1) {
            try {
                GL30.glDeleteVertexArrays(vao3d);
            } catch (Throwable ignored) {
                // GL 上下文已经销毁
            }
            vao3d = -1;
        }
        if (vaoScreen != -1) {
            try {
                GL30.glDeleteVertexArrays(vaoScreen);
            } catch (Throwable ignored) {
                // GL 上下文已经销毁
            }
            vaoScreen = -1;
        }
        uniformMvp = -1;
        uniformSceneDepth = -1;
        uniformResolution3d = -1;
        uniformReverseZ = -1;
        uniformResolution = -1;
        uniformRect = -1;
        uniformColorA = -1;
        uniformColorB = -1;
        logged3d = false;
        logged3dTarget = false;
        loggedOverlay = false;
        loggedDepthUnavailable = false;
        loggedFallbackProjection = false;
        preferSceneDepth = false;
        validatedDepthTextureId = -1;
        draw3dCount = 0;
        drawOverlayCount = 0;
        initialized = false;
        failed = false;
    }
}
