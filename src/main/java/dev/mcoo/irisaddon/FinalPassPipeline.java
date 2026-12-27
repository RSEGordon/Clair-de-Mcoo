package dev.mcoo.irisaddon;

import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.minecraft.client.Minecraft;

import static dev.mcoo.irisaddon.IrisStageHooks.logFailure;
import static dev.mcoo.irisaddon.ClairRenderExtension.Stage.*;

/** Render-thread owner of the post-Iris passes. Timing slots are part of the benchmark logs. */
final class FinalPassPipeline {
    private final GpuVoxelGrid voxels = new GpuVoxelGrid();
    private final VolumetricBeamRenderer beams = new VolumetricBeamRenderer(voxels);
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
            RenderExtensions.render(BEFORE_BEAMS, pipeline, targets, voxels);
            PassTimings.mark(2);
            renderBeams(pipeline, targets);
            PassTimings.mark(3);
            RenderExtensions.render(AFTER_BEAMS, pipeline, targets, voxels);
            PassTimings.mark(4);
            RenderExtensions.render(ATMOSPHERE, pipeline, targets, voxels);
            PassTimings.mark(5);
            RenderExtensions.render(EMISSIVE_FACES, pipeline, targets, voxels);
            PassTimings.mark(6);
            renderLights(pipeline, targets);
        } finally {
            IrisPipelineAccess.popClipControl(savedClipDepthMode);
            try {
                if (!HdrPhotoFrame.deferred()) HdrPhotoFrame.finish();
            } finally { PassTimings.mark(9); }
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

    private void renderLights(IrisRenderingPipeline pipeline, IrisRenderTargets targets) {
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
        RenderExtensions.render(BEFORE_POINTS, pipeline, targets, voxels);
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
        HdrPhotoFrame.discard();
        EditorRadiance.destroy();
        GpuVoxelGrid.invalidateAll();
        beams.destroy();
        voxels.destroy();
        for (var renderer : RenderExtensions.ALL) {
            try {
                renderer.destroy();
            } catch (Throwable failure) {
                logFailure(renderer.getClass().getSimpleName() + "/destroy", failure);
            }
        }
        points.destroy();
        bloom.destroy();
    }
}
