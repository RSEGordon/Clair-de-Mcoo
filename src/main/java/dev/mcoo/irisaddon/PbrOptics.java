package dev.mcoo.irisaddon;

/** LabPBR 1.3 specular R/G, normal RG and optional height A. All inputs are linear data. */
final class PbrOptics {
    // LabPBR hardcoded metals 230..237, approximate linear RGB reflectance at normal incidence.
    private static final int[] METALS = {0x8F9294,0xFFD657,0xE9EAE9,0x8C8E8E,
            0xF3A389,0xA7A6A4,0xF9F6E9,0xA9A6A0};

    record Sample(float energy, float red, float green, float blue, double nx, double ny, double nz, float roughness) {}

    static double schlick(double f0, double cosine) {
        double x = 1 - Math.clamp(cosine,0,1);
        return f0 + (1-f0)*x*x*x*x*x;
    }

    // Projected GGX mass inside a ~1 degree half-vector cone. Wider scatter
    // belongs to surface lighting, not to discrete long-range volume rays.
    static double coherentFraction(double smooth) {
        double alpha = (1 - smooth) * (1 - smooth);
        double limit2 = .018 * .018;
        return limit2 / (limit2 + alpha * alpha);
    }

    static Sample evaluate(int spec, int normal, int albedo, float scale, double ao,
                           double dx, double dy, double dz, double nx, double ny, double nz,
                           double tx, double ty, double tz, double handedness) {
        double smooth = (spec >>> 16 & 255) / 255.0;
        int g = spec >>> 8 & 255;
        boolean metal = g >= 230;
        int tint = g >= 230 && g <= 237 ? METALS[g-230] : albedo;
        double r = (tint >>> 16 & 255) / 255.0;
        double green = (tint >>> 8 & 255) / 255.0;
        double b = (tint & 255) / 255.0;
        if (g >= 238) {
            r *= r;
            green *= green;
            b *= b;
        }
        double peak = Math.max(r,Math.max(green,b));
        double f0 = metal ? peak : (g == 0 ? 0.04 : g / 255.0);
        boolean roughness = IrisAddonConfig.roughness();
        float scatter = roughness ? (float)(1 - smooth) : 0f;
        double lobe = roughness ? coherentFraction(smooth) : (metal ? 1 : smooth*smooth);
        if (ao*lobe < .012) return new Sample(0,1,1,1,nx,ny,nz,scatter);
        // A normal-map texel describes sub-beam relief. Soft-limit the slope
        // so neighbouring samples stay within one reflected beam.
        double x = ((normal >>> 16 & 255) - 128) / 127.0;
        double y = ((normal >>> 8 & 255) - 128) / 127.0;
        double limit = .01745 * scale;
        double gain = limit / Math.sqrt(.25 + x*x + y*y);
        double sx = x * gain, sy = y * gain;
        sy *= handedness;
        double inv = 1 / Math.sqrt(1+sx*sx+sy*sy);
        double px = (nx + sx*tx + sy*(ny*tz-nz*ty))*inv;
        double py = (ny + sx*ty + sy*(nz*tx-nx*tz))*inv;
        double pz = (nz + sx*tz + sy*(nx*ty-ny*tx))*inv;
        double cos = -(px*dx+py*dy+pz*dz);
        double outward = dx*nx+dy*ny+dz*nz + 2*cos*(px*nx+py*ny+pz*nz);
        if (cos <= 0 || outward <= 1e-5) return new Sample(0,1,1,1,nx,ny,nz,scatter);
        double f = IrisAddonConfig.fresnel() ? schlick(f0,cos) : f0;
        float energy = (float)(ao*lobe*f);
        if (energy < .012f) energy = 0;
        if (!metal || !IrisAddonConfig.metalTint() || peak < .001)
            return new Sample(energy,1,1,1,px,py,pz,scatter);
        double factor = IrisAddonConfig.fresnel() ? schlick(0,cos) : 0;
        return new Sample(energy,(float)(factor+(1-factor)*r/peak),
                (float)(factor+(1-factor)*green/peak),(float)(factor+(1-factor)*b/peak),px,py,pz,scatter);
    }
}
