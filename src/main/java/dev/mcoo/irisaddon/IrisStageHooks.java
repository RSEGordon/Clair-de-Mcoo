package dev.mcoo.irisaddon;

import java.util.HashSet;
import java.util.Set;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.textures.GpuTexture;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.RenderTargets;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Iris 渲染阶段回调的统一出口。
 *
 * <p>Mixin 只做“打点”，这里负责：</p>
 * <ul>
 *   <li>阴影 pass 严格跳过；</li>
 *   <li>Shaderpack 切换 / Reload / 分辨率变化时重建自有资源并刷新诊断；</li>
 *   <li>final pass（色调映射）之后、HUD 之前绘制体积光锥与 Block Display Bloom；</li>
 *   <li>管线 destroy / 世界卸载 / 客户端退出时释放 GPU 资源并清空候选队列。</li>
 * </ul>
 *
 * <p>诊断探针默认关闭：只有 {@code -Dmcoo.iris.probe=true} 时才分配 scratch 资源、
 * 打印阶段信息并绘制探针。</p>
 */
public final class IrisStageHooks {
    private static final Logger LOGGER = LoggerFactory.getLogger(McooLightIrisAddon.MOD_ID + "/probe");

    private static final boolean ENABLED = Boolean.getBoolean("mcoo.iris.probe");

    private static final IrisRenderTargets RENDER_TARGETS = new IrisRenderTargets();
    private static final IrisProbePass PROBE = new IrisProbePass();
    private static final FinalPassPipeline PASSES = new FinalPassPipeline();
    private static final Set<String> LOGGED_STAGES = new HashSet<>();

    static {
        // This class is only loaded after the Iris mixin config has actually been applied,
        // so this is the authoritative "stage hooks are live" signal.
        FrameContext.markReady();
    }

    private static int lastVersion = Integer.MIN_VALUE;
    private static String lastPack = "";
    private static int lastWidth = -1;
    private static int lastHeight = -1;
    private static boolean reportPending = true;
    private static boolean resourcesReady;
    private static boolean shadowSkipLogged;
    private static volatile boolean inWorldRender;
    private static IrisRenderingPipeline drawnBeforeLens;

    private IrisStageHooks() {
    }

    public static boolean enabled() {
        return ENABLED;
    }

    /** 当前是否处于主世界渲染阶段（避免拦截机库 3D PiP 预览等 GUI 内渲染）。 */
    public static boolean isInWorldRender() {
        return inWorldRender;
    }

    public static void onBeginLevelRendering(IrisRenderingPipeline pipeline) {
        drawnBeforeLens = null;
        inWorldRender = true;
        RENDER_TARGETS.beginDepth(ShaderLayout.of(pipeline));
        FrameContext.begin();
        if (pipeline == null) {
            return;
        }
        if (skipShadowPass()) {
            return;
        }
        FrameContext.markReady();
        if (!ENABLED) {
            return;
        }
        try {
            synchronize(pipeline);
            logStageOnce(pipeline, "beginLevelRendering RETURN");
        } catch (Throwable throwable) {
            logFailure("beginLevelRendering", throwable);
        }
    }

    public static void onBeginHand(IrisRenderingPipeline pipeline) {
        if (!ENABLED || pipeline == null || skipShadowPass()) {
            return;
        }
        try {
            synchronize(pipeline);
            logStageOnce(pipeline, "beginHand HEAD (pre-hand depth copy)");
        } catch (Throwable throwable) {
            logFailure("beginHand", throwable);
        }
    }

    public static void onBeginTranslucents(IrisRenderingPipeline pipeline) {
        if (!ENABLED || pipeline == null || skipShadowPass()) {
            return;
        }
        try {
            synchronize(pipeline);
            logStageOnce(pipeline, "beginTranslucents HEAD (pre-translucent depth copy)");
        } catch (Throwable throwable) {
            logFailure("beginTranslucents", throwable);
        }
    }

    /** 半透明几何之前、deferred 之后（保留的日志点，不绘制）。 */
    public static void onAfterDeferredBeforeTranslucents(IrisRenderingPipeline pipeline) {
        if (!ENABLED || pipeline == null || skipShadowPass()) {
            return;
        }
        try {
            synchronize(pipeline);
            logStageOnce(pipeline, "afterDeferredBeforeTranslucents RETURN (hook retained, no draw)");
        } catch (Throwable throwable) {
            logFailure("afterDeferredBeforeTranslucents", throwable);
        }
    }

    /** Only packs with an identified full-screen lens use this hook. */
    public static void onBeforeFinalPass(IrisRenderingPipeline pipeline) {
        if (pipeline == null || drawnBeforeLens != null) return;
        try {
            RenderTarget target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
            if (target == null) return;
            int texture = IrisPipelineAccess.lensInput(pipeline, target.width, target.height);
            if (texture <= 0 || skipShadowPass()) return;
            try {
                if (!RENDER_TARGETS.beginLens(texture)) return;
                drawnBeforeLens = pipeline;
                PASSES.render(pipeline, RENDER_TARGETS);
            } finally {
                RENDER_TARGETS.endLens();
            }
        } catch (RuntimeException | LinkageError error) {
            logFailure("before final lens", error);
        }
    }

    /** Most packs receive the optics here, after tone mapping and before the HUD. */
    public static void onAfterFinalPass(IrisRenderingPipeline pipeline) {
        boolean rendered = pipeline != null && pipeline == drawnBeforeLens;
        drawnBeforeLens = null;
        if (pipeline == null) {
            return;
        }
        if (skipShadowPass()) {
            FrameContext.clearTransient();
            return;
        }
        if (ENABLED) {
            try {
                synchronize(pipeline);
                logAfterFinalPassDepth(pipeline);
                PROBE.render3d(pipeline, RENDER_TARGETS);
                PROBE.renderScreenOverlay(RENDER_TARGETS);
                logStageOnce(pipeline, "afterFinalPass (3D depth probe + screen overlay -> mainRenderTarget)");
            } catch (Throwable throwable) {
                logFailure("probe render3d+renderScreenOverlay", throwable);
            }
        }
        if (!rendered) PASSES.render(pipeline, RENDER_TARGETS);
    }

    private static void logAfterFinalPassDepth(IrisRenderingPipeline pipeline) {
        if (!LOGGED_STAGES.add("afterFinalPass depth")) {
            return;
        }
        RenderTargets targets = IrisPipelineAccess.renderTargets(pipeline);
        GpuTexture depth = targets.getDepthTexture();
        boolean usable = depth != null && !depth.isClosed();
        Minecraft minecraft = Minecraft.getInstance();
        String mainTarget = "?";
        if (minecraft != null && minecraft.gameRenderer != null && minecraft.gameRenderer.mainRenderTarget() != null) {
            RenderTarget target = minecraft.gameRenderer.mainRenderTarget();
            mainTarget = target.width + "x" + target.height
                    + " " + IrisPipelineAccess.describeTexture(target.getColorTexture());
        }
        LOGGER.info("[Clair de Mcoo/probe] afterFinalPass: sceneDepthUsable={} depth={} noTranslucents={} noHand={}",
                usable,
                IrisPipelineAccess.describeTexture(depth),
                IrisPipelineAccess.describeTexture(targets.getDepthTextureNoTranslucents()),
                IrisPipelineAccess.describeTexture(targets.getDepthTextureNoHand()));
        LOGGER.info("[Clair de Mcoo/probe] afterFinalPass: mainRenderTarget={}; depthConvention={}; reverseZ={}; glError={}",
                mainTarget, IrisPipelineAccess.depthConvention(pipeline),
                IrisPipelineAccess.reverseZ(pipeline), IrisPipelineAccess.drainGlErrors());
    }

    public static void onFinalizeLevelRendering(IrisRenderingPipeline pipeline) {
        inWorldRender = false;
        if (!ENABLED || pipeline == null || skipShadowPass()) {
            return;
        }
        try {
            logStageOnce(pipeline, "finalizeLevelRendering RETURN");
        } catch (Throwable throwable) {
            logFailure("finalizeLevelRendering", throwable);
        }
    }

    public static void onFinalizeGameRendering(IrisRenderingPipeline pipeline) {
        if (!ENABLED || pipeline == null) {
            return;
        }
        logStageOnce(pipeline, "finalizeGameRendering HEAD (color space conversion)");
    }

    public static void onPipelineDestroy(IrisRenderingPipeline pipeline) {
        inWorldRender = false;
        LOGGER.info("Iris 管线 destroy：释放光束 Pass / Bloom Pass / 探针程序 / 自有离屏目标 / mainRenderTarget FBO");
        releaseAll();
    }

    public static void onWorldUnload() {
        inWorldRender = false;
        VoxyLights.shutdown();
        LOGGER.info("世界卸载：释放光束 Pass / Bloom Pass / 探针 GPU 资源并清空候选队列");
        releaseAll();
    }

    public static void onClientShutdown() {
        VoxyLights.shutdown();
        LOGGER.info("客户端退出：释放光束 Pass / Bloom Pass / 探针 GPU 资源并清空候选队列");
        releaseAll();
    }

    private static void releaseAll() {
        drawnBeforeLens = null;
        LabMaterials.reset();
        IrisBloomCollector.resetCache();
        BlockDisplayPerfCache.reset();
        PASSES.destroy();
        PROBE.destroy();
        RENDER_TARGETS.destroy();
        FrameContext.reset();
        resetState();
    }

    private static boolean skipShadowPass() {
        boolean shadow = IrisPipelineAccess.shadowPass();
        if (shadow && !shadowSkipLogged) {
            shadowSkipLogged = true;
            LOGGER.info("处于 Iris shadow pass（IrisApi={}, ShadowRenderingState={}），跳过全部光束/辉光绘制",
                    IrisPipelineAccess.safeIrisApiShadow(), IrisPipelineAccess.safeShadowState());
        }
        return shadow;
    }

    private static void synchronize(IrisRenderingPipeline pipeline) {
        int version = IrisPipelineAccess.shaderReloadVersion();
        String pack = IrisPipelineAccess.packName();
        int width = IrisPipelineAccess.width(pipeline);
        int height = IrisPipelineAccess.height(pipeline);

        boolean packChanged = version != lastVersion || !pack.equals(lastPack);
        if (packChanged) {
            if (resourcesReady) {
                IrisBloomCollector.resetCache();
                BlockDisplayPerfCache.reset();
                PROBE.destroy();
                PASSES.resetBloom();
                RENDER_TARGETS.destroy();
                // A reload can occur after beginLevelRendering in probe mode.
                // Keep the first frame on the new pipeline's depth layout.
                RENDER_TARGETS.beginDepth(ShaderLayout.of(pipeline));
            }
            lastVersion = version;
            lastPack = pack;
            lastWidth = width;
            lastHeight = height;
            LOGGED_STAGES.clear();
            shadowSkipLogged = false;
            reportPending = true;
            resourcesReady = false;
            LOGGER.info("检测到 Shaderpack 切换/重载：pack={} versionCounter={} scene={}x{}",
                    pack, version, width, height);
        }

        if (width != lastWidth || height != lastHeight) {
            int oldWidth = lastWidth;
            int oldHeight = lastHeight;
            lastWidth = width;
            lastHeight = height;
            LOGGED_STAGES.clear();
            reportPending = true;
            LOGGER.info("场景尺寸变化：{}x{} -> {}x{}，重建自有离屏目标",
                    oldWidth, oldHeight, width, height);
        }

        if (!resourcesReady || width != RENDER_TARGETS.width() || height != RENDER_TARGETS.height()) {
            RENDER_TARGETS.ensureScratch(width, height);
            PROBE.ensureInitialized();
            resourcesReady = true;
            // Creating targets / querying FBO status may rebind the FBO; restore Iris state.
            IrisPipelineAccess.forceBindDefault(pipeline);
        }

        if (reportPending) {
            IrisPipelineAccess.logDiagnostics(pipeline);
            reportPending = false;
            IrisPipelineAccess.forceBindDefault(pipeline);
        }
    }

    private static void logStageOnce(IrisRenderingPipeline pipeline, String stage) {
        if (LOGGED_STAGES.add(stage)) {
            IrisPipelineAccess.logStage(pipeline, stage);
        }
    }

    static void logFailure(String where, Throwable throwable) {
        LOGGER.error("Iris 阶段 {} 失败（已捕获，不影响正常渲染）", where, throwable);
    }

    private static void resetState() {
        lastVersion = Integer.MIN_VALUE;
        lastPack = "";
        lastWidth = -1;
        lastHeight = -1;
        reportPending = true;
        resourcesReady = false;
        shadowSkipLogged = false;
        LOGGED_STAGES.clear();
    }
}
