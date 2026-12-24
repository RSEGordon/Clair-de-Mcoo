package dev.mcoo.irisaddon;

/** Mcoo Lights model dimensions, independent of the optional client classes. */
final class SearchlightGeometry {
    static final float LASER_RADIUS = 1f / 32f;
    private static final float MOVING_HEAD_GAIN = 2.25f;

    private SearchlightGeometry() {}

    // Scale before the shader's highlight rolloff so the dimmer still reaches black.
    static float brightness(float scale, float percent) {
        float power = percent / 100f;
        return scale == 1.3f ? power * MOVING_HEAD_GAIN : power;
    }

    // Only a culling hint. SearchlightCone.extract checks the actual material and power.
    static boolean couldBeLens(float x, float y, float z) {
        if (Math.abs(x - .125f) <= .01f && Math.abs(y - .125f) <= .01f
                && Math.abs(z - .0625f) <= .01f) return true;
        return matches(x, y, z, 1f) || matches(x, y, z, .5f) || matches(x, y, z, 1.3f);
    }

    private static boolean matches(float x, float y, float z, float scale) {
        return Math.abs(x - .3125f * scale) <= .01f
                && Math.abs(y - .3125f * scale) <= .01f
                && Math.abs(z - .0625f * scale) <= .01f;
    }

    static float apertureRadius(float scale) {
        return scale > 1f ? .19f : scale < 1f ? .06f : .125f;
    }

    // r(z) = (z - offset) * tan(halfAngle). Keep the aperture fixed as focus changes.
    static float startOffset(float scale, float angleDeg) {
        double slope = Math.tan(Math.toRadians(angleDeg * .5));
        return (float) (-apertureRadius(scale) / Math.max(1e-5, slope));
    }
}
