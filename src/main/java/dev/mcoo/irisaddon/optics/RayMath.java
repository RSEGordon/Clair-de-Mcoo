package dev.mcoo.irisaddon.optics;

/** Pure optical calculations; directions are unit vectors, incidence is measured against the normal. */
public final class RayMath {
    private RayMath() {}

    private static final float[][] SPECTRAL_COLORS = {
            {1.00f, 0.12f, 0.04f},
            {1.00f, 0.78f, 0.06f},
            {0.18f, 0.96f, 0.22f},
            {0.06f, 0.68f, 1.00f},
            {0.56f, 0.12f, 1.00f}
    };

    public static boolean prismExit(double dot, boolean tir, double cosine) {
        return Math.abs(dot) < .5 || (tir && cosine < .92);
    }

    public static float[] continuousSpectrum(double t) {
        double scaled = clamp(t, 0.0, 1.0) * (SPECTRAL_COLORS.length - 1);
        int i0 = Math.min(SPECTRAL_COLORS.length - 2, Math.max(0, (int) Math.floor(scaled)));
        float f = (float) (scaled - i0);
        float[] a = SPECTRAL_COLORS[i0];
        float[] b = SPECTRAL_COLORS[i0 + 1];
        return new float[]{
                a[0] + (b[0] - a[0]) * f,
                a[1] + (b[1] - a[1]) * f,
                a[2] + (b[2] - a[2]) * f
        };
    }

    public static double[] reflect(double dx, double dy, double dz,
                                    double nx, double ny, double nz) {
        double d = dx * nx + dy * ny + dz * nz;
        return new double[]{dx - 2.0 * d * nx, dy - 2.0 * d * ny, dz - 2.0 * d * nz};
    }

    public static double[] refract(double dx, double dy, double dz,
                                    double nx, double ny, double nz,
                                    double eta, double cosI, double cosT) {
        double k = eta * cosI - cosT;
        double tx = eta * dx + k * nx;
        double ty = eta * dy + k * ny;
        double tz = eta * dz + k * nz;
        double len = Math.sqrt(tx * tx + ty * ty + tz * tz);
        if (!(len > 1.0e-9)) {
            return null;
        }
        tx /= len;
        ty /= len;
        tz /= len;
        if (!Double.isFinite(tx) || !Double.isFinite(ty) || !Double.isFinite(tz)) {
            return null;
        }
        return new double[]{tx, ty, tz};
    }

    /** Negative means total internal reflection. Do not clamp before testing the sign. */
    public static double transmittedCosSquared(double n1, double n2, double cosI) {
        double eta = n1 / n2;
        return 1 - eta * eta * (1 - cosI * cosI);
    }

    public static double fresnel(double n1, double n2, double cosI, double cosT) {
        double rsDenom = n1 * cosI + n2 * cosT;
        double rpDenom = n2 * cosI + n1 * cosT;
        double rs = (n1 * cosI - n2 * cosT) / Math.max(rsDenom, 1.0e-9);
        double rp = (n2 * cosI - n1 * cosT) / Math.max(rpDenom, 1.0e-9);
        double f = 0.5 * (rs * rs + rp * rp);
        if (!Double.isFinite(f)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, f));
    }

    public static double smoothstep01(double edge0, double edge1, double x) {
        if (edge1 <= edge0) {
            return x < edge0 ? 0.0 : 1.0;
        }
        double t = Math.max(0.0, Math.min(1.0, (x - edge0) / (edge1 - edge0)));
        return t * t * (3.0 - 2.0 * t);
    }

    public static float clamp01(float value) {
        if (!(value > 0.0f)) {
            return 0.0f;
        }
        return Math.min(1.0f, value);
    }

    public static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    public static int floorInt(double value) {
        int truncated = (int) value;
        return value < truncated ? truncated - 1 : truncated;
    }
}
