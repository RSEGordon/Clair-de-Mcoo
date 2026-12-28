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

    public static void main(String[] args) throws Exception {
        try (var jar = new ZipFile(args[0])) {
            var file = jar.getEntry("assets/vector3/shaders/include/light_voxel.glsl");
            try (var stream = jar.getInputStream(file)) {
                String source = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                check(EditorShaders.visibility(source), "void main()", "voxelEntityDistance(surface, wet, bottom, light)",
                        "clairWaterRay(origin, direction, range, result)", "packTint(tint), -t", "octDecode(vUV)",
                        "140.0/255.0", "vec3(.9216)", "medium != initial", "uClip != 0 ? clairBoundary(");
                try {
                    EditorShaders.visibility(source.replace("float voxelDistance(", "float unknown("));
                    throw new AssertionError("Unknown layout accepted");
                } catch (IllegalArgumentException expected) { }
            }
        }
        check(ShaderSource.load("beam/volume.fsh"), "void main()", "emitterCoords(", "emitterShadow(",
                "beamFalloff(u)", "waterScattering(p, wetDistance)",
                "waterCausticCurtain(p + uCamWorld)", "waterCaustics(pSurf + uCamWorld)");
        check(ShaderSource.load("optics/capsule.fsh"), "float waterCausticCurtain(",
                "beamFalloff(axial)", "waterScattering(p, waterDepth)");
        check(ShaderSource.load("optics/surface.fsh"), "float waterCaustics(");
        System.out.println("Native beam shaders and Vector3 scene decoder checks passed");
    }
}
