package dev.mcoo.irisaddon;

/** World and Voxy lamps share one continuous curve across the chunk boundary. */
final class WorldLightFalloff {
    static final int RANGE = 1024;

    private WorldLightFalloff() {}

    static float gain(double distance) {
        // Preserve nearby lamps, then approach inverse distance. Fade the last
        // 128 blocks smoothly instead of dropping an entire row in one frame.
        double d = Math.max(0, distance - 32) / 128;
        double tail = Math.clamp((RANGE - distance) / 128, 0, 1);
        return (float) (tail * tail * (3 - 2 * tail) / Math.sqrt(1 + d * d));
    }
}
