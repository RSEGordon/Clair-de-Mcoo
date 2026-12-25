package dev.mcoo.irisaddon.vector;

import dev.mcoo.irisaddon.graphics.ShaderSource;

/** Keep Vector3's bindings and data decoding. Select exactly one lighting kernel per pass. */
public final class EditorShaders {
    private static volatile boolean compatible = true;

    public static boolean compatible() { return compatible; }

    public static String patch(String pass, String source) {
        // A resource pack can replace individual shaders. A changed layout must
        // disable all three branches together rather than mix lighting models.
        String result = inject(pass, source);
        if (result == source) compatible = false;
        return result;
    }

    static String inject(String pass, String source) {
        String entry = "void main() {";
        if (!source.contains(entry) || !source.contains("vec4 WorldX;")
                || !source.contains("vec4 WorldY;") || source.contains("WorldX.w")
                || source.contains("WorldY.w") || source.contains("clairLighting")) return source;
        if (source.contains("WorldZ.w") || !source.contains("vec4 WorldZ;")) return source;
        if ("visibility".equals(pass)) {
            String output = "packTint(tint), 1.0);";
            if (!source.contains(output) || !source.contains("voxelDistance(origin, direction, range")) return source;
            // Always bake distance independently of the current light flags.
            // The cached map can be reused after a settings change.
            return source.replace(entry, ShaderSource.load("editor/medium.glsl") + entry)
                    .replace(output, "packTint(tint), clairBoundary(origin, direction, range));");
        }
        if ("volume".equals(pass)) {
            String condition = "vec3 visible = reach < entry.x ?";
            if (!source.contains(condition)) return source;
            source = source.replace(condition, "vec3 visible = reach < entry.x && (WorldZ.w < 0.5 || reach < entry.w) ?");
        }
        String[] required = switch (pass) {
            case "shadow" -> new String[]{"voxelTransmit(", "voxelEntityBlocked(", "float blocked(", "float footprint("};
            case "volume" -> new String[]{"bool areaInterval(", "vec3 mapVisibility(", "vec3 screenOcclusion(", "FOG_CELLS"};
            case "surface" -> new String[]{"vec3 surfaceAlbedo(", "vec3 shadowOcclusion(", "vec3 surfaceNormal("};
            default -> new String[]{};
        };
        if (required.length == 0) return source;
        for (String helper : required) if (!source.contains(helper)) return source;
        String kernel = ShaderSource.load("editor/profile.glsl") + ShaderSource.load("editor/" + pass + ".glsl");
        if ("shadow".equals(pass)) kernel = ShaderSource.load("editor/medium.glsl") + kernel;
        return source.replace(entry, kernel + """
                void main() {
                    if (WorldX.w >= 1.0) {
                        fragColor = vec4(clairLighting(), 1.0);
                        return;
                    }
                """);
    }
    private EditorShaders() {}
}
