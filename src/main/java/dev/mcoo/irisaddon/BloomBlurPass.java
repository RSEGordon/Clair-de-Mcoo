package dev.mcoo.irisaddon;

import com.mojang.blaze3d.opengl.GlStateManager;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 多级 HDR 模糊金字塔：对 Emission Mask 做 3 级降采样 + 可分离 9-tap Gaussian。
 *
 * <pre>
 *   mask ──H/V──► L0 (mask 尺寸)     紧贴发光体的柔光
 *          └─H/V─► L1 (1/2 mask)     常规 Bloom
 *                 └─H/V─► L2 (1/4)  宽幅柔和扩散
 * </pre>
 *
 * <p>每级两张 RGBA16F 纹理做 Ping-Pong：H 写 B、V 读 B 写 A，绝不同时读写同一纹理。
 * 采样参数为 {@code GL_LINEAR + GL_CLAMP_TO_EDGE}，9-tap 高斯权重对称归一化，
 * 不会出现方形/十字星伪影，也不会因为 clamp 产生黑边（合成阶段使用 Screen Blend，
 * 黑色等价于“不添加任何光”）。</p>
 *
 * <p>偏移量 = {@code texelSize * direction * radius * levelMultiplier}，其中
 * {@code radius} 来自 {@code IrisAddonConfig.bloomRadius()}，所以配置调大时三层
 * 一起变宽，比例关系保持不变。</p>
 */
public final class BloomBlurPass {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcoo_light_iris_addon");

    /** 9-tap Gaussian，sigma = 2.0，权重和 = 1。 */
    private static final float W0 = 0.204164F;
    private static final float W1 = 0.180174F;
    private static final float W2 = 0.123832F;
    private static final float W3 = 0.066282F;
    private static final float W4 = 0.027630F;

    /** 每级额外的半径倍率；低分辨率本身已经放大屏幕空间半径。 */
    private static final float[] LEVEL_RADIUS = {1.0F, 1.35F, 1.75F};

    private static final String VERTEX_SHADER = """
            #version 330 core
            out vec2 vUV;

            void main() {
                // 无 VBO 全屏三角形：顶点 0/1/2 -> (-1,-1) / (3,-1) / (-1,3)
                vec2 pos = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
                vUV = pos;
                gl_Position = vec4(pos * 2.0 - 1.0, 0.0, 1.0);
            }
            """;

    private static final String FRAGMENT_SHADER = """
            #version 330 core

            in vec2 vUV;
            out vec4 fragColor;

            uniform sampler2D uSource;
            uniform vec2 uTexelSize;
            uniform vec2 uDirection;
            uniform float uRadius;

            const float W0 = 0.204164;
            const float W1 = 0.180174;
            const float W2 = 0.123832;
            const float W3 = 0.066282;
            const float W4 = 0.027630;

            void main() {
                vec2 stepUv = uTexelSize * uDirection * uRadius;
                vec4 sum = texture(uSource, vUV) * W0;
                sum += (texture(uSource, vUV + stepUv) + texture(uSource, vUV - stepUv)) * W1;
                sum += (texture(uSource, vUV + stepUv * 2.0) + texture(uSource, vUV - stepUv * 2.0)) * W2;
                sum += (texture(uSource, vUV + stepUv * 3.0) + texture(uSource, vUV - stepUv * 3.0)) * W3;
                sum += (texture(uSource, vUV + stepUv * 4.0) + texture(uSource, vUV - stepUv * 4.0)) * W4;
                fragColor = sum;
            }
            """;

    private int program = -1;
    private int vao = -1;
    private int uniformSource = -1;
    private int uniformTexelSize = -1;
    private int uniformDirection = -1;
    private int uniformRadius = -1;
    private boolean initialized;
    private boolean failed;

    public boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            int vertexShader = compileShader(GL20.GL_VERTEX_SHADER, "mcoo_bloom_blur.vsh", VERTEX_SHADER);
            int fragmentShader = compileShader(GL20.GL_FRAGMENT_SHADER, "mcoo_bloom_blur.fsh", FRAGMENT_SHADER);
            program = linkProgram("mcoo_bloom_blur", vertexShader, fragmentShader);
            uniformSource = GlStateManager._glGetUniformLocation(program, "uSource");
            uniformTexelSize = GlStateManager._glGetUniformLocation(program, "uTexelSize");
            uniformDirection = GlStateManager._glGetUniformLocation(program, "uDirection");
            uniformRadius = GlStateManager._glGetUniformLocation(program, "uRadius");
            if (program <= 0 || uniformSource < 0 || uniformTexelSize < 0
                    || uniformDirection < 0 || uniformRadius < 0) {
                throw new IllegalStateException("BloomBlurPass uniform/program 缺失");
            }
            vao = GlStateManager._glGenVertexArrays();
            if (vao <= 0) {
                throw new IllegalStateException("BloomBlurPass VAO 创建失败");
            }
            initialized = true;
            LOGGER.info("[mcoo_light_iris_addon] BloomBlurPass: 3 级可分离 9-tap Gaussian 程序编译完成 (program={}, vao={})",
                    program, vao);
            return true;
        } catch (Throwable throwable) {
            failed = true;
            LOGGER.error("[mcoo_light_iris_addon] BloomBlurPass 初始化失败，Bloom 停用", throwable);
            destroy();
            return false;
        }
    }

    /**
     * 对 Mask 做 3 级模糊。输出：Level 0/1/2 的 PING 纹理。
     */
    public boolean render(IrisRenderTargets targets) {
        if (targets == null || !targets.isBloomAllocated() || !ensureInitialized()) {
            return false;
        }
        float radius = Math.max(0.15F, IrisAddonConfig.bloomRadius());
        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            GlStateManager._disableDepthTest();
            GlStateManager._depthMask(false);
            GlStateManager._disableBlend(0);
            GlStateManager._disableCull();
            GlStateManager._colorMask(0, 0xF);
            GlStateManager._disableScissorTest();
            GlStateManager._glUseProgram(program);
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glUniform1i(uniformSource, 0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);

            int sourceTexture = targets.emissionMaskColorTexture();
            int sourceWidth = targets.emissionMaskWidth();
            int sourceHeight = targets.emissionMaskHeight();

            for (int level = 0; level < IrisRenderTargets.BLOOM_LEVELS; level++) {
                int width = targets.bloomWidth(level);
                int height = targets.bloomHeight(level);
                if (width <= 0 || height <= 0) {
                    return false;
                }

                // H：source -> Level PONG
                bindBlurTexture(sourceTexture);
                bindBloomFramebuffer(targets.bloomFbo(level, targets.bloomPong()), width, height);
                GL20.glUniform2f(uniformTexelSize, 1.0F / sourceWidth, 1.0F / sourceHeight);
                GL20.glUniform2f(uniformDirection, 1.0F, 0.0F);
                GL20.glUniform1f(uniformRadius, radius * LEVEL_RADIUS[level]);
                GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);

                // V：Level PONG -> Level PING
                bindBlurTexture(targets.bloomTexture(level, targets.bloomPong()));
                bindBloomFramebuffer(targets.bloomFbo(level, targets.bloomPing()), width, height);
                GL20.glUniform2f(uniformTexelSize, 1.0F / width, 1.0F / height);
                GL20.glUniform2f(uniformDirection, 0.0F, 1.0F);
                GL20.glUniform1f(uniformRadius, radius * LEVEL_RADIUS[level]);
                GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);

                // 下一级从本级的 PING 结果继续降采样，能量平滑衰减。
                sourceTexture = targets.bloomTexture(level, targets.bloomPing());
                sourceWidth = width;
                sourceHeight = height;
            }
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("[mcoo_light_iris_addon] BloomBlurPass 绘制失败（已捕获）", throwable);
            return false;
        } finally {
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glUseProgram(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._enableDepthTest();
            GlStateManager._depthMask(true);
            GlStateManager._enableCull();
            GlStateManager._colorMask(0, 0xF);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
        }
    }

    private void bindBlurTexture(int texture) {
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL30.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL30.GL_CLAMP_TO_EDGE);
    }

    private void bindBloomFramebuffer(int framebuffer, int width, int height) {
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, framebuffer);
        GlStateManager._viewport(0, 0, width, height);
        GlStateManager._disableScissorTest();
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
        if (vao != -1) {
            try {
                GL30.glDeleteVertexArrays(vao);
            } catch (Throwable ignored) {
                // GL 上下文可能已经销毁
            }
            vao = -1;
        }
        uniformSource = -1;
        uniformTexelSize = -1;
        uniformDirection = -1;
        uniformRadius = -1;
        initialized = false;
        failed = false;
    }
}
