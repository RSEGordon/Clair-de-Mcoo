package dev.mcoo.irisaddon;

/** Frame queues have different lifetimes: trails and ground effects persist across frames.
 * Firework particles arrive before beginLevelRendering and drain at the point-light stage. */
final class FrameContext {
    private FrameContext() {}

    static void markReady() {
        VolumetricBeamCollector.setStageReady(true);
        IrisBloomCollector.setStageReady(true);
        IrisLampFaceCollector.setStageReady(true);
        IrisPointLightCollector.setStageReady(true);
        for (var renderer : RenderExtensions.ALL) renderer.markReady();
    }

    static void begin() {
        HeldItemPoses.clear();
        SpyglassPoses.clear();
        // Clear last frame's candidates (no ghost beams / ghost bloom) and hot-reload config.
        EditorOptics.clear();
        VolumetricBeamCollector.beginFrame();
        IrisBloomCollector.beginFrame();
        BlockDisplayPerfCache.beginFrame();
        IrisLampFaceCollector.beginFrame();
        IrisPointLightCollector.beginFrame();
        for (var renderer : RenderExtensions.ALL) renderer.beginFrame();
        IrisAddonConfig.reloadIfChanged();
    }

    static void clearTransient() {
        HeldItemPoses.clear();
        SpyglassPoses.clear();
        VolumetricBeamCollector.clear();
        IrisBloomCollector.clear();
        IrisLampFaceCollector.clear();
        IrisPointLightCollector.clear();
        for (var renderer : RenderExtensions.ALL) renderer.clearTransient();
    }

    static boolean needsVoxelGrid() {
        return !VolumetricBeamCollector.candidates().isEmpty()
                || RenderExtensions.needsVoxelGrid()
                || IrisBloomCollector.hasGeometry()
                || IrisLampFaceCollector.hasGeometry();
    }

    static void reset() {
        EditorOptics.clear();
        clearTransient();
        VolumetricBeamCollector.forgetSearchlights();
        WorldLightBlockScanner.clear();
        FireworkLights.clear();
        ConeOcclusion2D.clear();
    }
}
