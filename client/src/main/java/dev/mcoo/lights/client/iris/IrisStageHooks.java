package dev.mcoo.lights.client.iris;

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
 * Iris 阶段回调的统一出口。
 *
 * <p>Mixin 只做“打点”，这里负责：</p>
 * <ul>
 *   <li>阴影 pass 严格跳过；</li>
 *   <li>Shaderpack 切换 / Reload / 分辨率变化时重建自有资源并刷新探针日志；</li>
 *   <li>把 3D 深度探针挂到“deferred 之后、半透明之前”，把屏幕空间叠加探针挂到
 *       “final pass（色调映射）之后、HUD 之前”，后者固定写 MC 主渲染目标，
 *       与 Shaderpack 的 colortex 布局无关；</li>
 *   <li>管线 destroy / 世界卸载 / 客户端退出时释放 GPU 资源。</li>
 * </ul>
 *
 * <p>默认关闭：只有 {@code -Dmcoo.iris.probe=true} 时才分配资源、打印诊断和绘制探针。</p>
 */
public final class IrisStageHooks {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcoo_lights/probe");

    private static final boolean ENABLED = Boolean.getBoolean("mcoo.iris.probe");

    private static final IrisRenderTargets RENDER_TARGETS = new IrisRenderTargets();
    private static final IrisProbePass PROBE = new IrisProbePass();
    private static final IrisBeamRenderer BEAM = new IrisBeamRenderer();
    private static final IrisBloomRenderer BLOOM = new IrisBloomRenderer();
    private static final Set<String> LOGGED_STAGES = new HashSet<>();

    static {
        // 本类只在 Iris Mixin 真正应用后才会被加载；标记“阶段钩子已就绪”，
        // SearchlightCone#submit 才会把光束改为登记候选，而不是提交 SubmitNodeCollector。
        IrisBeamCollector.setStageReady(true);
        IrisBloomCollector.setStageReady(true);
    }

    private static int lastVersion = Integer.MIN_VALUE;
    private static String lastPack = "";
    private static int lastWidth = -1;
    private static int lastHeight = -1;
    private static boolean reportPending = true;
    private static boolean resourcesReady;
    private static boolean shadowSkipLogged;

    private IrisStageHooks() {
    }

    public static boolean enabled() {
        return ENABLED;
    }

    public static void onBeginLevelRendering(IrisRenderingPipeline pipeline) {
        // 每帧先清空上一帧候选，防止残留幽灵光束 / 幽灵辉光；热重载配置也在这里做 1 秒节流检查。
        IrisBeamCollector.beginFrame();
        IrisBloomCollector.beginFrame();
        IrisAddonConfig.reloadIfChanged();
        if (pipeline == null) {
            return;
        }
        if (skipShadowPass()) {
            return;
        }
        IrisBeamCollector.setStageReady(true);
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

    /**
     * 半透明几何之前、deferred 之后。
     *
     * <p>Phase 1 的 3D 探针已经<b>不再</b>在这里绘制：实测把探针写进 {@code colortex0}
     * 会被 Iteration T/RP 的 composite 天空/云/路径追踪 Pass 覆盖（天空背景被擦除），
     * 剩余像素还会被后续光照/色调映射错误调制。这个钩子保留为空日志点，
     * Phase 2/3 若确实需要在这个时刻读取状态仍可挂接。</p>
     */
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

    /**
     * final pass（色调映射）之后、HUD 之前：3D 深度探针 + 屏幕空间合成探针。
     *
     * <p>{@code FinalPassRenderer.renderFinalPass()} 完成后，完整 3D 世界画面（地形 +
     * 天空 + 云 + 水 + 玻璃 + 色调映射）必然在
     * {@code mainRenderTarget().getColorTexture()} 中，HUD/GUI 还没绘制；此时 Iris 的
     * {@code depthtex1} 仍完好。两个探针都写这张纹理，与 Shaderpack 内部 colortex /
     * ping-pong 完全无关：先画需要深度遮挡的 3D 条纹板，再画屏幕空间指示块。</p>
     */
    public static void onAfterFinalPass(IrisRenderingPipeline pipeline) {
        if (pipeline == null) {
            return;
        }
        if (skipShadowPass()) {
            IrisBeamCollector.clear();
            IrisBloomCollector.clear();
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
        try {
            // Phase 2 主体：final pass 之后、HUD 之前，把本帧收集到的探照灯光束画进
            // mainRenderTarget；无候选时内部立即 return，零 GPU 开销。
            BEAM.render(pipeline, RENDER_TARGETS);
        } catch (Throwable throwable) {
            logFailure("IrisBeamRenderer", throwable);
            IrisBeamCollector.clear();
        }
        try {
            // Phase 3 主体：紧接光束之后合成 Block Display 多级 HDR Bloom；
            // 无候选时内部直接 return，不分配 FBO、不跑任何 GPU Pass。
            BLOOM.render(pipeline, RENDER_TARGETS);
        } catch (Throwable throwable) {
            logFailure("IrisBloomRenderer", throwable);
            IrisBloomCollector.clear();
        }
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
        LOGGER.info("[mcoo_lights/probe] afterFinalPass: Iris 场景深度仍可用={} depth={} noTranslucents={} noHand={}",
                usable,
                IrisPipelineAccess.describeTexture(depth),
                IrisPipelineAccess.describeTexture(targets.getDepthTextureNoTranslucents()),
                IrisPipelineAccess.describeTexture(targets.getDepthTextureNoHand()));
        LOGGER.info("[mcoo_lights/probe] afterFinalPass: 屏幕空间目标 mainRenderTarget={}; depthConvention={}; reverseZ={}; glError={}",
                mainTarget, IrisPipelineAccess.depthConvention(pipeline),
                IrisPipelineAccess.reverseZ(pipeline), IrisPipelineAccess.drainGlErrors());
    }

    public static void onFinalizeLevelRendering(IrisRenderingPipeline pipeline) {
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
        LOGGER.info("[mcoo_lights] Iris 管线 destroy：释放光束 Pass / Bloom Pass / 探针程序 / 自有离屏目标 / mainRenderTarget FBO");
        BEAM.destroy();
        BLOOM.destroy();
        PROBE.destroy();
        RENDER_TARGETS.destroy();
        IrisBeamCollector.clear();
        IrisBloomCollector.clear();
        resetState();
    }

    public static void onWorldUnload() {
        LOGGER.info("[mcoo_lights] 世界卸载：释放光束 Pass / Bloom Pass / 探针 GPU 资源并清空候选队列");
        BEAM.destroy();
        BLOOM.destroy();
        PROBE.destroy();
        RENDER_TARGETS.destroy();
        IrisBeamCollector.clear();
        IrisBloomCollector.clear();
        resetState();
    }

    public static void onClientShutdown() {
        LOGGER.info("[mcoo_lights] 客户端退出：释放光束 Pass / Bloom Pass / 探针 GPU 资源并清空候选队列");
        BEAM.destroy();
        BLOOM.destroy();
        PROBE.destroy();
        RENDER_TARGETS.destroy();
        IrisBeamCollector.clear();
        IrisBloomCollector.clear();
        resetState();
    }

    private static boolean skipShadowPass() {
        boolean shadow = IrisPipelineAccess.shadowPass();
        if (shadow && ENABLED && !shadowSkipLogged) {
            shadowSkipLogged = true;
            LOGGER.info("[mcoo_lights/probe] 处于 Iris shadow pass（IrisApi={}, ShadowRenderingState={}），跳过全部探针绘制",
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
                PROBE.destroy();
                BLOOM.destroy();
                RENDER_TARGETS.destroy();
            }
            lastVersion = version;
            lastPack = pack;
            lastWidth = width;
            lastHeight = height;
            LOGGED_STAGES.clear();
            shadowSkipLogged = false;
            reportPending = true;
            resourcesReady = false;
            LOGGER.info("[mcoo_lights/probe] 检测到 Shaderpack 切换/重载：pack={} versionCounter={} scene={}x{}",
                    pack, version, width, height);
        }

        if (width != lastWidth || height != lastHeight) {
            int oldWidth = lastWidth;
            int oldHeight = lastHeight;
            lastWidth = width;
            lastHeight = height;
            LOGGED_STAGES.clear();
            reportPending = true;
            LOGGER.info("[mcoo_lights/probe] 场景尺寸变化：{}x{} -> {}x{}，重建自有离屏目标",
                    oldWidth, oldHeight, width, height);
        }

        if (!resourcesReady) {
            RENDER_TARGETS.ensureScratch(width, height);
            PROBE.ensureInitialized();
            resourcesReady = true;
            // 创建 TextureTarget / 查询 FBO status 可能改绑 FBO，这里恢复 Iris 当前默认目标。
            IrisPipelineAccess.forceBindDefault(pipeline);
        }

        if (reportPending) {
            IrisPipelineAccess.logDiagnostics(pipeline);
            reportPending = false;
            // logDiagnostics 会对 defaultFB / defaultFBAlt 做 getStatus()，后者会改绑 FBO。
            IrisPipelineAccess.forceBindDefault(pipeline);
        }
    }

    private static void logStageOnce(IrisRenderingPipeline pipeline, String stage) {
        if (LOGGED_STAGES.add(stage)) {
            IrisPipelineAccess.logStage(pipeline, stage);
        }
    }

    private static void logFailure(String where, Throwable throwable) {
        LOGGER.error("[mcoo_lights/probe] 探针阶段 {} 失败（已捕获，不影响正常渲染）", where, throwable);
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
