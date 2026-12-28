package dev.mcoo.irisaddon;

/** Camera-independent sampling tiers for the secondary Vogel disk. */
final class OpticalRaySampling {
    static final float PRISM_THRESHOLD = 0.12f;

    private OpticalRaySampling() {}

    // The Vogel azimuth advances by 1/phi^2 of a turn. A wavelength step
    // of 1/phi locks colour to azimuth because their sum is exactly one.
    // Use an independent irrational rotation, fixed across frames.
    static double spectrum(int index) {
        double x = (index + .5) * (Math.sqrt(2.0) - 1.0);
        return x - Math.floor(x);
    }

    // Filter a diverging set of secondary rays in world space. Keep the
    // interface sharp and grow only along the outgoing leg. Independent
    // angular uncertainties add in variance after successive transitions.
    static float exitRadius(float radius, float length, float slope, int bounce) {
        if (bounce < 2 || length <= 0 || slope <= 0) return radius;
        float spacing = 2 * length * slope;
        float variance = spacing * spacing * Math.min(10, bounce);
        return Math.min(2.5f * radius, (float)Math.sqrt(radius * radius + variance));
    }

    // Count only lamps producing secondary geometry. Hysteresis avoids switching
    // the sampling grid whenever a single ray or lamp crosses the threshold.
    static boolean dense(boolean previous, int lights, int segments) {
        return previous ? lights >= 4 && segments >= 3072 : lights >= 6 && segments >= 4096;
    }

    // Fold high coordinate bits down as well. Block-aligned lamps can have
    // almost identical low bits, synchronizing cache expiry across a whole row.
    static int refreshPhase(long key) {
        key ^= key >>> 32;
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
