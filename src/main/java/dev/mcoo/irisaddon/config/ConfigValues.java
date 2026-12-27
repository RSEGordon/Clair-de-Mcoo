package dev.mcoo.irisaddon.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Parser for the existing UTF-8 key=value format, including legacy boolean spellings. */
public final class ConfigValues {
    private ConfigValues() {}

    public static Map<String, String> read(Path path) throws IOException {
        // Case-insensitive keys: the *.properties writer uses camelCase (beam.occlusionMode,
        // starburst.apertureBlades, ...), while hand-edited files may use any case.
        Map<String, String> values = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) {
                continue;
            }
            int split = trimmed.indexOf('=');
            if (split <= 0) {
                continue;
            }
            values.put(trimmed.substring(0, split).trim(),
                    trimmed.substring(split + 1).trim());
        }
        return values;
    }

    /**
     * Retain settings of absent extensions on save, including when editing a custom preset.
     * Read the destination, not the last loaded values. The preset and main file may differ.
     */
    public static void preserveUnknown(Path destination, StringBuilder out) throws IOException {
        if (!Files.isRegularFile(destination)) return;
        Map<String, String> previous = read(destination);
        out.toString().lines().forEach(line -> {
            int split = line.indexOf('=');
            if (split > 0 && !line.startsWith("#")) previous.remove(line.substring(0, split).trim());
        });
        previous.forEach((key, value) -> out.append(key).append('=').append(value).append('\n'));
    }

    public static boolean parseOcclusionMode(String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if ("gpu".equals(value)) {
            return true;
        }
        if ("cpu".equals(value)) {
            return false;
        }
        return fallback;
    }

    public static boolean parseBoolean(String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        if ("true".equalsIgnoreCase(raw) || "1".equals(raw) || "yes".equalsIgnoreCase(raw)) {
            return true;
        }
        if ("false".equalsIgnoreCase(raw) || "0".equals(raw) || "no".equalsIgnoreCase(raw)) {
            return false;
        }
        return fallback;
    }

    public static float parseFloat(String raw, float fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Float.parseFloat(raw);
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    public static float clamp(float value, float min, float max, float fallback) {
        if (!Float.isFinite(value)) {
            return fallback;
        }
        return Math.max(min, Math.min(max, value));
    }
}
