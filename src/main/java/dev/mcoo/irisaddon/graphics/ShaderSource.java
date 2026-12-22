package dev.mcoo.irisaddon.graphics;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/** Built-in programs use the mod classpath, independent of resource-pack reloads. */
public final class ShaderSource {
    private ShaderSource() {}

    public static String load(String name) {
        String source = read(name);
        String include = "#include \"optics/receiver.glsl\"";
        return source.contains(include) ? source.replace(include, read("optics/receiver.glsl")) : source;
    }

    private static String read(String name) {
        String path = "/assets/clair_de_mcoo/shaders/" + name;
        try (var stream = ShaderSource.class.getResourceAsStream(path)) {
            if (stream == null) throw new IllegalStateException("Missing shader: " + path);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read shader: " + path, e);
        }
    }
}
