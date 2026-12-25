package dev.mcoo.irisaddon.vector;

import java.nio.charset.StandardCharsets;
import java.util.zip.ZipFile;

/** Verify the optional dependency's actual shaders, including native fallback. */
public final class EditorShaderChecks {
    public static void main(String[] args) throws Exception {
        try (var jar = new ZipFile(args[0])) {
            for (String pass : new String[]{"surface", "shadow", "volume"}) {
                var file = jar.getEntry("assets/vector3/shaders/post/light_" + pass + ".fsh");
                String source;
                try (var stream = jar.getInputStream(file)) {
                    source = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                }
                String patched = EditorShaders.inject(pass, source);
                if (!patched.contains("vec3 clairLighting()") || !patched.contains("if (WorldX.w >= 1.0)")
                        || !patched.contains("float clairField(") || !patched.endsWith(source.substring(source.indexOf("void main() {") + 13))
                        || patched.indexOf("void main()") != patched.lastIndexOf("void main()")
                        || EditorShaders.inject(pass, patched) != patched) throw new AssertionError(pass);
                String changed = source.replace("vec4 WorldX;", "vec4 NewLayout;");
                if (EditorShaders.inject(pass, changed) != changed) throw new AssertionError("layout " + pass);
            }
        }
        System.out.println("Vector3 lighting kernels and native fallback checks passed");
    }
}
