package dev.mcoo.irisaddon;

import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.minecraft.world.entity.Entity;

/**
 * Render-thread callbacks in the same clip space as Clair. The voxel grid is shared
 * across passes. Collectors remain owned by their author and must be cleared on reset.
 */
public interface ClairRenderExtension {
    enum Stage { BEFORE_BEAMS, AFTER_BEAMS, ATMOSPHERE, EMISSIVE_FACES, BEFORE_POINTS }

    default void markReady() {}
    default void beginFrame() {}
    default void clearTransient() {}
    default boolean needsVoxelGrid() { return false; }

    /** Trust Iris cutout depth for a first-person mount instead of replaying opaque triangles. */
    default boolean useMaterialDepth(Entity mount) { return false; }
    void render(Stage stage, IrisRenderingPipeline pipeline, IrisRenderTargets targets, GpuVoxelGrid voxels);

    /** Runs on shader reload, world unload and shutdown. Must be safe to call repeatedly. */
    void destroy();
}
