package dev.mcoo.irisaddon.vector;

import dev.mcoo.irisaddon.graphics.ShaderSource;
import java.io.IOException;
import java.nio.file.Files;
import java.util.regex.Pattern;
import net.fabricmc.loader.api.FabricLoader;

/** Only the decoder for Vector3's packed voxel buffers is version-specific.
 * Never rewrite a game's or resource pack's lighting shaders. */
public final class EditorShaders {
    public static String visibility() {
        var mod = FabricLoader.getInstance().getModContainer("vector3").orElseThrow();
        var path = mod.findPath("assets/vector3/shaders/include/light_voxel.glsl").orElseThrow();
        try {
            return visibility(Files.readString(path));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read Vector3 voxel layout",e);
        }
    }

    // The single tint in the atlas describes the transmitted segment before
    // the blocker. A zero-transmittance cutout ends that segment. Folding
    // black into it would extinguish the entire shaft up to the camera.
    private static final Pattern TRANSMISSION = Pattern.compile(
            Pattern.quote("tint *= pass;") + "\\s+"
            + Pattern.quote("if (max(max(tint.r, tint.g), tint.b) < 0.03) return hit;") + "\\s+"
            + Pattern.quote("glassStart = min(glassStart, hit);"));

    private static final String FILTER = """
            if (any(lessThan(pass, vec3(1.0)))) {
                vec3 filterColor = all(lessThan(abs(pass - vec3(140.0/255.0)), vec3(.001)))
                        ? vec3(.9216) : pass;
                vec3 transmitted = tint * filterColor;
                if (max(max(transmitted.r, transmitted.g), transmitted.b) < 0.03) return hit;
                tint = transmitted;
                glassStart = min(glassStart, hit);
            }
            """;

    static String visibility(String voxels) {
        if (!voxels.contains("float voxelDistance(") || !voxels.contains("float voxelEntityDistance(")
                || !voxels.contains("int voxelCell(")) throw new IllegalArgumentException("Unknown voxel layout");
        // A white water voxel changes medium but does not begin a glass tint.
        // Ordinary clear glass is encoded as 0x8c8c8c. Keep the two Fresnel
        // interfaces (n = 1.5) in this private decoder only.
        var region = TRANSMISSION.matcher(voxels);
        if (!region.find() || region.start() < voxels.indexOf("float voxelDistance(") || region.find())
            throw new IllegalArgumentException("Unknown Vector3 transmission layout");
        voxels = region.replaceFirst(FILTER);
        return ShaderSource.load("beam/visibility.fsh")
                .replace("#include \"scene/voxels\"", voxels)
                .replace("#include \"editor/medium.glsl\"", ShaderSource.load("editor/medium.glsl"))
                .replace("#include \"editor/water.glsl\"", ShaderSource.load("editor/water.glsl"));
    }
    private EditorShaders() {}
}
