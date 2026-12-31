package dev.mcoo.irisaddon;

import java.nio.ByteBuffer;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.textures.GpuTexture;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 模组自有 GPU 资源与“最终世界画面”写入目标的生命周期基座。
 *
 * <p>本类拥有两类资源：</p>
 * <ul>
 *   <li><b>探针 scratch</b>：Phase 1 的 HDR 离屏目标（RGBA16F + 深度），保持原行为；</li>
 *   <li><b>Bloom 资源</b>（Phase 3）：Emission Mask FBO（RGBA16F 颜色 + 本地深度）+
 *       3 级 HDR 模糊金字塔（每级两张 RGBA16F Ping-Pong 纹理 + 两个 FBO）。</li>
 * </ul>
 *
 * <p>Bloom 资源<b>只在首次真正有候选时</b>由 {@link #ensureBloomTargets(int, int, float)}
 * 按需分配；没有候选时根本不会调用它。Resize / Shaderpack Reload / 世界卸载 /
 * 管线销毁 / 客户端退出都会走 {@link #destroy()} 彻底删除纹理与 FBO。</p>
 *
 * <p>{@link #screenFramebuffer()} 借用 Minecraft 主渲染目标或光影镜头输入颜色纹理，
 * 不拥有、也绝不关闭 MC 的 {@link GpuTexture}；只删除自己创建的 FBO 包装。</p>
 */
public final class IrisRenderTargets {
    private static final Logger LOGGER = LoggerFactory.getLogger("Clair de Mcoo");

    /** Bloom 模糊金字塔级数：Level 0 小半径、Level 1 中半径、Level 2 大半径。 */
    public static final int BLOOM_LEVELS = 3;
    private static final int PING = 0;
    private static final int PONG = 1;

    private TextureTarget scratch;
    private GlFramebuffer screenFramebuffer;
    private int screenTextureId = -1;
    private int lensTexture = -1;
    private boolean halfDepth;
    private final PackedDepth full = new PackedDepth();
    private final PackedDepth opaque = new PackedDepth();

    void beginDepth(ShaderLayout layout) {
        halfDepth = layout.halfDepth();
        if (halfDepth) {
            full.begin();
            opaque.begin();
        }
    }

    /** Full-viewport depth for this frame. Pass true for depthtex0, false for depthtex1. */
    public int depth(GlTexture texture, boolean translucent) {
        return halfDepth ? (translucent ? full : opaque).resolve(texture) : texture.glId();
    }

    private int screenWidth = -1;
    private int screenHeight = -1;
    private GlFramebuffer beamFramebuffer;
    private int beamColor = -1;
    private int width = -1;
    private int height = -1;

    // ---------------------------------------------------------------------
    // Round 2A: 原场景颜色副本（deferred spotlight surface illumination）
    // 与 mainRenderTarget 同尺寸 RGBA8；每帧光束绘制前拷贝一次，绝不边读边写。
    // ---------------------------------------------------------------------
    private int sceneColorCopy = -1;
    private int sceneColorCopyWidth = -1;
    private int sceneColorCopyHeight = -1;

    // ---------------------------------------------------------------------
    // Emission Mask：RGBA16F 颜色 + 本地 DEPTH_COMPONENT24
    // ---------------------------------------------------------------------
    // Beams may seed the emission mask before the lens pass.
    boolean laserMaskReady;
    private int emissionMaskFbo = -1;
    private int emissionMaskColor = -1;
    private int emissionMaskDepth = -1;
    private int emissionMaskWidth = -1;
    private int emissionMaskHeight = -1;

    // ---------------------------------------------------------------------
    // 3 级 HDR 模糊金字塔：[level][PING/PONG]
    // Level 0 = mask 尺寸，Level 1 = 1/2，Level 2 = 1/4
    // ---------------------------------------------------------------------
    private final int[][] bloomFbo = new int[BLOOM_LEVELS][2];
    private final int[][] bloomTexture = new int[BLOOM_LEVELS][2];
    private final int[] bloomWidth = new int[BLOOM_LEVELS];
    private final int[] bloomHeight = new int[BLOOM_LEVELS];

    public IrisRenderTargets() {
        for (int level = 0; level < BLOOM_LEVELS; level++) {
            bloomFbo[level][PING] = -1;
            bloomFbo[level][PONG] = -1;
            bloomTexture[level][PING] = -1;
            bloomTexture[level][PONG] = -1;
            bloomWidth[level] = -1;
            bloomHeight[level] = -1;
        }
    }

    /**
     * 确保自有探针离屏目标存在且尺寸正确。仅 probe 模式下会真正分配。
     */
    public void ensureScratch(int width, int height) {
        if (width <= 0 || height <= 0) {
            return;
        }
        if (scratch == null) {
            scratch = new TextureTarget("mcoo_lights_probe_scratch", width, height, true, GpuFormat.RGBA16_FLOAT);
            LOGGER.info("[clair_de_mcoo] IrisRenderTargets: 创建自有 HDR 离屏目标 {}x{} RGBA16_FLOAT + depth",
                    width, height);
        } else if (scratch.width != width || scratch.height != height) {
            int oldWidth = scratch.width;
            int oldHeight = scratch.height;
            scratch.resize(width, height);
            LOGGER.info("[clair_de_mcoo] IrisRenderTargets: resize 自有离屏目标 {}x{} -> {}x{}",
                    oldWidth, oldHeight, width, height);
        }
        this.width = width;
        this.height = height;
    }

    /**
     * 按需分配 Bloom 全部 GPU 资源。
     *
     * @param screenWidth      最终画面宽度（Minecraft 主渲染目标）
     * @param screenHeight     最终画面高度
     * @param resolutionScale  Mask/Blur 分辨率比例（配置 bloom.resolutionScale，默认 0.5）
     * @return 资源可用返回 true；尺寸非法 / FBO 不完整返回 false
     */
    public boolean ensureBloomTargets(int screenWidth, int screenHeight, float resolutionScale) {
        if (screenWidth <= 0 || screenHeight <= 0) {
            return false;
        }
        float scale = Math.max(0.125F, Math.min(1.0F, resolutionScale));
        int maskWidth = Math.max(1, Math.round(screenWidth * scale));
        int maskHeight = Math.max(1, Math.round(screenHeight * scale));
        if (isBloomAllocated()
                && maskWidth == emissionMaskWidth
                && maskHeight == emissionMaskHeight) {
            return true;
        }

        destroyBloomTargets();
        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            emissionMaskWidth = maskWidth;
            emissionMaskHeight = maskHeight;
            emissionMaskColor = createHdrTexture("mcoo_bloom_mask", maskWidth, maskHeight);
            emissionMaskDepth = createDepthTexture("mcoo_bloom_mask_depth", maskWidth, maskHeight);
            emissionMaskFbo = createFramebuffer("mcoo_bloom_mask", emissionMaskColor, emissionMaskDepth);

            int levelWidth = maskWidth;
            int levelHeight = maskHeight;
            for (int level = 0; level < BLOOM_LEVELS; level++) {
                if (level > 0) {
                    levelWidth = Math.max(1, levelWidth / 2);
                    levelHeight = Math.max(1, levelHeight / 2);
                }
                bloomWidth[level] = levelWidth;
                bloomHeight[level] = levelHeight;
                for (int ping = 0; ping < 2; ping++) {
                    bloomTexture[level][ping] = createHdrTexture(
                            "mcoo_bloom_L" + level + "_" + (ping == 0 ? "A" : "B"), levelWidth, levelHeight);
                    bloomFbo[level][ping] = createFramebuffer(
                            "mcoo_bloom_L" + level + "_" + (ping == 0 ? "A" : "B"),
                            bloomTexture[level][ping], -1);
                }
            }
            LOGGER.info("[clair_de_mcoo] Bloom GPU 资源已按需分配：mask={}x{} RGBA16F+depth，"
                            + "L0={}x{}，L1={}x{}，L2={}x{}（scale={}）",
                    maskWidth, maskHeight,
                    bloomWidth[0], bloomHeight[0],
                    bloomWidth[1], bloomHeight[1],
                    bloomWidth[2], bloomHeight[2], scale);
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("[clair_de_mcoo] Bloom GPU 资源分配失败，本帧跳过 Bloom", throwable);
            destroyBloomTargets();
            return false;
        } finally {
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
        }
    }

    private int createHdrTexture(String label, int width, int height) {
        int texture = GlStateManager._genTexture();
        if (texture <= 0) {
            throw new IllegalStateException(label + " glGenTextures 返回 0");
        }
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL30.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL30.GL_CLAMP_TO_EDGE);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA16F, width, height, 0,
                GL11.GL_RGBA, GL30.GL_HALF_FLOAT, (ByteBuffer) null);
        return texture;
    }

    private int createDepthTexture(String label, int width, int height) {
        int texture = GlStateManager._genTexture();
        if (texture <= 0) {
            throw new IllegalStateException(label + " glGenTextures 返回 0");
        }
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL30.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL30.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL30.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_DEPTH_COMPONENT24, width, height, 0,
                GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, (ByteBuffer) null);
        return texture;
    }

    private int createFramebuffer(String label, int colorTexture, int depthTexture) {
        int framebuffer = GlStateManager.glGenFramebuffers();
        if (framebuffer <= 0) {
            throw new IllegalStateException(label + " glGenFramebuffers 返回 0");
        }
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, framebuffer);
        GlStateManager._glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                GL11.GL_TEXTURE_2D, colorTexture, 0);
        if (depthTexture > 0) {
            GlStateManager._glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT,
                    GL11.GL_TEXTURE_2D, depthTexture, 0);
        }
        GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
        GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
        int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
        if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException(label + " FBO incomplete: status=0x" + Integer.toHexString(status));
        }
        return framebuffer;
    }

    public boolean isBloomAllocated() {
        return emissionMaskFbo > 0 && emissionMaskColor > 0 && emissionMaskDepth > 0;
    }

    public int emissionMaskFbo() {
        return emissionMaskFbo;
    }

    public int emissionMaskColorTexture() {
        return emissionMaskColor;
    }

    public int emissionMaskWidth() {
        return emissionMaskWidth;
    }

    public int emissionMaskHeight() {
        return emissionMaskHeight;
    }

    public int bloomFbo(int level, int ping) {
        return bloomFbo[level][ping];
    }

    public int bloomTexture(int level, int ping) {
        return bloomTexture[level][ping];
    }

    public int bloomWidth(int level) {
        return bloomWidth[level];
    }

    public int bloomHeight(int level) {
        return bloomHeight[level];
    }

    public int bloomPing() {
        return PING;
    }

    public int bloomPong() {
        return PONG;
    }

    /** 只释放 Bloom 资源；世界卸载 / resize 时调用。 */
    public void destroyBloomTargets() {
        laserMaskReady = false;
        for (int level = 0; level < BLOOM_LEVELS; level++) {
            for (int ping = 0; ping < 2; ping++) {
                if (bloomFbo[level][ping] > 0) {
                    try {
                        GlStateManager._glDeleteFramebuffers(bloomFbo[level][ping]);
                    } catch (Throwable ignored) {
                        // GL 上下文可能已经销毁
                    }
                    bloomFbo[level][ping] = -1;
                }
                if (bloomTexture[level][ping] > 0) {
                    try {
                        GlStateManager._deleteTexture(bloomTexture[level][ping]);
                    } catch (Throwable ignored) {
                        // GL 上下文可能已经销毁
                    }
                    bloomTexture[level][ping] = -1;
                }
            }
            bloomWidth[level] = -1;
            bloomHeight[level] = -1;
        }
        if (emissionMaskFbo > 0) {
            try {
                GlStateManager._glDeleteFramebuffers(emissionMaskFbo);
            } catch (Throwable ignored) {
                // GL 上下文可能已经销毁
            }
            emissionMaskFbo = -1;
        }
        if (emissionMaskColor > 0) {
            try {
                GlStateManager._deleteTexture(emissionMaskColor);
            } catch (Throwable ignored) {
                // GL 上下文可能已经销毁
            }
            emissionMaskColor = -1;
        }
        if (emissionMaskDepth > 0) {
            try {
                GlStateManager._deleteTexture(emissionMaskDepth);
            } catch (Throwable ignored) {
                // GL 上下文可能已经销毁
            }
            emissionMaskDepth = -1;
        }
        emissionMaskWidth = -1;
        emissionMaskHeight = -1;
    }

    /**
     * 确保“原场景颜色副本”纹理存在且与最终画面同尺寸（{@code RGBA8}）。
     *
     * @return 可用返回 true
     */
    public boolean ensureSceneColorCopy(int targetWidth, int targetHeight) {
        if (targetWidth <= 0 || targetHeight <= 0) {
            return false;
        }
        if (sceneColorCopy > 0
                && sceneColorCopyWidth == targetWidth
                && sceneColorCopyHeight == targetHeight) {
            return true;
        }
        destroySceneColorCopy();
        try {
            int texture = GlStateManager._genTexture();
            if (texture <= 0) {
                throw new IllegalStateException("sceneColorCopy glGenTextures 返回 0");
            }
            GlStateManager._activeTexture(GL13.GL_TEXTURE4);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(texture);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, targetWidth, targetHeight,
                    0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            sceneColorCopy = texture;
            sceneColorCopyWidth = targetWidth;
            sceneColorCopyHeight = targetHeight;
            LOGGER.info("[clair_de_mcoo] 延迟光斑：原场景颜色副本已分配 {}x{} RGBA8（unit 4）",
                    targetWidth, targetHeight);
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("[clair_de_mcoo] 延迟光斑：原场景颜色副本分配失败", throwable);
            destroySceneColorCopy();
            return false;
        }
    }

    /**
     * 把当前读帧缓冲（调用前必须是最终画面 FBO）的颜色拷进 {@link #sceneColorCopyTexture()}，
     * 并把纹理绑定到 {@code GL_TEXTURE4} 供片元着色器采样。
     *
     * <p>用 {@code glCopyTexSubImage2D} 而不是 {@code glBlitFramebuffer}：只读一次最终画面，
     * 不创建第二个 FBO，也不会在 Iris 自己的 FBO 缓存里制造 read/draw 绑定错位。</p>
     */
    public boolean copySceneColor(int targetWidth, int targetHeight) {
        if (sceneColorCopy <= 0
                || sceneColorCopyWidth != targetWidth
                || sceneColorCopyHeight != targetHeight) {
            return false;
        }
        try {
            GlStateManager._activeTexture(GL13.GL_TEXTURE4);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(sceneColorCopy);
            IrisPipelineAccess.drainGlErrors();
            GL11.glCopyTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, 0, 0, targetWidth, targetHeight);
            int error = GL11.glGetError();
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            if (error != 0) {
                LOGGER.warn("[clair_de_mcoo] 延迟光斑：场景颜色拷贝 glError=0x{}",
                        Integer.toHexString(error));
                return false;
            }
            return true;
        } catch (Throwable throwable) {
            LOGGER.debug("[clair_de_mcoo] 延迟光斑：场景颜色拷贝异常", throwable);
            return false;
        }
    }

    public int sceneColorCopyTexture() {
        return sceneColorCopy;
    }

    private void destroySceneColorCopy() {
        if (sceneColorCopy > 0) {
            try {
                GlStateManager._deleteTexture(sceneColorCopy);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            sceneColorCopy = -1;
        }
        sceneColorCopyWidth = -1;
        sceneColorCopyHeight = -1;
    }

    // Borrow only the color attachment, never an Iris FBO with a depth
    // attachment: our shaders need to sample the depth texture while drawing.
    boolean beginLens(int texture) {
        if (texture <= 0) return false;
        lensTexture = texture;
        return screenFramebuffer() != null;
    }

    void endLens() {
        lensTexture = -1;
    }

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
        int textureId = lensTexture > 0 ? lensTexture : glTexture.glId();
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
        if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
            framebuffer.destroy();
            LOGGER.warn("光束写入目标不完整，texture={} status={}", textureId, status);
            return null;
        }

        screenFramebuffer = framebuffer;
        screenTextureId = textureId;
        screenWidth = targetWidth;
        screenHeight = targetHeight;
        LOGGER.info("[clair_de_mcoo] IrisRenderTargets: {} (fbo={}, color0={}, {}x{}, FRAMEBUFFER_COMPLETE)",
                lensTexture > 0 ? "镜头输入 colortex0" : "mainRenderTarget", framebuffer.getId(),
                textureId, targetWidth, targetHeight);
        return framebuffer;
    }

    /** Same size as the screen. Call before binding the depth samplers (uses unit 0). */
    GlFramebuffer beamFramebuffer() {
        if (beamFramebuffer == null) {
            try {
                beamColor = createHdrTexture("beam accumulation", screenWidth, screenHeight);
                beamFramebuffer = new GlFramebuffer();
                beamFramebuffer.addColorAttachment(0, beamColor);
                beamFramebuffer.drawBuffers(new int[]{0});
                if (beamFramebuffer.getStatus() != GL30.GL_FRAMEBUFFER_COMPLETE) {
                    throw new IllegalStateException("Incomplete beam framebuffer");
                }
            } catch (RuntimeException failure) {
                destroyBeamFramebuffer();
                LOGGER.warn("光束浮点缓冲创建失败，回退到直接合成", failure);
                return screenFramebuffer;
            } finally {
                GlStateManager._bindTexture(0);
            }
        }
        return beamFramebuffer;
    }

    int beamColorTexture() {
        return beamColor;
    }

    private void destroyBeamFramebuffer() {
        if (beamFramebuffer != null) beamFramebuffer.destroy();
        if (beamColor > 0) GlStateManager._deleteTexture(beamColor);
        beamFramebuffer = null;
        beamColor = -1;
    }

    private void destroyScreenFramebuffer() {
        destroyBeamFramebuffer();
        if (screenFramebuffer != null) {
            try {
                // GlFramebuffer#destroy 只删除 FBO 对象；颜色纹理归 Minecraft，绝不能在这里释放。
                screenFramebuffer.destroy();
            } catch (Throwable throwable) {
                LOGGER.debug("[clair_de_mcoo] IrisRenderTargets: 旧屏幕空间 FBO 已经随 GL 上下文一起销毁", throwable);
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
        halfDepth = false;
        full.destroy();
        opaque.destroy();
        destroyBloomTargets();
        destroySceneColorCopy();
        destroyScreenFramebuffer();
        if (scratch != null) {
            try {
                scratch.destroyBuffers();
                LOGGER.info("[clair_de_mcoo] IrisRenderTargets: 已销毁自有离屏目标");
            } catch (Throwable throwable) {
                LOGGER.debug("[clair_de_mcoo] IrisRenderTargets: 自有离屏目标销毁异常", throwable);
            }
            scratch = null;
        }
        width = -1;
        height = -1;
    }

    public boolean isAllocated() {
        return scratch != null || screenFramebuffer != null || isBloomAllocated() || sceneColorCopy > 0;
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }
}
