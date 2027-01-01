package dev.mcoo.irisaddon.ui;

/** Local motion of one glass panel. All distances are relative to its layout anchor. */
final class VisionDynamics {
    enum Role {
        // depth, response frequency, entry delay, entry direction
        TOP(1, 44, 0, 0, -1),
        RAIL(.7f, 35, .035f, -1, 0),
        MAIN(.7f, 27, .065f, 1, 0),
        BOTTOM(1, 31, .105f, 0, 1),
        LAMP(.2f, 19, 0, 0, 0);

        boolean foldable() { return this == MAIN || this == LAMP; }

        final float depth, frequency, delay, entryX, entryY;
        Role(float depth, float frequency, float delay, float entryX, float entryY) {
            this.depth = depth;
            this.frequency = frequency;
            this.delay = delay;
            this.entryX = entryX;
            this.entryY = entryY;
        }
    }

    private final Role role;
    private float age, x, y, vx, vy;

    VisionDynamics(Role role) { this.role = role; }

    static float ease(float t) {
        t = Math.clamp(t, 0f, 1f);
        return t * t * (3 - 2 * t);
    }

    void still() {
        age = 1;
        x = y = vx = vy = 0;
    }

    boolean advanceEntry(float seconds) {
        if (age >= 1) return false;
        age = Math.min(1, age + Math.clamp(seconds, 0f, .05f));
        return true;
    }

    void update(float tx, float ty, float seconds) {
        float dt = Math.clamp(seconds, 0f, .1f);
        advanceEntry(dt);
        if (x == tx && y == ty && vx == 0 && vy == 0) return;
        // Closed-form damped spring. A long frame cannot make it unstable.
        float w = role.frequency, decay = .81f * w;
        float f = (float)Math.sqrt(w*w - decay*decay);
        double envelope = Math.exp(-decay * dt);
        float c = (float)(envelope * Math.cos(f * dt));
        float s = (float)(envelope * Math.sin(f * dt) / f);
        float dx = x - tx, dy = y - ty;
        x = tx + (c + decay*s)*dx + s*vx;
        y = ty + (c + decay*s)*dy + s*vy;
        vx = (c - decay*s)*vx - w*w*s*dx;
        vy = (c - decay*s)*vy - w*w*s*dy;
        if (Math.abs(x-tx) < .0001f && Math.abs(vx) < .002f) { x = tx; vx = 0; }
        if (Math.abs(y-ty) < .0001f && Math.abs(vy) < .002f) { y = ty; vy = 0; }
    }

    // Time-based hover with no overshoot. Reverse from the current size, even on
    // a fast sweep across several links. The label's left bearing stays fixed.
    static float focus(float value, boolean hot, float dt) {
        float goal = hot ? 1 : 0;
        float delta = (goal-value) * -(float)Math.expm1(-(hot ? 20 : 15)*Math.max(0,dt));
        float next = value + delta;
        return Math.abs(goal-next) < .001f ? goal : next;
    }

    static float labelScale(float hover, float selected, float width, float room) {
        if (width <= 0 || room <= width) return 1;
        float emphasis = 1 - (1-.042f*ease(hover))*(1-.022f*ease(selected));
        return Math.min(room/width, 1+emphasis);
    }

    float reveal() { return ease((age - role.delay) / .19f); }

    float entryScale() {
        float amplitude = switch (role) {
            case TOP, BOTTOM -> .14f;
            case RAIL -> .17f;
            case MAIN -> .19f;
            case LAMP -> .24f;
        };
        return 1 - amplitude*(1 - VisionSpring.response((age-role.delay)/.42f, .05f));
    }

    private float entry() {
        return 1 - VisionSpring.response((age-role.delay)/.39f, .04f);
    }

    float horizontal() { return Math.clamp(role.entryX * entry() - role.depth*x, -1f, 1f); }
    float vertical() { return Math.clamp(role.entryY * entry() - .7f*role.depth*y, -1f, 1f); }
    float reflection() { return Math.clamp(role.entryX == 0 ? x : y, -1f, 1f); }
}
