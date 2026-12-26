package dev.mcoo.irisaddon.vector;

import dev.mcoo.irisaddon.graphics.ShaderSource;
import java.io.IOException;
import java.nio.file.Files;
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

    static String visibility(String voxels) {
        if (!voxels.contains("float voxelDistance(") || !voxels.contains("float voxelEntityDistance(")
                || !voxels.contains("int voxelCell(")) throw new IllegalArgumentException("Unknown voxel layout");
        // Vector3 encodes ordinary clear glass as 0x8c8c8c. In our private
        // decoder use two normal-incidence Fresnel interfaces (n = 1.5).
        voxels = voxels.replace("tint *= pass;",
                "tint *= all(lessThan(abs(pass - vec3(140.0/255.0)), vec3(.001))) ? vec3(.9216) : pass;");
        return ShaderSource.load("beam/visibility.fsh")
                .replace("#include \"scene/voxels\"", voxels)
                .replace("#include \"editor/medium.glsl\"", ShaderSource.load("editor/medium.glsl"))
                .replace("#include \"editor/water.glsl\"", ShaderSource.load("editor/water.glsl"));
    }
    private EditorShaders() {}
}
