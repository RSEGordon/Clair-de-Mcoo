package dev.mcoo.irisaddon;

/** Independent brightness multipliers, applied after the lamp's own power and animation. */
public record BeamBrightness(float beam, float surface) {
    public BeamBrightness {
        beam = limit(beam);
        surface = limit(surface);
    }

    private static float limit(float value) {
        return Float.isFinite(value) ? Math.clamp(value, 0f, 3f) : 1f;
    }

    public static BeamBrightness current() {
        return new BeamBrightness(IrisAddonConfig.beamIntensity(), IrisAddonConfig.beamSurfaceLightIntensity());
    }

    /** Global settings only. Editor overrides never write back to the game. */
    public void apply() {
        IrisAddonConfig.setBeamIntensity(beam);
        IrisAddonConfig.setBeamSurfaceLightIntensity(surface);
    }

    // Match the original calibration for a 100% lamp at 45 degrees and range 100.
    float radiance() { return .55f * beam; }
}
