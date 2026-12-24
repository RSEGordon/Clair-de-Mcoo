package dev.mcoo.irisaddon;

/** Mcoo Lights model dimensions, independent of the optional client classes. */
final class SearchlightGeometry {
    private SearchlightGeometry() {}

    // Only a culling hint. SearchlightCone.extract checks the actual material and power.
    static boolean couldBeLens(float x, float y, float z) {
        return matches(x, y, z, 1f) || matches(x, y, z, .5f) || matches(x, y, z, 1.3f);
    }

    private static boolean matches(float x, float y, float z, float scale) {
        return Math.abs(x - .3125f * scale) <= .01f
                && Math.abs(y - .3125f * scale) <= .01f
                && Math.abs(z - .0625f * scale) <= .01f;
    }

    // The moving head has a deeper lens. Only the virtual apex moves, not the lens or range.
    static float startOffset(float scale) {
        return -(scale > 1f ? .32f : .50f) * scale;
    }
}
