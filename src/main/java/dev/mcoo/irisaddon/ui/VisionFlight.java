package dev.mcoo.irisaddon.ui;

/** A time-based path from a navigation item or another window into the live layout. */
final class VisionFlight {
    final float originX, originY;
    private final float height, duration;
    private float time;

    private VisionFlight(float x, float y, float height) {
        originX = x;
        originY = y;
        this.height = height;
        duration = height == 0 ? .414f : .386f;
    }

    static VisionFlight open(float x, float y) { return new VisionFlight(x, y, 0); }
    static VisionFlight transfer(float x, float y, float height) { return new VisionFlight(x, y, height); }

    boolean advance(float dt) {
        time = Math.clamp(time + Math.max(0, dt)/duration, 0f, 1f);
        return time >= 1;
    }

    float remaining() {
        return 1 - VisionSpring.response(time, height == 0 ? .015f : .013f);
    }

    // A new tool grows from the arrow. A transferred tool tucks in, then lands
    // slightly larger before it returns to its true size.
    float scale() {
        if (height == 0) return .34f + .66f*VisionSpring.response(time, .037f);
        float tuck = VisionDynamics.ease(time/.21f);
        float settle = VisionSpring.response((time-.21f)/.79f, .145f);
        return 1 + .057f*(settle-tuck);
    }

    float panelHeight(float target) {
        return height == 0 ? target : target + (height-target)*Math.max(0, remaining());
    }

    float content() { return height == 0 ? VisionDynamics.ease((time-.09f)/.26f) : 1; }
    float alpha() { return height == 0 ? VisionDynamics.ease(time/.23f) : 1; }

    float light() {
        float u = Math.min(1,time/.8f);
        return 4*u*(1-u);
    }
    float arc() {
        float u = Math.min(1,time/.59f);
        return -8*16*u*u*(1-u)*(1-u);
    }
    boolean moving() { return time < .76f; }
}
