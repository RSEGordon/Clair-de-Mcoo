package dev.mcoo.irisaddon;

/** Camera-independent sampling tiers for the secondary Vogel disk. */
final class OpticalRaySampling {
    static final float PRISM_THRESHOLD = 0.12f;

    private OpticalRaySampling() {}

    // Count only lamps producing secondary geometry. Hysteresis avoids switching
    // the sampling grid whenever a single ray or lamp crosses the threshold.
    static boolean dense(boolean previous, int lights, int segments) {
        return previous ? lights >= 4 && segments >= 3072 : lights >= 6 && segments >= 4096;
    }

    // Beam positions are quantized to milliblocks. The low bits of the FNV key
    // repeat across a whole row of block-aligned lamps, synchronizing cache expiry.
    static int refreshPhase(long key) {
        return (int) ((key * 0x9E3779B97F4A7C15L) >>> 60);
    }

    static int extraBudget(int base, int lights) {
        return Math.clamp(2048 - base * lights, 0, 768);
    }

    static int count(int base, float range, float startOffset, float tanHalf, int available) {
        if (base <= 64 || available < base) return base;
        // Measure the footprint before the terminal fade. Discrete tiers keep the disk
        // stable across frames and match the cache key even as other lights come and go.
        double radius = (range * (2.0 / 3.0) - startOffset) * tanHalf;
        // Fixed world-space thresholds keep Ultra at least as dense as High on the
        // same beam. A six-block radius means a half-block footprint at 144 rays.
        if (radius <= 6.0) return base;
        // A narrow prism can already spawn eleven spectral paths per incident ray.
        if (tanHalf < PRISM_THRESHOLD) return Math.min(256, 2 * base);
        if (radius > 12.0 && available >= 3 * base) return 4 * base;
        return 2 * base;
    }
}
