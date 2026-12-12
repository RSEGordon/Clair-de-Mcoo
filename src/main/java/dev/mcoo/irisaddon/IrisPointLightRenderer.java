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
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.FloatBuffer;
import java.util.List;

/**
 * 飞机点光源屏幕空间光晕 Pass（Round 2B）。
 *
 * <h2>为什么不用原版 3D 圆片</h2>
 * <p>{@code flymetothemcoo} 的 {@code submitFlare} 画的是一个 3D 平面圆片（billboard quad）。
 * 圆片一半埋在机翼/机身里，光栅化时被深度缓冲裁掉，于是出现“被机翼切掉的半月形硬边”。
 * 本 Pass 改成<b>屏幕空间 2D 光晕</b> + <b>9 点小圆盘深度可见性</b>：</p>
 * <ul>
 *   <li>在片元里围绕灯泡中心取样 9 个 {@code depthtex0} 线性深度（中心 + 8 个圆周点，
 *       物理灯泡半径投影后约 1.5..4.5 px）；</li>
 *   <li>{@code visibility = 通过点数 / 9}：灯泡露出时整颗光晕完整浮现，绕到机翼/机身/建筑后面时
 *       整颗光晕按比例淡出，<b>既不会被 2 厘米外的机翼切出硬边，也绝不穿模透出机身</b>；</li>
 *   <li>深度必须采样 Iris {@code depthtex0}（{@code targets.getDepthTexture()}）：飞机模型与玻璃的
 *       深度都在 depthtex0 里，用 depthtex1（不透明）会把机身当成不存在。</li>
 * </ul>
 *
 * <h2>着色</h2>
 * <p>高亮白热灯芯 {@code exp(-r²·20)} + 鲜艳饱和色光环 {@code exp(-r²·4.2)} +
 * 柔和宽幅大气散射 {@code exp(-r²·1.15)}；只有较大的外部航空灯（{@code max(width,height) ≥ 0.45}）
 * 才叠加克制的横向镜头炫光，驾驶室小指示灯保持精致。混合用 Screen Blend
 * （{@code GL_ONE, GL_ONE_MINUS_SRC_COLOR}）+ 柔和软肩限幅，颜色写掩码 {@code 0x7}，无黑边、不过曝。</p>
 */
public final class IrisPointLightRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger(McooLightIrisAddon.MOD_ID);

    /** 每顶点：clipXY(2) + uv(2) + rgb(3) + intensity(1) + bulbPx(1) + lightDepth(1) + centerUv(2) + worldHalf(1)。 */
    private static final int FLOATS_PER_VERTEX = 13;
    private static final int VERTICES_PER_LIGHT = 6;
    /** 灯泡自身深度容差（格），避免灯座/灯罩表面 Z-fighting。 */
    private static final float DEPTH_BIAS = 0.14F;
    /** 光晕最小/最大屏幕半径（像素），保证远处不消失、近处不撑爆全屏。 */
    private static final float MIN_RADIUS_PX = 2.0F;
    private static final float MAX_RADIUS_FRACTION = 0.26F;
    /** 光晕四边形相对原版 flare 的半径系数：保持精致航空灯比例，避免近景变成巨大白棉球。 */
    private static final float HALO_RADIUS_SCALE = 0.42F;
    private static final float MIN_BULB_PX = 1.5F;
    private static final float MAX_BULB_PX = 4.5F;

    private static final String VERTEX_SHADER = """
            #version 330 core
            layout(location = 0) in vec2 aClip;
            layout(location = 1) in vec2 aUv;
            layout(location = 2) in vec3 aColor;
            layout(location = 3) in float aIntensity;
            layout(location = 4) in float aBulbRadius;
            layout(location = 5) in float aLightDepth;
            layout(location = 6) in vec2 aCenterUv;
            layout(location = 7) in float aWorldHalf;

            out vec2 vUv;
            out vec3 vColor;
            out float vIntensity;
            out float vBulb;
            out float vLightDepth;
            out vec2 vCenterUv;
            out float vWorldHalf;

            void main() {
                vUv = aUv;
                vColor = aColor;
                vIntensity = aIntensity;
                vBulb = aBulbRadius;
                vLightDepth = aLightDepth;
                vCenterUv = aCenterUv;
                vWorldHalf = aWorldHalf;
                gl_Position = vec4(aClip, 0.0, 1.0);
            }
            """;

    private static final String FRAGMENT_SHADER = """
            #version 330 core

            in vec2 vUv;
            in vec3 vColor;
            in float vIntensity;
            in float vBulb;
            in float vLightDepth;
            in vec2 vCenterUv;
            in float vWorldHalf;

            out vec4 fragColor;

            uniform sampler2D uSceneDepth;
            uniform mat4 uInvProj;
            uniform vec2 uResolution;
            uniform int uReverseZ;
            uniform float uBias;

            const vec2 DISK[9] = vec2[9](
                vec2(0.0, 0.0),
                vec2(1.0, 0.0), vec2(0.70711, 0.70711), vec2(0.0, 1.0), vec2(-0.70711, 0.70711),
                vec2(-1.0, 0.0), vec2(-0.70711, -0.70711), vec2(0.0, -1.0), vec2(0.70711, -0.70711)
            );

            /** depthtex0 的 [0,1] 深度 -> 视图空间线性深度（负 z 取正）。天空返回极大值。 */
            float sceneViewDepth(vec2 uv) {
                float d = texture(uSceneDepth, uv).r;
                float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
                if (abs(d - farValue) < 1.0e-7) {
                    return 1.0e6;
                }
                vec2 ndcXY = uv * 2.0 - 1.0;
                float ndcZ = (uReverseZ != 0) ? (1.0 - d) * 2.0 - 1.0 : d * 2.0 - 1.0;
                vec4 view = uInvProj * vec4(ndcXY, ndcZ, 1.0);
                if (abs(view.w) < 1.0e-6) {
                    return 1.0e6;
                }
                return -(view.z / view.w);
            }

            void main() {
                float r2 = dot(vUv, vUv);
                if (r2 > 1.0) {
                    discard;
                }
                float r = sqrt(r2);

                // ---- 9-point tiny bulb-disc visibility (the anti-hard-cut core) ----
                vec2 bulbOffset = vec2(vBulb) / uResolution;
                float visible = 0.0;
                for (int i = 0; i < 9; i++) {
                    float sceneZ = sceneViewDepth(vCenterUv + DISK[i] * bulbOffset);
                    if (sceneZ + uBias >= vLightDepth) {
                        visible += 1.0;
                    }
                }
                visible /= 9.0;
                if (visible <= 0.001) {
                    discard;
                }

                // ---- continuous optical PSF (Lorentzian + Gaussian, zero step ring & zero disc cutoff) ----
                float window = pow(max(0.0, 1.0 - r2), 2.5);
                float core = exp(-r2 * 48.0);
                float lorentz = 1.0 / (1.0 + r2 * 28.0);
                float outerGlow = exp(-r2 * 5.5) * window;

                vec3 whiteHot = mix(vColor, vec3(1.0), 0.72);
                vec3 col = whiteHot * (core * 1.45)
                         + vColor * (lorentz * lorentz * 0.85 * window)
                         + vColor * (outerGlow * 0.22);

                // Subtle horizontal anamorphic lens streak only for large external lights
                // (landing / strobe lights; hull half-extents >= 0.45 blocks).
                float big = smoothstep(0.45, 0.90, vWorldHalf);
                if (big > 0.0) {
                    float streak = exp(-abs(vUv.y) * 26.0) * exp(-abs(vUv.x) * 2.8) * window;
                    col += mix(vColor, vec3(1.0), 0.25) * streak * (0.14 * big);
                }

                // Cockpit indicators (<= 0.25 blocks): tight, crisp LED glow without washing out gauges.
                float small = 1.0 - smoothstep(0.16, 0.28, vWorldHalf);
                if (small > 0.0) {
                    float ledCore = exp(-r2 * 40.0) * 0.65;
                    float ledHalo = exp(-r2 * 13.0) * 0.20 * window;
                    vec3 ledCol = mix(vColor, vec3(1.0), 0.40) * ledCore + vColor * ledHalo;
                    col = mix(col, ledCol, small);
                }

                col *= visible * vIntensity;

                // Soft shoulder then screen blend; no black fringe, no blow-out.
                col = 1.0 - exp(-col);
                col = min(col, vec3(0.95));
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

    private int uniformSceneDepth = -1;
    private int uniformInvProj = -1;
    private int uniformResolution = -1;
    private int uniformReverseZ = -1;
    private int uniformBias = -1;

    private float[] vertices = new float[0];
    private FloatBuffer uploadBuffer = BufferUtils.createFloatBuffer(0);
    private final FloatBuffer matrixBuffer = BufferUtils.createFloatBuffer(16);

    private boolean loggedFirstDraw;
    private boolean loggedDepthUnavailable;
    private boolean loggedFallbackProjection;
    private boolean loggedGlError;

    public boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            int vertexShader = compileShader(GL20.GL_VERTEX_SHADER, "mcoo_iris_pointlight.vsh", VERTEX_SHADER);
            int fragmentShader = compileShader(GL20.GL_FRAGMENT_SHADER, "mcoo_iris_pointlight.fsh", FRAGMENT_SHADER);
            program = linkProgram("mcoo_iris_pointlight", vertexShader, fragmentShader);
            uniformSceneDepth = GlStateManager._glGetUniformLocation(program, "uSceneDepth");
            uniformInvProj = GlStateManager._glGetUniformLocation(program, "uInvProj");
            uniformResolution = GlStateManager._glGetUniformLocation(program, "uResolution");
            uniformReverseZ = GlStateManager._glGetUniformLocation(program, "uReverseZ");
            uniformBias = GlStateManager._glGetUniformLocation(program, "uBias");
            if (program <= 0 || uniformSceneDepth < 0 || uniformInvProj < 0
                    || uniformResolution < 0 || uniformReverseZ < 0 || uniformBias < 0) {
                throw new IllegalStateException("IrisPointLightRenderer uniform/program 缺失");
            }
            vao = GlStateManager._glGenVertexArrays();
            vbo = GlStateManager._glGenBuffers();
            if (vao <= 0 || vbo <= 0) {
                throw new IllegalStateException("IrisPointLightRenderer VAO/VBO 创建失败");
            }
            int stride = FLOATS_PER_VERTEX * Float.BYTES;
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GlStateManager._vertexAttribPointer(0, 2, GL11.GL_FLOAT, false, stride, 0L);
            GlStateManager._vertexAttribPointer(1, 2, GL11.GL_FLOAT, false, stride, 2L * Float.BYTES);
            GlStateManager._vertexAttribPointer(2, 3, GL11.GL_FLOAT, false, stride, 4L * Float.BYTES);
            GlStateManager._vertexAttribPointer(3, 1, GL11.GL_FLOAT, false, stride, 7L * Float.BYTES);
            GlStateManager._vertexAttribPointer(4, 1, GL11.GL_FLOAT, false, stride, 8L * Float.BYTES);
            GlStateManager._vertexAttribPointer(5, 1, GL11.GL_FLOAT, false, stride, 9L * Float.BYTES);
            GlStateManager._vertexAttribPointer(6, 2, GL11.GL_FLOAT, false, stride, 10L * Float.BYTES);
            GlStateManager._vertexAttribPointer(7, 1, GL11.GL_FLOAT, false, stride, 12L * Float.BYTES);
            for (int i = 0; i <= 7; i++) {
                GlStateManager._enableVertexAttribArray(i);
            }
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);

            initialized = true;
            LOGGER.info("[mcoo_light_iris_addon] IrisPointLightRenderer: 屏幕空间飞机灯光晕程序编译完成 "
                    + "(program={}, vao={}, vbo={}, depthBias={}, 9-point disc visibility)", program, vao, vbo, DEPTH_BIAS);
            return true;
        } catch (Throwable throwable) {
            failed = true;
            LOGGER.error("[mcoo_light_iris_addon] IrisPointLightRenderer 初始化失败，飞机灯光晕停用", throwable);
            destroy();
            return false;
        }
    }

    /** 在 final pass 之后绘制本帧全部飞机点光源。无候选时零 GPU 开销。 */
    public void render(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets) {
        List<IrisPointLightCollector.PointLight> lights = IrisPointLightCollector.candidates();
        if (lights.isEmpty() || pipeline == null || renderTargets == null) {
            return;
        }
        if (!IrisAddonConfig.flymeEnabled() || !(IrisAddonConfig.flymeFlareIntensity() > 0.0F)) {
            IrisPointLightCollector.clear();
            return;
        }
        if (!ensureInitialized()) {
            IrisPointLightCollector.clear();
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.gameRenderer == null) {
            IrisPointLightCollector.clear();
            return;
        }
        RenderTarget mainTarget = minecraft.gameRenderer.mainRenderTarget();
        Camera camera = minecraft.gameRenderer.mainCamera();
        if (mainTarget == null || camera == null || mainTarget.width <= 0 || mainTarget.height <= 0) {
            IrisPointLightCollector.clear();
            return;
        }
        int width = mainTarget.width;
        int height = mainTarget.height;
        RenderTargets targets = IrisPipelineAccess.renderTargets(pipeline);
        if (targets == null) {
            IrisPointLightCollector.clear();
            return;
        }
        // IMPORTANT (Round 2B): the aircraft model and its glass live in depthtex0.
        // depthtex1 (opaque-only) would treat the hull as nonexistent and let halos bleed through it.
        GpuTexture depthTexture = targets.getDepthTexture();
        if (!(depthTexture instanceof GlTexture glDepth) || glDepth.glId() <= 0 || depthTexture.isClosed()) {
            if (!loggedDepthUnavailable) {
                loggedDepthUnavailable = true;
                LOGGER.warn("[mcoo_light_iris_addon] IrisPointLightRenderer: depthtex0 不可用: {}",
                        IrisPipelineAccess.describeTexture(depthTexture));
            }
            IrisPointLightCollector.clear();
            return;
        }
        int depthId = glDepth.glId();

        Matrix4fc projection = IrisPipelineAccess.projection();
        boolean reverseZ = IrisPipelineAccess.reverseZ(pipeline);
        if (projection == null || !finite(projection)) {
            projection = fallbackProjection(camera, width, height);
            reverseZ = false;
            if (!loggedFallbackProjection) {
                loggedFallbackProjection = true;
                LOGGER.warn("[mcoo_light_iris_addon] IrisPointLightRenderer: Iris 捕获投影矩阵不可用，改用 Camera FOV 标准 Z 投影");
            }
        }
        Matrix4f inverseProjection;
        try {
            inverseProjection = new Matrix4f(projection).invert();
        } catch (Throwable throwable) {
            IrisPointLightCollector.clear();
            return;
        }
        Matrix4f viewRotation = camera.getViewRotationMatrix(new Matrix4f());

        int drawn = buildVertices(lights, projection, viewRotation, width, height);
        if (drawn <= 0) {
            IrisPointLightCollector.clear();
            return;
        }
        int vertexCount = drawn * VERTICES_PER_LIGHT;
        int floatCount = vertexCount * FLOATS_PER_VERTEX;
        if (uploadBuffer.capacity() < floatCount) {
            uploadBuffer = BufferUtils.createFloatBuffer(Math.max(floatCount, 512));
        }
        uploadBuffer.clear();
        uploadBuffer.put(vertices, 0, floatCount);
        uploadBuffer.flip();

        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        GlFramebuffer screenTarget = renderTargets.screenFramebuffer();
        if (screenTarget == null) {
            IrisPointLightCollector.clear();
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
            inverseProjection.get(matrixBuffer);
            GL20.glUniformMatrix4fv(uniformInvProj, false, matrixBuffer);
            GL20.glUniform1i(uniformSceneDepth, 0);
            GL20.glUniform2f(uniformResolution, (float) width, (float) height);
            GL20.glUniform1i(uniformReverseZ, reverseZ ? 1 : 0);
            GL20.glUniform1f(uniformBias, DEPTH_BIAS);

            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, vertexCount);

            int glError = IrisPipelineAccess.drainGlErrors();
            if (glError != 0 && !loggedGlError) {
                loggedGlError = true;
                LOGGER.warn("[mcoo_light_iris_addon] IrisPointLightRenderer 产生 GL 错误：0x{}",
                        Integer.toHexString(glError));
            }
            if (!loggedFirstDraw) {
                loggedFirstDraw = true;
                LOGGER.info("[mcoo_light_iris_addon] 飞机点光源 Pass 已激活：lights={} drawn={} vertices={} "
                                + "depthSource=depthtex0(id={}) target={}x{} reverseZ={} bias={} "
                                + "flareIntensity={} flareScale={}",
                        lights.size(), drawn, vertexCount, depthId, width, height, reverseZ, DEPTH_BIAS,
                        IrisAddonConfig.flymeFlareIntensity(), IrisAddonConfig.flymeFlareScale());
            }
        } catch (Throwable throwable) {
            LOGGER.error("[mcoo_light_iris_addon] 飞机点光源 Pass 绘制失败（已捕获，不影响 HUD/GUI）", throwable);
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
            IrisPointLightCollector.clear();
        }
    }

    /**
     * 把每颗灯展成 6 个屏幕空间顶点：中心投影到 NDC，半径按该深度的“每单位像素数”换算，
     * 保证近处/远处视觉尺寸自然协调。
     *
     * @return 真正写入的灯数
     */
    private int buildVertices(List<IrisPointLightCollector.PointLight> lights, Matrix4fc projection,
                              Matrix4f viewRotation, int width, int height) {
        int floatCount = lights.size() * VERTICES_PER_LIGHT * FLOATS_PER_VERTEX;
        if (vertices.length < floatCount) {
            vertices = new float[floatCount];
        }
        Matrix3f rotation = viewRotation.get3x3(new Matrix3f());
        float maxRadius = MAX_RADIUS_FRACTION * height;
        float halfWidthPx = width * 0.5F;
        float halfHeightPx = height * 0.5F;
        int index = 0;
        int drawn = 0;
        Vector3f view = new Vector3f();
        Vector4f clip = new Vector4f();
        for (IrisPointLightCollector.PointLight light : lights) {
            rotation.transform(new Vector3f(light.x(), light.y(), light.z()), view);
            float viewDepth = -view.z;
            if (!(viewDepth > 0.05F)) {
                continue; // behind the camera
            }
            clip.set(view.x, view.y, view.z, 1.0F);
            projection.transform(clip);
            if (!(clip.w > 1.0E-5F)) {
                continue;
            }
            float ndcX = clip.x / clip.w;
            float ndcY = clip.y / clip.w;
            float pixelsPerUnit = halfHeightPx * projection.m11() / viewDepth;
            if (!Float.isFinite(pixelsPerUnit) || pixelsPerUnit <= 0.0F) {
                continue;
            }
            float radiusX = clamp(light.halfWidth() * pixelsPerUnit * HALO_RADIUS_SCALE,
                    MIN_RADIUS_PX, maxRadius);
            float radiusY = clamp(light.halfHeight() * pixelsPerUnit * HALO_RADIUS_SCALE,
                    MIN_RADIUS_PX, maxRadius);
            float bulb = clamp(Math.min(radiusX, radiusY) * 0.32F, MIN_BULB_PX, MAX_BULB_PX);
            float centerU = ndcX * 0.5F + 0.5F;
            float centerV = ndcY * 0.5F + 0.5F;
            float worldHalf = Math.max(light.halfWidth(), light.halfHeight());
            // 6 vertices in NDC directly (screen-space quad, no perspective division needed).
            index = putQuad(index, ndcX, ndcY, radiusX / halfWidthPx, radiusY / halfHeightPx,
                    light, bulb, viewDepth, centerU, centerV, worldHalf);
            drawn++;
        }
        return drawn;
    }

    private int putQuad(int index, float ndcX, float ndcY, float ndcRadiusX, float ndcRadiusY,
                        IrisPointLightCollector.PointLight light, float bulb, float viewDepth,
                        float centerU, float centerV, float worldHalf) {
        float[][] corners = {
                {-1.0F, -1.0F}, {1.0F, -1.0F}, {1.0F, 1.0F},
                {-1.0F, -1.0F}, {1.0F, 1.0F}, {-1.0F, 1.0F}
        };
        for (float[] corner : corners) {
            int i = index;
            vertices[i] = ndcX + corner[0] * ndcRadiusX;
            vertices[i + 1] = ndcY + corner[1] * ndcRadiusY;
            vertices[i + 2] = corner[0];
            vertices[i + 3] = corner[1];
            vertices[i + 4] = light.r();
            vertices[i + 5] = light.g();
            vertices[i + 6] = light.b();
            vertices[i + 7] = light.intensity();
            vertices[i + 8] = bulb;
            vertices[i + 9] = viewDepth;
            vertices[i + 10] = centerU;
            vertices[i + 11] = centerV;
            vertices[i + 12] = worldHalf;
            index += FLOATS_PER_VERTEX;
        }
        return index;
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

    private static float clamp(float value, float min, float max) {
        if (!Float.isFinite(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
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
        uniformSceneDepth = -1;
        uniformInvProj = -1;
        uniformResolution = -1;
        uniformReverseZ = -1;
        uniformBias = -1;
        initialized = false;
        failed = false;
        loggedFirstDraw = false;
        loggedDepthUnavailable = false;
        loggedFallbackProjection = false;
        loggedGlError = false;
        uploadBuffer = BufferUtils.createFloatBuffer(0);
        IrisPointLightCollector.clear();
    }
}
