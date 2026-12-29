package dev.mcoo.irisaddon;

/** Bound a section with its half-diagonal sphere, then test the widest disk
 * that can intersect that sphere. Includes finite apertures and radial padding. */
record BeamSectionMask(double ox, double oy, double oz, double dx, double dy, double dz,
                       double range, double mouth, double slope, double padding) {
    private static final double R = 16.0; // half diagonal plus one boundary crossing and rounding
    static final double AIM_CHORD = 0.075;
    static final double ORIGIN_MARGIN = 0.125;

    BeamSectionMask(double ox, double oy, double oz, double dx, double dy, double dz,
                    double range, double mouth, double slope) {
        this(ox, oy, oz, dx, dy, dz, range, mouth, slope, 0.0);
    }

    BeamSectionMask withAimMargin() {
        // A rotation by θ moves a point by at most 2*sin(θ/2) times its
        // distance from the origin. AIM_CHORD is that chord on the unit sphere.
        double margin = ORIGIN_MARGIN + AIM_CHORD * Math.hypot(range, mouth + slope * range);
        return new BeamSectionMask(ox, oy, oz, dx, dy, dz, range, mouth, slope, margin);
    }

    boolean covers(BeamSectionMask beam) {
        double x = ox - beam.ox, y = oy - beam.oy, z = oz - beam.oz;
        double ax = dx - beam.dx, ay = dy - beam.dy, az = dz - beam.dz;
        if (padding == 0) return equals(beam);
        return beam.range <= range && beam.mouth <= mouth && beam.slope <= slope
                && x*x + y*y + z*z <= ORIGIN_MARGIN * ORIGIN_MARGIN
                && ax*ax + ay*ay + az*az <= AIM_CHORD * AIM_CHORD;
    }

    boolean touches(int x, int y, int z) {
        double vx = x * 16.0 + 8 - ox, vy = y * 16.0 + 8 - oy, vz = z * 16.0 + 8 - oz;
        double t = vx * dx + vy * dy + vz * dz;
        double bound = R + padding;
        if (t < -bound || t > range + bound) return false;
        double limit = bound + mouth + slope * Math.min(range, t + bound);
        double px = vx - t * dx, py = vy - t * dy, pz = vz - t * dz;
        return px * px + py * py + pz * pz <= limit * limit;
    }
}
