package dev.mcoo.irisaddon;

import static dev.mcoo.irisaddon.optics.RayMath.smoothstep01;

/**
 * Radial irradiance in tangent space. Shared coefficients keep the raster cone
 * and the disk of secondary rays on the same profile. Radius 1 is the outer cone.
 */
record BeamProfile(float inner, float focus, float gain, float head) {
    /** 全局亮度标定（100% / 45° / 100 格在实机上目视标定）。 */
    static float intensity() { return 0.55f * IrisAddonConfig.beamIntensity(); }

    static BeamProfile forLight(VolumetricBeam beam, EditorOptics.Emitter editor) {
        BeamProfile p = IrisAddonConfig.beamProfile(beam.apertureRadius());
        return editor != null && editor.kind() == EditorOptics.Kind.SPOT
                ? new BeamProfile(editor.edge(), p.focus, p.gain, p.head) : p;
    }

    static BeamProfile of(float sharpness, float softness, float focus, float aperture) {
        // Finite apertures keep a broader plateau for the large stage fixture.
        float head = aperture > .15f ? 1f : 0f;
        float inner = sharpness * (1f - softness * (1f - .24f * head));
        // Area integral of 1-smoothstep(inner,1,r) over a unit disk.
        // Bound compensation so a feathered beam never burns out the center.
        float gain = Math.min(1.32f, (float)Math.sqrt(area(sharpness)/area(inner)));
        return new BeamProfile(inner, focus, gain, head);
    }

    private static float area(float e) { return .3f + .4f*e + .3f*e*e; }

    double weight(double r) {
        double rim = 1 - smoothstep01(inner, 1, r);
        double core = 1 - .24 * r*r;
        double hotspot = 1 - smoothstep01(0, .62, r);
        double lens = 1 + focus * (head > 0 ? 1.28*hotspot - .18 : .36*hotspot - .08);
        return gain * rim * core * lens;
    }
}
