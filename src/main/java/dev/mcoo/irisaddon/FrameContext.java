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
        IrisWingtipTrailCollector.setStageReady(true);
        IrisJetFlameCollector.setStageReady(true);
        IrisGroundEffectsCollector.setStageReady(true);
    }

    static void begin() {
        // Clear last frame's candidates (no ghost beams / ghost bloom) and hot-reload config.
        EditorOptics.clear();
        VolumetricBeamCollector.beginFrame();
        UnderglowPass.clear();
        IrisBloomCollector.beginFrame();
        BlockDisplayPerfCache.beginFrame();
        IrisLampFaceCollector.beginFrame();
        IrisPointLightCollector.beginFrame();
        IrisJetFlameCollector.beginFrame();
        IrisAddonConfig.reloadIfChanged();
    }

    static void clearTransient() {
        VolumetricBeamCollector.clear();
        UnderglowPass.clear();
        IrisBloomCollector.clear();
        IrisLampFaceCollector.clear();
        IrisPointLightCollector.clear();
        IrisJetFlameCollector.clear();
    }

    static boolean needsVoxelGrid() {
        return !VolumetricBeamCollector.candidates().isEmpty()
                || !IrisWingtipTrailCollector.isEmpty()
                || !IrisJetFlameCollector.isEmpty()
                || IrisBloomCollector.hasGeometry()
                || IrisLampFaceCollector.hasGeometry();
    }

    static void reset() {
        EditorOptics.clear();
        clearTransient();
        IrisGroundEffectsCollector.clear();
        VolumetricBeamCollector.forgetSearchlights();
        WorldLightBlockScanner.clear();
        FireworkLights.clear();
        ConeOcclusion2D.clear();
    }
}
