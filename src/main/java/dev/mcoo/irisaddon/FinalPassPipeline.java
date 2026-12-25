package dev.mcoo.irisaddon;

import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.minecraft.client.Minecraft;

import static dev.mcoo.irisaddon.IrisStageHooks.logFailure;

/** Render-thread owner of the post-Iris passes. Timing slots are part of the benchmark logs. */
final class FinalPassPipeline {
    private final GpuVoxelGrid voxels = new GpuVoxelGrid();
    private final VolumetricBeamRenderer beams = new VolumetricBeamRenderer(voxels);
    private final IrisWingtipTrailRenderer trails = new IrisWingtipTrailRenderer();
    private final IrisJetFlameRenderer jets = new IrisJetFlameRenderer();
    private final IrisGroundEffectsRenderer ground = new IrisGroundEffectsRenderer();
    private final IrisLampFaceRenderer lamps = new IrisLampFaceRenderer();
    private final IrisPointLightRenderer points = new IrisPointLightRenderer();
    private final IrisBloomRenderer bloom = new IrisBloomRenderer();

    void render(IrisRenderingPipeline pipeline, IrisRenderTargets targets) {
        try {
            VolumetricBeamCollector.recoverSearchlights();
        } catch (RuntimeException failure) {
            logFailure("searchlight recovery", failure);
        }
        if (targets != null) targets.laserMaskReady = false;
        PassTimings.startFrame();
        // Keep the shared 3D voxel grid updated once per frame whenever beams, trails, OR bloom need
        // glass-vs-player depth disambiguation (players render in depthtex0 only).
        if (FrameContext.needsVoxelGrid()) {
            voxels.sync(Minecraft.getInstance());
        }
        PassTimings.mark(1);
        // Iris 1.11.4+ 保留 MC 26.2 原生 GL_ZERO_TO_ONE 裁剪空间；临时切回标准 [-1, 1]
        // 供本模组全部 OpenGL 3.3 Pass 使用，finally 里无条件恢复，绝不影响后续 HUD。
        int savedClipDepthMode = IrisPipelineAccess.pushStandardClipControl();
        try {
            renderSkids(pipeline, targets);
            PassTimings.mark(2);
            renderBeams(pipeline, targets);
            PassTimings.mark(3);
            renderAtmosphere(pipeline, targets);
            renderLights(pipeline, targets);
        } finally {
            IrisPipelineAccess.popClipControl(savedClipDepthMode);
            try {
                if (HdrPhotoFrame.scene() != null) EditorOptics.capture.run();
            } catch (RuntimeException | LinkageError error) {
                logFailure("Vector3 HDR capture", error);
            } finally {
                try { HdrPhotoFrame.finish(); }
                finally { PassTimings.mark(9); }
            }
        }
    }

    private void renderSkids(IrisRenderingPipeline pipeline, IrisRenderTargets targets) {
        try {
            // v2.1.0: 在光束阶段结束之前快照本帧全部光束与点光源（尾灯/刹车灯/转向灯/探照灯），
            // 供后续 3D 体积烧胎烟与路面扬尘做实时内部散射照亮！
            Minecraft mc = Minecraft.getInstance();
            net.minecraft.world.phys.Vec3 eye = (mc != null && mc.gameRenderer != null
                    && mc.gameRenderer.mainCamera() != null)
                    ? mc.gameRenderer.mainCamera().position() : null;
            ground.captureLights(VolumetricBeamCollector.candidates(),
                    IrisPointLightCollector.scatterLights(),
                    IrisBloomCollector.candidates(), eye);
            // v2.1.0 Pass A: 地面刹车印/车辙印必须在 beams 之前画在路面上，
            // 这样大灯体积光束和地面光斑会自然照在刹车印上方，绝不穿到光束前面！
            ground.renderSkids(pipeline, targets);
        } catch (Throwable throwable) {
            logFailure("IrisGroundEffectsRenderer(skids)", throwable);
        }
    }

    private void renderBeams(IrisRenderingPipeline pipeline, IrisRenderTargets targets) {
        boolean beamsComplete = false;
        try {
            if (!ClairHdrApi.listeners.isEmpty() || !ClairHdrApiV2.listeners.isEmpty()) {
                var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
                HdrPhotoFrame.begin(target.width, target.height);
                HdrLightCapture.begin(target.width, target.height);
            }
            beams.renderCandidates(pipeline, targets, VolumetricBeamCollector.candidates());
            beamsComplete = true;
        } catch (Throwable throwable) {
            logFailure("VolumetricBeamRenderer", throwable);
        } finally {
            VolumetricBeamCollector.clear();
            HdrLightCapture.finish(beamsComplete);
        }
    }

    private void renderAtmosphere(IrisRenderingPipeline pipeline, IrisRenderTargets targets) {
        try {
            // v1.6.0 / v1.8.1: cinematic GPU wingtip vortex + true 3D volumetric contrail clouds
            // with full depthtex0/depthtex1 + 3D voxel grid player-occlusion disambiguation.
            trails.render(pipeline, targets, voxels);
        } catch (Throwable throwable) {
            logFailure("IrisWingtipTrailRenderer", throwable);
            IrisWingtipTrailCollector.clear();
        }
        PassTimings.mark(4);
        try {
            // v2.1.0 Pass B: 3D 体积烧胎浓烟与路面彩色扬尘（在 beams/TRAIL 之后、lamps/points 之前）
            ground.renderPuffs(pipeline, targets);
        } catch (Throwable throwable) {
            logFailure("IrisGroundEffectsRenderer(puffs)", throwable);
            IrisGroundEffectsCollector.clear();
        }
        PassTimings.mark(5);
    }

    private void renderLights(IrisRenderingPipeline pipeline, IrisRenderTargets targets) {
        try {
            // Round 2B: luminous lamp lenses first (they are the actual emissive surfaces),
            // then the screen-space point-light halos, then HDR bloom (which also eats the lenses).
            lamps.render(pipeline, targets);
        } catch (Throwable throwable) {
            logFailure("IrisLampFaceRenderer", throwable);
            IrisLampFaceCollector.clear();
        }
        PassTimings.mark(6);
        try {
            WorldLightBlockScanner.collect(Minecraft.getInstance());
        } catch (Throwable throwable) {
            logFailure("WorldLightBlockScanner", throwable);
        }
        try {
            FireworkLights.submit();
        } catch (Throwable throwable) {
            FireworkLights.clear();
            logFailure("FireworkLights", throwable);
        }
        PassTimings.mark(7);
        // Keep the compact Mach cells out of the isolated point-source starburst detector.
        try {
            jets.renderCandidates(pipeline, targets, voxels);
        } catch (Throwable throwable) {
            logFailure("IrisJetFlameRenderer", throwable);
        } finally {
            IrisJetFlameCollector.clear();
        }
        try {
            points.renderCandidates(pipeline, targets, voxels, IrisPointLightCollector.candidates());
        } catch (Throwable throwable) {
            logFailure("IrisPointLightRenderer", throwable);
        } finally {
            IrisPointLightCollector.clear();
        }
        PassTimings.mark(8);
        try {
            bloom.renderCandidates(pipeline, targets, voxels);
        } catch (Throwable throwable) {
            logFailure("IrisBloomRenderer", throwable);
        } finally {
            // The lamp mesh feeds both the visible lens pass and the final emission mask.
            IrisBloomCollector.clear();
            IrisLampFaceCollector.clear();
        }
    }

    void resetBloom() {
        bloom.destroy();
    }

    void destroy() {
        PassTimings.destroy();
        EditorRadiance.destroy();
        GpuVoxelGrid.invalidateAll();
        beams.destroy();
        voxels.destroy();
        trails.destroy();
        jets.destroy();
        ground.destroy();
        lamps.destroy();
        points.destroy();
        bloom.destroy();
    }
}
