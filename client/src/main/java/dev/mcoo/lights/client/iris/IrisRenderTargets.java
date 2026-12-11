package dev.mcoo.lights.client.iris;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.textures.GpuTexture;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 模组自有 GPU 资源与“最终世界画面”写入目标的生命周期基座。
 *
 * <p>Phase 1 只保留两类资源，Phase 2/3 的 Beam/Bloom 直接复用：</p>
 * <ul>
 *   <li>{@link #scratch}：模组自己的 HDR 离屏目标（RGBA16F + 深度），尺寸跟随场景，
 *       resize / shaderpack reload / 世界卸载时销毁重建；</li>
 *   <li>{@link #screenFramebuffer}：一个<b>只借用</b> Minecraft 主渲染目标颜色纹理
 *       （{@code Minecraft#gameRenderer.mainRenderTarget().getColorTexture()}）的
 *       {@link GlFramebuffer}。</li>
 * </ul>
 *
 * <p><b>为什么 3D 探针也写这里：</b>Iris 的 {@code FinalPassRenderer.renderFinalPass()}
 * 完成后，完整 3D 世界画面（地形 + 天空 + 云 + 水 + 玻璃 + 色调映射）已经写进
 * {@code mainRenderTarget().getColorTexture()}，而 HUD/GUI 还没开始绘制。此时写入
 * 与 Shaderpack 内部用哪个 {@code colortex}、怎么 ping-pong {@code main/alt} 完全无关。
 * 深度遮挡不再依赖 FBO 挂载 Iris 深度附件，而是在 fragment shader 里采样 Iris 的
 * 深度纹理（见 {@link IrisProbePass}），因此不存在 render-scale 不同导致的 FBO
 * incomplete 风险。</p>
 *
 * <p><b>不拥有 Minecraft 的颜色纹理</b>：本类只持有包装它的 FBO；销毁时调用
 * {@link GlFramebuffer#destroy()} 删除 FBO 本身，<b>绝不</b> close/delete MC 的
 * {@link GpuTexture}（否则 HUD、截图、窗口 resize 全部失效）。每帧检查纹理 GL id
 * 与尺寸，窗口 resize / 主目标重建时自动换 attachment。</p>
 */
public final class IrisRenderTargets {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcoo_lights/probe");

    private TextureTarget scratch;
    private GlFramebuffer screenFramebuffer;
    private int screenTextureId = -1;
    private int screenWidth = -1;
    private int screenHeight = -1;
    private int width = -1;
    private int height = -1;

    /**
     * 确保自有离屏目标存在且尺寸正确。仅 probe 模式下会真正分配。
     */
    public void ensureScratch(int width, int height) {
        if (width <= 0 || height <= 0) {
            return;
        }
        if (scratch == null) {
            scratch = new TextureTarget("mcoo_lights_probe_scratch", width, height, true, GpuFormat.RGBA16_FLOAT);
            LOGGER.info("[mcoo_lights/probe] IrisRenderTargets: 创建自有 HDR 离屏目标 {}x{} RGBA16_FLOAT + depth",
                    width, height);
        } else if (scratch.width != width || scratch.height != height) {
            int oldWidth = scratch.width;
            int oldHeight = scratch.height;
            scratch.resize(width, height);
            LOGGER.info("[mcoo_lights/probe] IrisRenderTargets: resize 自有离屏目标 {}x{} -> {}x{}",
                    oldWidth, oldHeight, width, height);
        }
        this.width = width;
        this.height = height;
    }

    /**
     * 取得“最终世界画面”的 FBO：颜色 attachment 直接指向
     * {@code mainRenderTarget().getColorTexture()} 的底层 GL 纹理。
     *
     * <p>只挂颜色附件，<b>不挂</b> Iris 的深度附件：深度遮挡由 fragment shader
     * 采样 Iris 深度纹理完成，避免 render-scale / 目标尺寸不一致时 FBO incomplete。</p>
     *
     * <p>每帧都会校验纹理 GL id / 尺寸；变化时删掉旧 FBO 并重新挂 attachment。
     * 不传 pipeline 参数是刻意的：这个目标与 Iris / Shaderpack 无关。</p>
     */
    public GlFramebuffer screenFramebuffer() {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.gameRenderer == null) {
            return null;
        }
        RenderTarget mainTarget = minecraft.gameRenderer.mainRenderTarget();
        if (mainTarget == null) {
            return null;
        }
        GpuTexture colorTexture = mainTarget.getColorTexture();
        if (!(colorTexture instanceof GlTexture glTexture)) {
            return null;
        }
        int textureId = glTexture.glId();
        int targetWidth = mainTarget.width;
        int targetHeight = mainTarget.height;
        if (textureId <= 0 || targetWidth <= 0 || targetHeight <= 0) {
            return null;
        }

        if (screenFramebuffer != null
                && textureId == screenTextureId
                && targetWidth == screenWidth
                && targetHeight == screenHeight) {
            return screenFramebuffer;
        }

        destroyScreenFramebuffer();

        GlFramebuffer framebuffer = new GlFramebuffer();
        framebuffer.addColorAttachment(0, textureId);
        framebuffer.drawBuffers(new int[]{0});
        framebuffer.readBuffer(0);
        int status = framebuffer.getStatus();

        screenFramebuffer = framebuffer;
        screenTextureId = textureId;
        screenWidth = targetWidth;
        screenHeight = targetHeight;
        LOGGER.info("[mcoo_lights/probe] IrisRenderTargets: 最终画面 FBO 指向 mainRenderTarget 颜色纹理 (fbo={}, color0={}, {}x{}, format={}, status={}{})",
                framebuffer.getId(), textureId, targetWidth, targetHeight, colorTexture.getFormat(), status,
                status == 36053 ? " (FRAMEBUFFER_COMPLETE)" : " (INCOMPLETE)");
        return framebuffer;
    }

    private void destroyScreenFramebuffer() {
        if (screenFramebuffer != null) {
            try {
                // GlFramebuffer#destroy 只删除 FBO 对象；颜色纹理归 Minecraft，绝不能在这里释放。
                screenFramebuffer.destroy();
            } catch (Throwable throwable) {
                LOGGER.debug("[mcoo_lights/probe] IrisRenderTargets: 旧屏幕空间 FBO 已经随 GL 上下文一起销毁", throwable);
            }
        }
        screenFramebuffer = null;
        screenTextureId = -1;
        screenWidth = -1;
        screenHeight = -1;
    }

    /**
     * 释放全部 GPU 资源。可以在 Iris 管线 destroy 之前调用；owner 已失效时忽略。
     */
    public void destroy() {
        destroyScreenFramebuffer();
        if (scratch != null) {
            try {
                scratch.destroyBuffers();
                LOGGER.info("[mcoo_lights/probe] IrisRenderTargets: 已销毁自有离屏目标");
            } catch (Throwable throwable) {
                LOGGER.debug("[mcoo_lights/probe] IrisRenderTargets: 自有离屏目标销毁异常", throwable);
            }
            scratch = null;
        }
        width = -1;
        height = -1;
    }

    public boolean isAllocated() {
        return scratch != null || screenFramebuffer != null;
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }
}
