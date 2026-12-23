package dev.mcoo.irisaddon;

/** Chord-length cubic Hermite curve used by both tire prints and lamp trails. */
final class RibbonCurve {
    private RibbonCurve() {}

    /** Fill the two reserved vertices with duplicates; only zero-area triangles join strips. */
    static void bridge(float[] vertices, int seam, int stride) {
        System.arraycopy(vertices, seam - stride, vertices, seam, stride);
        System.arraycopy(vertices, seam + 2 * stride, vertices, seam + stride, stride);
    }

    static class Knot {
        double x, y, z, tx, ty, tz;

        // Average directions, not distances: a long telemetry step must not
        // dominate the tangent shared with a short one. Endpoints are one-sided.
        void tangent(Knot prev, Knot next, boolean horizontal) {
            double ax = x - prev.x, ay = horizontal ? 0 : y - prev.y, az = z - prev.z;
            double bx = next.x - x, by = horizontal ? 0 : next.y - y, bz = next.z - z;
            double a = inverseLength(ax, ay, az), b = inverseLength(bx, by, bz);
            tx = ax * a + bx * b;
            ty = ay * a + by * b;
            tz = az * a + bz * b;
            double inv = inverseLength(tx, ty, tz);
            tx *= inv; ty *= inv; tz *= inv;
        }

        private static double inverseLength(double x, double y, double z) {
            double d2 = x * x + y * y + z * z;
            return d2 > 1e-12 ? 1 / Math.sqrt(d2) : 0;
        }

        /** Evaluate the centre and its analytic derivative into reusable scratch storage. */
        void interpolate(Knot a, Knot b, double length, double t) {
            double u = 1 - t;
            double h = t * t * (3 - 2 * t), m = t * u * length;
            x = a.x + h * (b.x - a.x) + m * (u * a.tx - t * b.tx);
            y = a.y + h * (b.y - a.y) + m * (u * a.ty - t * b.ty);
            z = a.z + h * (b.z - a.z) + m * (u * a.tz - t * b.tz);
            double k = 6 * t * u, k0 = u * (1 - 3 * t) * length, k1 = t * (3 * t - 2) * length;
            tx = k * (b.x - a.x) + k0 * a.tx + k1 * b.tx;
            ty = k * (b.y - a.y) + k0 * a.ty + k1 * b.ty;
            tz = k * (b.z - a.z) + k0 * a.tz + k1 * b.tz;
        }
    }
}
