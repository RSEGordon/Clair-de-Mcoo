package dev.mcoo.irisaddon.ui;

import org.joml.Vector2f;

/** View the inside of a shallow spherical display. Origin is top left, in pixels. */
record VisionLens(int width, int height, float gazeX, float gazeY) {
    int cols() { return Math.clamp(width / 38, 32, 96); }
    int rows() { return Math.clamp(height / 38, 20, 64); }

    // Gentle near the centre, progressively faster as the pointer leaves it.
    static float response(float axis, float cross) {
        return axis * (.43f + .57f * (axis*axis + .18f * cross*cross * (1-axis*axis)));
    }

    static float follow(float current, float target, float seconds) {
        float delta = target - current;
        float rate = 21 + Math.min(1, Math.abs(delta)) * 18;
        return current - delta * (float)Math.expm1(-rate * Math.clamp(seconds, 0f, .1f));
    }

    private float depth(float x, float y) {
        // Normalize both axes by the same radius, including on ultrawide windows.
        float r2 = (x*x + y*y) / (.25f * (width*(float)width + height*(float)height));
        // At the rim sqrt(1 - .36) = .8. The centre is farther from the camera.
        // Reserve enough depth for the maximum tilt so the nearest corner never clips.
        float cap = (float)Math.sqrt(Math.max(0, 1 - .36f*r2)) - .8f;
        float tiltX = .014f * (1 + 2*gazeX*x/width);
        float tiltY = .010f * (1 + 2*gazeY*y/height);
        return 1.001f + .25f*cap + tiltX + tiltY;
    }

    Vector2f project(float x, float y, Vector2f out) {
        float cx = width*.5f, cy = height*.5f;
        x -= cx;
        y -= cy;
        float z = depth(x, y);
        return out.set(cx + x/z, cy + y/z);
    }

    Vector2f unproject(float x, float y) {
        float cx = width*.5f, cy = height*.5f;
        x -= cx;
        y -= cy;
        // The screen ray is fixed. Only its intersection depth is unknown.
        float z = 1;
        for (int i=0; i<6; i++) z = depth(x*z, y*z);
        return new Vector2f(cx + x*z, cy + y*z);
    }
}
