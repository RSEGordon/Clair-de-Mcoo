package dev.mcoo.irisaddon;

import java.util.Arrays;

/** Bounded history of wheel contact curves, independent of the lifetime of the vehicle. */
final class SkidTrails {
    static final int STRIDE = 9; // xyz, side, slip, rgba
    private static final double MIN_STEP = 0.22;
    private static final double MAX_STEP = 8.0; // allow sparse high-speed telemetry
    private static final float FADE = 8.0f;

    static final class Wheel {
        private Point tip, patch;
        private boolean anchored;
        private double x, y, z, restX, restZ;
        private float stationary;

        void lift() {
            tip = patch = null;
            stationary = 0;
            anchored = false;
        }

        void roll(double x, double y, double z) {
            lift();
            anchored = true;
            this.x = restX = x;
            this.y = y;
            this.z = restZ = z;
        }
    }

    private static final class Point extends RibbonCurve.Knot {
        Point prev, next;
        Wheel wheel;
        float width, slip, r, g, b, alpha, expires, opacity;
    }

    private final Point[] pool;
    private final RibbonCurve.Knot sample = new RibbonCurve.Knot();
    private int cursor, links;
    private float[] vertices = new float[256 * STRIDE];
    private int used;

    SkidTrails(int capacity) {
        pool = new Point[capacity];
        Arrays.setAll(pool, i -> new Point());
    }

    int size() { return links; }
    float[] vertices() { return vertices; }

    void clear() {
        for (Point p : pool) remove(p);
        cursor = 0;
    }

    void expire(float now) {
        for (Point p : pool) if (p.wheel != null && p.expires <= now) remove(p);
    }

    private void remove(Point p) {
        if (p.wheel == null) return;
        if (p.wheel.tip == p) p.wheel.tip = null;
        if (p.wheel.patch == p) p.wheel.patch = null;
        if (p.prev != null) { p.prev.next = null; links--; }
        if (p.next != null) { p.next.prev = null; links--; }
        p.prev = p.next = null;
        p.wheel = null;
    }

    private Point point(Wheel wheel, double x, double y, double z, float width, float slip,
                        float r, float g, float b, float alpha, float expires) {
        Point p = pool[cursor];
        cursor = (cursor + 1) % pool.length;
        remove(p);
        p.wheel = wheel;
        p.x = x; p.y = y; p.z = z;
        p.width = width; p.slip = slip;
        p.r = r; p.g = g; p.b = b; p.alpha = alpha;
        p.expires = expires;
        return p;
    }

    private void join(Point a, Point b) {
        a.next = b;
        b.prev = a;
        links++;
    }

    void sample(Wheel w, double x, double y, double z, float width, float slip,
                float r, float g, float b, float alpha, float now, float lifetime,
                boolean spinning, float backX, float backZ, float dt) {
        double dx = x - w.x, dz = z - w.z;
        double d2 = dx * dx + dz * dz;
        if (!w.anchored || Math.abs(y - w.y) > 0.35 || d2 > MAX_STEP * MAX_STEP) {
            w.roll(x, y, z);
            return;
        }
        float expires = now + Math.max(FADE, lifetime);
        double rx = x - w.restX, rz = z - w.restZ;
        if (!spinning || slip <= 0 || rx * rx + rz * rz > 0.035 * 0.035 || Math.abs(y - w.y) > 0.05) {
            w.restX = x; w.restZ = z;
            w.stationary = 0;
            w.patch = null;
        } else if ((w.stationary += dt) >= 0.28f) {
            // Spinning in place refreshes one contact patch instead of stacking stamps.
            if (w.patch == null || w.patch.prev == null) {
                Point a = point(w, x - backX * .18, y, z - backZ * .18, width, slip, r, g, b, alpha, expires);
                w.patch = point(w, x + backX * .18, y, z + backZ * .18, width, slip, r, g, b, alpha, expires);
                join(a, w.patch);
            }
            w.patch.prev.expires = w.patch.expires = expires;
            w.stationary = 0;
        }
        if (d2 < MIN_STEP * MIN_STEP) return;
        width *= 1 + .30f * slip;
        Point end = point(w, x, y, z, width, slip, r, g, b, alpha, expires);
        Point start = w.tip;
        if (start != null && start.prev != null) {
            double ax = start.x - start.prev.x, az = start.z - start.prev.z;
            // A reversal has no unique tangent. Start a new strip at the turning point.
            if (ax * dx + az * dz <= 0) start = null;
        }
        if (start == null) start = point(w, w.x, w.y, w.z, width, slip, r, g, b, alpha, expires);
        join(start, end);
        w.tip = end;
        w.x = x; w.y = y; w.z = z;
    }

    /** Emit a single triangle strip. Each cross-section belongs to both sides of a join. */
    int build(double eyeX, double eyeY, double eyeZ, float now) {
        used = 0;
        for (Point head : pool) {
            if (head.prev != null || head.next == null) continue;
            boolean restart = true;
            tangent(head, now);
            for (Point a = head; a.next != null; a = a.next) {
                Point b = a.next;
                tangent(b, now);
                double x = a.x - eyeX, z = a.z - eyeZ;
                if (x * x + z * z > 128 * 128) {
                    restart = true;
                    continue;
                }
                double y = a.y - eyeY + .018;
                if (restart) {
                    section(x, y, z, a.tx, a.tz, a, a, 0, true);
                    restart = false;
                }
                // Hermite interpolation with a shared unit tangent at each wheel sample.
                double dx = b.x - a.x, dz = b.z - a.z;
                double length = Math.sqrt(dx * dx + dz * dz);
                int steps = (int) Math.ceil(length / .40);
                for (int i = 1; i < steps; i++) {
                    double t = (double) i / steps;
                    sample.interpolate(a, b, length, t);
                    section(sample.x - eyeX, y + (b.y - a.y) * t, sample.z - eyeZ,
                            sample.tx, sample.tz, a, b, (float) t, false);
                }
                section(b.x - eyeX, b.y - eyeY + .018, b.z - eyeZ, b.tx, b.tz, b, b, 0, false);
            }
        }
        return used / STRIDE;
    }

    private static void tangent(Point p, float now) {
        p.tangent(p.prev == null ? p : p.prev, p.next == null ? p : p.next, true);
        p.opacity = p.alpha * Math.clamp((p.expires - now) / FADE, 0f, 1f);
    }

    private void section(double x, double y, double z, double tx, double tz,
                         Point a, Point b, float t, boolean restart) {
        if (used + 4 * STRIDE > vertices.length) vertices = Arrays.copyOf(vertices, vertices.length * 2);
        boolean bridge = restart && used > 0;
        if (bridge) used += 2 * STRIDE;
        double scale = (a.width + (b.width - a.width) * t) / Math.sqrt(tx * tx + tz * tz);
        for (int side = -1; side <= 1; side += 2) {
            vertices[used++] = (float) (x + side * tz * scale);
            vertices[used++] = (float) y;
            vertices[used++] = (float) (z - side * tx * scale);
            vertices[used++] = side;
            vertices[used++] = a.slip + (b.slip - a.slip) * t;
            vertices[used++] = a.r + (b.r - a.r) * t;
            vertices[used++] = a.g + (b.g - a.g) * t;
            vertices[used++] = a.b + (b.b - a.b) * t;
            vertices[used++] = a.opacity + (b.opacity - a.opacity) * t;
        }
        if (bridge) RibbonCurve.bridge(vertices, used - 4 * STRIDE, STRIDE);
    }
}
