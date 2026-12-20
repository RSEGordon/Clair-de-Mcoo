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
    private static final VolumetricBeamRenderer BEAM = new VolumetricBeamRenderer();
    /** Round 2B：飞机灯罩自发光面 + 屏幕空间点光源光晕 + v1.6.0 翼尖涡流丝带 + v1.9.1 Voxy/世界孤立亮点星芒。 */
    private static final IrisWingtipTrailRenderer WINGTIP_TRAIL = new IrisWingtipTrailRenderer();
    private static final IrisJetFlameRenderer JET_FLAME = new IrisJetFlameRenderer();
    private static final IrisGroundEffectsRenderer GROUND_EFFECTS = new IrisGroundEffectsRenderer();
    private static final IrisLampFaceRenderer LAMP = new IrisLampFaceRenderer();
    private static final IrisPointLightRenderer POINT_LIGHT = new IrisPointLightRenderer();
    private static final IrisBloomRenderer BLOOM = new IrisBloomRenderer();
    private static final Set<String> LOGGED_STAGES = new HashSet<>();

    static {
        // This class is only loaded after the Iris mixin config has actually been applied,
        // so this is the authoritative "stage hooks are live" signal.
        VolumetricBeamCollector.setStageReady(true);
        IrisBloomCollector.setStageReady(true);
        IrisLampFaceCollector.setStageReady(true);
        IrisPointLightCollector.setStageReady(true);
        IrisWingtipTrailCollector.setStageReady(true);
        IrisJetFlameCollector.setStageReady(true);
        IrisGroundEffectsCollector.setStageReady(true);
    }

    private static int lastVersion = Integer.MIN_VALUE;
    private static String lastPack = "";
    private static int lastWidth = -1;
    private static int lastHeight = -1;
    private static boolean reportPending = true;
    private static boolean resourcesReady;
    private static boolean shadowSkipLogged;
    private static volatile boolean inWorldRender;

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
        inWorldRender = true;
        // Clear last frame's candidates (no ghost beams / ghost bloom) and hot-reload config.
        VolumetricBeamCollector.beginFrame();
        IrisBloomCollector.beginFrame();
        BlockDisplayPerfCache.beginFrame();
        IrisLampFaceCollector.beginFrame();
        IrisPointLightCollector.beginFrame();
        IrisJetFlameCollector.beginFrame();
        IrisAddonConfig.reloadIfChanged();
        if (pipeline == null) {
            return;
        }
        if (skipShadowPass()) {
            return;
        }
        VolumetricBeamCollector.setStageReady(true);
        IrisBloomCollector.setStageReady(true);
        IrisLampFaceCollector.setStageReady(true);
        IrisPointLightCollector.setStageReady(true);
        IrisWingtipTrailCollector.setStageReady(true);
        IrisJetFlameCollector.setStageReady(true);
        IrisGroundEffectsCollector.setStageReady(true);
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

    /**
     * final pass（色调映射）之后、HUD 之前：体积光锥 + Block Display Bloom。
     *
     * <p>{@code FinalPassRenderer.renderFinalPass()} 完成后，完整 3D 世界画面必然在
     * {@code mainRenderTarget().getColorTexture()} 中，HUD/GUI 还没绘制，此时 Iris 的
     * {@code depthtex1} 仍完好。两个 Pass 都写这张纹理，与 Shaderpack 内部 colortex /
     * ping-pong 完全无关。</p>
     */
    public static void onAfterFinalPass(IrisRenderingPipeline pipeline) {
        if (pipeline == null) {
            return;
        }
        if (skipShadowPass()) {
            VolumetricBeamCollector.clear();
            IrisBloomCollector.clear();
            IrisLampFaceCollector.clear();
            IrisPointLightCollector.clear();
            IrisJetFlameCollector.clear();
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
            VolumetricBeamCollector.recoverSearchlights();
        } catch (RuntimeException failure) {
            logFailure("searchlight recovery", failure);
        }
        PassTimings.startFrame();
        // Keep the shared 3D voxel grid updated once per frame whenever beams, trails, OR bloom need
        // glass-vs-player depth disambiguation (players render in depthtex0 only).
        if (!VolumetricBeamCollector.candidates().isEmpty()
                || !IrisWingtipTrailCollector.isEmpty()
                || !IrisJetFlameCollector.isEmpty()
                || IrisBloomCollector.hasGeometry()
                || IrisLampFaceCollector.hasGeometry()) {
            BEAM.syncVoxelGrid(Minecraft.getInstance());
        }
        PassTimings.mark(1);
        // Iris 1.11.4+ 保留 MC 26.2 原生 GL_ZERO_TO_ONE 裁剪空间；临时切回标准 [-1, 1]
        // 供本模组全部 OpenGL 3.3 Pass 使用，finally 里无条件恢复，绝不影响后续 HUD。
        int savedClipDepthMode = IrisPipelineAccess.pushStandardClipControl();
        try {
            try {
                // v2.1.0: 在 BEAM.render() 清空光束候选之前快照本帧全部光束与点光源（尾灯/刹车灯/转向灯/探照灯），
                // 供后续 3D 体积烧胎烟与路面扬尘做实时内部散射照亮！
                Minecraft mc = Minecraft.getInstance();
                net.minecraft.world.phys.Vec3 eye = (mc != null && mc.gameRenderer != null
                        && mc.gameRenderer.mainCamera() != null)
                        ? mc.gameRenderer.mainCamera().position() : null;
                GROUND_EFFECTS.captureLights(VolumetricBeamCollector.candidates(),
                        IrisPointLightCollector.scatterLights(),
                        IrisBloomCollector.candidates(), eye);
                // v2.1.0 Pass A: 地面刹车印/车辙印必须在 BEAM 之前画在路面上，
                // 这样大灯体积光束和地面光斑会自然照在刹车印上方，绝不穿到光束前面！
                GROUND_EFFECTS.renderSkids(pipeline, RENDER_TARGETS);
            } catch (Throwable throwable) {
                logFailure("IrisGroundEffectsRenderer(skids)", throwable);
            }
            PassTimings.mark(2);
            boolean beamsComplete = false;
            try {
                if (!ClairHdrApi.listeners.isEmpty() || !ClairHdrApiV2.listeners.isEmpty()) {
                    var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
                    HdrPhotoFrame.begin(target.width, target.height);
                    HdrLightCapture.begin(target.width, target.height);
                }
                BEAM.render(pipeline, RENDER_TARGETS);
                beamsComplete = true;
            } catch (Throwable throwable) {
                logFailure("VolumetricBeamRenderer", throwable);
                VolumetricBeamCollector.clear();
            } finally {
                HdrLightCapture.finish(beamsComplete);
            }
            PassTimings.mark(3);
            try {
                // v1.6.0 / v1.8.1: cinematic GPU wingtip vortex + true 3D volumetric contrail clouds
                // with full depthtex0/depthtex1 + 3D voxel grid player-occlusion disambiguation.
                WINGTIP_TRAIL.render(pipeline, RENDER_TARGETS, BEAM.voxelGrid());
            } catch (Throwable throwable) {
                logFailure("IrisWingtipTrailRenderer", throwable);
                IrisWingtipTrailCollector.clear();
            }
            PassTimings.mark(4);
            try {
                // v2.1.0 Pass B: 3D 体积烧胎浓烟与路面彩色扬尘（在 BEAM/TRAIL 之后、LAMP/POINT_LIGHT 之前）
                GROUND_EFFECTS.renderPuffs(pipeline, RENDER_TARGETS);
            } catch (Throwable throwable) {
                logFailure("IrisGroundEffectsRenderer(puffs)", throwable);
                IrisGroundEffectsCollector.clear();
            }
            PassTimings.mark(5);
            try {
                // Round 2B: luminous lamp lenses first (they are the actual emissive surfaces),
                // then the screen-space point-light halos, then HDR bloom (which also eats the lenses).
                LAMP.render(pipeline, RENDER_TARGETS);
            } catch (Throwable throwable) {
                logFailure("IrisLampFaceRenderer", throwable);
                IrisLampFaceCollector.clear();
            }
            PassTimings.mark(6);
            try {
                WorldLightBlockScanner.collect(Minecraft.getInstance());
                FireworkLights.submit();
            } catch (Throwable throwable) {
                logFailure("WorldLightBlockScanner", throwable);
            }
            PassTimings.mark(7);
            // Keep the compact Mach cells out of the isolated point-source starburst detector.
            try {
                JET_FLAME.render(pipeline, RENDER_TARGETS, BEAM.voxelGrid());
            } catch (Throwable throwable) {
                logFailure("IrisJetFlameRenderer", throwable);
                IrisJetFlameCollector.clear();
            }
            try {
                POINT_LIGHT.render(pipeline, RENDER_TARGETS, BEAM.voxelGrid());
            } catch (Throwable throwable) {
                logFailure("IrisPointLightRenderer", throwable);
                IrisPointLightCollector.clear();
            }
            PassTimings.mark(8);
            try {
                BLOOM.render(pipeline, RENDER_TARGETS, BEAM.voxelGrid());
            } catch (Throwable throwable) {
                logFailure("IrisBloomRenderer", throwable);
                IrisBloomCollector.clear();
                IrisLampFaceCollector.clear();
            }
        } finally {
            try { HdrPhotoFrame.finish(); }
            finally {
                PassTimings.mark(9);
                IrisPipelineAccess.popClipControl(savedClipDepthMode);
            }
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
        LabMaterials.reset();
        IrisBloomCollector.resetCache();
        BlockDisplayPerfCache.reset();
        PassTimings.destroy();
        GpuVoxelGrid.invalidateAll();
        BEAM.destroy();
        WINGTIP_TRAIL.destroy();
        JET_FLAME.destroy();
        GROUND_EFFECTS.destroy();
        LAMP.destroy();
        POINT_LIGHT.destroy();
        BLOOM.destroy();
        PROBE.destroy();
        RENDER_TARGETS.destroy();
        VolumetricBeamCollector.clear();
        IrisBloomCollector.clear();
        IrisLampFaceCollector.clear();
        IrisPointLightCollector.clear();
        IrisJetFlameCollector.clear();
        IrisGroundEffectsCollector.clear();
        VolumetricBeamCollector.forgetSearchlights();
        WorldLightBlockScanner.clear();
        FireworkLights.clear();
        ConeOcclusion2D.clear();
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

        if (!resourcesReady) {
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

    private static void logFailure(String where, Throwable throwable) {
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
