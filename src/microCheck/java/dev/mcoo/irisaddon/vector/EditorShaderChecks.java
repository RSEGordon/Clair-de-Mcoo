package dev.mcoo.irisaddon.vector;

import dev.mcoo.irisaddon.graphics.ShaderSource;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipFile;

/** Check the shipped voxel decoder and the native programs that consume its atlas. */
public final class EditorShaderChecks {
    private static void check(String source, String... expected) {
        if (source.contains("#include") || source.indexOf("void main()") != source.lastIndexOf("void main()"))
            throw new AssertionError("Unresolved or duplicate shader stage");
        for (String token : expected) if (!source.contains(token)) throw new AssertionError(token);
    }

    private static void checkWaterPlane() {
        if (WaterPlaneSamples.supported(.5, .5, 1, 0, 0, 1, 1, 1, (x, z) -> x == 0 && z == 0))
            throw new AssertionError("Isolated water block accepted as a plane");
        if (!WaterPlaneSamples.supported(.5, .5, 1, 0, 0, 1, .05, .05,
                (x, z) -> Math.abs(x) + Math.abs(z) <= 1))
            throw new AssertionError("Narrow emitter over open water lost its plane");
        if (WaterPlaneSamples.supported(.95, .5, .6, .8, .8, -.6, 1, 1,
                (x, z) -> z == 0 && (x == 0 || x == 1)))
            throw new AssertionError("Two side probes counted the same adjacent water block");
        if (WaterPlaneSamples.supported(.5, .5, 1, 0, 0, 1, 1, 1, (x, z) -> x != 0 || z != 0))
            throw new AssertionError("Dry entry cell accepted as a plane");
        if (!WaterPlaneSamples.supported(-.5, -.5, 1, 0, 0, 2, 10, 10,
                (x, z) -> x == -1 && (z == -1 || z == 6 || z == -8)))
            throw new AssertionError("Oblique panel lost its projected sample positions");
    }

    public static void main(String[] args) throws Exception {
        checkWaterPlane();
        try (var jar = new ZipFile(args[0])) {
            var file = jar.getEntry("assets/vector3/shaders/include/light_voxel.glsl");
            try (var stream = jar.getInputStream(file)) {
                String source = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                String decoder = EditorShaders.visibility(source);
                check(decoder, "void main()", "voxelEntityDistance(surface, wet, bottom, light)",
                        "clairWaterRay(origin, direction, range, result)", "packTint(tint), -t", "octDecode(vUV)",
                        "any(lessThan(pass, vec3(1.0)))", "vec3 transmitted = tint * filterColor;",
                        "if (max(max(transmitted.r, transmitted.g), transmitted.b) < 0.03) return hit;",
                        "tint = transmitted;", "glassStart = min(glassStart, hit);",
                        "140.0/255.0", "vec3(.9216)", "medium != initial", "uClip != 0 ? clairBoundary(");
                if (decoder.contains("tint *= pass;")
                        || decoder.indexOf("transmitted.b) < 0.03) return hit;") > decoder.indexOf("tint = transmitted;")
                        || decoder.indexOf("tint = transmitted;") > decoder.indexOf("glassStart = min(glassStart, hit);"))
                    throw new AssertionError("An opaque cutout cannot darken the ray before its hit");
                try {
                    EditorShaders.visibility(source.replace("tint *= pass;", "tint = pass;"));
                    throw new AssertionError("Unknown transmission layout accepted");
                } catch (IllegalArgumentException expected) { }
                try {
                    EditorShaders.visibility(source.replace("float voxelDistance(", "float unknown("));
                    throw new AssertionError("Unknown layout accepted");
                } catch (IllegalArgumentException expected) { }
            }
        }
        check(ShaderSource.load("beam/volume.fsh"), "void main()", "emitterCoords(", "emitterShadow(",
                "beamFalloff(u)", "waterScattering(p, wetDistance)",
                "wetInterval(delta,ray,a,b)", "slope = (localXZ+y*vertical)*invSize;",
                "float focus = waveFocus(entry);", "incident.xz * immersed", "6.28318530718 / 4096.0",
                "viewWater", "float eyeWet", "airThroughSurface", "float gradient",
                "min(eyeDepth, min(uEmitter.y, uEmitter.z))", "float nearField", "t * invPath",
                "waterCausticCurtain(p + uCamWorld)", "waterCaustics(pSurf + uCamWorld)");
        check(ShaderSource.load("optics/capsule.fsh"), "float waterCausticCurtain(",
                "beamFalloff(axial)", "waterScattering(p, waterDepth)");
        check(ShaderSource.load("optics/surface.fsh"), "float waterCaustics(");
        System.out.println("Native beam shaders and Vector3 scene decoder checks passed");
    }
}
