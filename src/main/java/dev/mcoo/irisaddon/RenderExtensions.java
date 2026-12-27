package dev.mcoo.irisaddon;

import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.minecraft.world.entity.Entity;

/** Loaded only on the Iris path. No per-pass lists or capturing callbacks. */
final class RenderExtensions {
    private RenderExtensions() {}

    static final ClairRenderExtension[] ALL = ClairExtensions.ALL.stream()
            .map(ClairExtension::createRenderer)
            .filter(java.util.Objects::nonNull)
            .toArray(ClairRenderExtension[]::new);

    static boolean needsVoxelGrid() {
        for (var renderer : ALL) if (renderer.needsVoxelGrid()) return true;
        return false;
    }

    static boolean useMaterialDepth(Entity mount) {
        for (var renderer : ALL) if (renderer.useMaterialDepth(mount)) return true;
        return false;
    }

    static void render(ClairRenderExtension.Stage stage, IrisRenderingPipeline pipeline,
                       IrisRenderTargets targets, GpuVoxelGrid voxels) {
        for (var renderer : ALL) {
            try {
                renderer.render(stage, pipeline, targets, voxels);
            } catch (Throwable failure) {
                IrisStageHooks.logFailure(renderer.getClass().getSimpleName() + "/" + stage, failure);
            }
        }
    }
}
