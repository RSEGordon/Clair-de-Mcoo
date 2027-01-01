package dev.mcoo.irisaddon.ui;

/** Finite spring response. t is elapsed time divided by travel time, never a frame count. */
final class VisionSpring {
    private VisionSpring() {}

    // A later peak keeps the initial travel gentle at the higher damping ratio.
    private static final float PEAK = .60f;

    static float response(float t, float rebound) {
        if (t <= 0) return 0;
        if (t >= 1) return 1;
        // Underdamped unit step up to the first peak. Its amplitude is exp(-decay).
        // Blend the last lobe to rest with zero velocity, without a second oscillation.
        if (t >= PEAK) return 1 + rebound*(1 - VisionDynamics.ease((t-PEAK)/(1-PEAK)));
        double u = t/(double)PEAK, decay = -Math.log(rebound), angle = u*Math.PI;
        return (float)(1 - Math.exp(-decay*u)*(Math.cos(angle) + decay/Math.PI*Math.sin(angle)));
    }
}
