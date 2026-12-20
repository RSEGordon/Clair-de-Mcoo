package dev.mcoo.irisaddon;

import com.mojang.blaze3d.opengl.GlStateManager;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bloom 的最后一步：把 3 级模糊结果按 {@code 0.32 / 0.40 / 0.28} 混合，做 HDR 软肩
 * 压缩后以 Screen Blend 写回 Iris 当前场景的最终颜色目标
 * （{@code gameRenderer.mainRenderTarget().getColorTexture()}）。
 *
 * <pre>
 *   hdr     = 0.32*L0 + 0.40*L1 + 0.28*L2
 *   outColor = (1 - exp(-hdr)) * 0.74
 *   混合     = GL_ONE, GL_ONE_MINUS_SRC_COLOR   (Screen)
 *   RGB mask = 0x7（保留场景 alpha）
 * </pre>
 *
 * <p>L0 权重刻意压低到 0.32、软肩上限压到 0.74：紧贴方块表面的叠加更克制，原材质
 * 纹理与颜色细节得以保留；多出来的能量分给 L1/L2（0.40 / 0.28），外围镜头光晕反而
 * 更柔润饱满。Screen Blend 的数学性质保证 {@code out &lt; 0.74}：背景至少保留 26%
 * 自身颜色，不会过曝死白；纯黑的 Bloom 等价于不添加任何光，所以不会出现方框/黑边。
 * 本 Pass 不采样、不修改原 Block Display 材质，只往最终画面叠加辉光。</p>
 */
public final class BloomCompositePass {
    private static final Logger LOGGER = LoggerFactory.getLogger("Clair de Mcoo");

    private static final float WEIGHT_L0 = 0.32F;
    private static final float WEIGHT_L1 = 0.40F;
    private static final float WEIGHT_L2 = 0.28F;
    private static final float SOFT_SHOULDER = 0.74F;

    private static final String VERTEX_SHADER = """
            #version 330 core
            out vec2 vUV;

            void main() {
                vec2 pos = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
                vUV = pos;
                gl_Position = vec4(pos * 2.0 - 1.0, 0.0, 1.0);
            }
            """;

    private static final String FRAGMENT_SHADER = """
            #version 330 core

            in vec2 vUV;
            out vec4 fragColor;

            uniform sampler2D uBloom0;
            uniform sampler2D uBloom1;
            uniform sampler2D uBloom2;
            uniform int uPhoto;

            void main() {
                vec3 bloom = texture(uBloom0, vUV).rgb * 0.32
                        + texture(uBloom1, vUV).rgb * 0.40
                        + texture(uBloom2, vUV).rgb * 0.28;
                if (uPhoto != 0) {
                    fragColor = vec4(max(bloom * 0.74, vec3(0.0)), 0.0);
                    return;
                }
                // 柔和 HDR 软肩：再亮也不会超过 0.74，保留原材质细节并避免死白与色带。
                vec3 outColor = (1.0 - exp(-bloom)) * 0.74;
                if (max(max(outColor.r, outColor.g), outColor.b) < 1.0e-4) {
                    discard;
                }
                fragColor = vec4(outColor, 0.0);
            }
            """;

    private int program = -1;
    private int vao = -1;
    private int uniformBloom0 = -1;
    private int uniformBloom1 = -1;
    private int uniformBloom2 = -1;
    private int uniformPhoto;
    private boolean initialized;
    private boolean failed;
    private boolean loggedFirstDraw;

    public boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            int vertexShader = compileShader(GL20.GL_VERTEX_SHADER, "mcoo_bloom_composite.vsh", VERTEX_SHADER);
            int fragmentShader = compileShader(GL20.GL_FRAGMENT_SHADER, "mcoo_bloom_composite.fsh", FRAGMENT_SHADER);
            program = linkProgram("mcoo_bloom_composite", vertexShader, fragmentShader);
            uniformBloom0 = GlStateManager._glGetUniformLocation(program, "uBloom0");
            uniformBloom1 = GlStateManager._glGetUniformLocation(program, "uBloom1");
            uniformBloom2 = GlStateManager._glGetUniformLocation(program, "uBloom2");
            uniformPhoto = GlStateManager._glGetUniformLocation(program, "uPhoto");
            if (program <= 0 || uniformBloom0 < 0 || uniformBloom1 < 0 || uniformBloom2 < 0) {
                throw new IllegalStateException("BloomCompositePass uniform/program 缺失");
            }
            vao = GlStateManager._glGenVertexArrays();
            if (vao <= 0) {
                throw new IllegalStateException("BloomCompositePass VAO 创建失败");
            }
            initialized = true;
            LOGGER.info("[clair_de_mcoo] BloomCompositePass: Screen Blend 合成程序编译完成 (program={}, vao={})",
                    program, vao);
            return true;
        } catch (Throwable throwable) {
            failed = true;
            LOGGER.error("[clair_de_mcoo] BloomCompositePass 初始化失败，Bloom 停用", throwable);
            destroy();
            return false;
        }
    }

    /**
     * @param width  mainRenderTarget 宽度
     * @param height mainRenderTarget 高度
     */
    public boolean render(IrisRenderTargets targets, int width, int height) {
        if (targets == null || width <= 0 || height <= 0 || !targets.isBloomAllocated()
                || !ensureInitialized()) {
            return false;
        }
        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        GlFramebuffer screenTarget = targets.screenFramebuffer();
        if (screenTarget == null) {
            return false;
        }
        try {
            IrisPipelineAccess.forceBindFramebuffer(screenTarget);
            GlStateManager._viewport(0, 0, width, height);
            GlStateManager._disableScissorTest();
            GlStateManager._colorMask(0, 0x7);
            GlStateManager._disableDepthTest();
            GlStateManager._depthMask(false);
            GlStateManager._disableCull();
            GlStateManager._enableBlend(0);
            GlStateManager._blendFuncSeparate(
                    GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR,
                    GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR);

            bindTexture(0, targets.bloomTexture(0, targets.bloomPing()));
            bindTexture(1, targets.bloomTexture(1, targets.bloomPing()));
            bindTexture(2, targets.bloomTexture(2, targets.bloomPing()));

            GlStateManager._glUseProgram(program);
            GlStateManager._glUniform1i(uniformBloom0, 0);
            GlStateManager._glUniform1i(uniformBloom1, 1);
            GlStateManager._glUniform1i(uniformBloom2, 2);
            GlStateManager._glBindVertexArray(vao);
            if (IrisAddonConfig.bloomEnabled()) GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);
            var bloom = HdrPhotoFrame.bloom();
            if (bloom != null) bloom.draw(uniformPhoto, 1, 3);

            if (!loggedFirstDraw) {
                loggedFirstDraw = true;
                LOGGER.info("[clair_de_mcoo] Bloom Composite 已激活：target=mainRenderTarget(fbo={}, color0={}, {}x{})，"
                                + "weights={}/{}/{}，softShoulder={}，blend=ONE/ONE_MINUS_SRC_COLOR，rgbMask=0x7",
                        screenTarget.getId(), screenTarget.getColorAttachment(0), width, height,
                        WEIGHT_L0, WEIGHT_L1, WEIGHT_L2, SOFT_SHOULDER);
            }
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("[clair_de_mcoo] Bloom Composite 绘制失败（已捕获，不影响 HUD/GUI）", throwable);
            return false;
        } finally {
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glUseProgram(0);
            for (int unit = 2; unit >= 0; unit--) {
                GlStateManager._activeTexture(GL13.GL_TEXTURE0 + unit);
                GlStateManager._bindTexture(0);
            }
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._disableBlend(0);
            GlStateManager._enableDepthTest();
            GlStateManager._depthMask(true);
            GlStateManager._enableCull();
            GlStateManager._colorMask(0, 0xF);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
        }
    }

    private void bindTexture(int unit, int texture) {
        GlStateManager._activeTexture(GL13.GL_TEXTURE0 + unit);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL30.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL30.GL_CLAMP_TO_EDGE);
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
        uniformBloom0 = -1;
        uniformBloom1 = -1;
        uniformBloom2 = -1;
        initialized = false;
        failed = false;
        loggedFirstDraw = false;
    }
}
