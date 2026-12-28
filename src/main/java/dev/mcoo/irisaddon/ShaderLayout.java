package dev.mcoo.irisaddon;

/** Coordinate contracts observed in Iris's preprocessed programs, once per pipeline.
 * Keep unknown packs on the conventional full-screen post-final path. */
public record ShaderLayout(boolean finalLens, boolean halfDepth) {
    public static final ShaderLayout STANDARD = new ShaderLayout(false, false);

    public interface Provider {
        ShaderLayout mcooIris$layout();
    }

    static ShaderLayout of(Object pipeline) {
        if (pipeline instanceof Provider provider) {
            ShaderLayout layout = provider.mcooIris$layout();
            if (layout != null) return layout;
        }
        return STANDARD;
    }

    public static ShaderLayout detect(String terrain, String last) {
        boolean lens = false, half = false;
        if (last.contains("fisheyeUV")) {
            String f = compact(last);
            lens = f.contains("vec2fisheyeUV=(centeredCoord+shake-0.5)*")
                    && f.contains("color.g=texture2D(colortex0,fisheyeUV).g;")
                    && f.contains("color.r=texture2D(colortex0,redUV).r;")
                    && f.contains("color.b=texture2D(colortex0,blueUV).b;");
        }
        // Half-resolution *viewport in a full-size texture*, not a small
        // texture, a downsampled effect or just an unused function definition.
        if (terrain.contains("DownscaleProjectionCoord")) {
            String v = compact(terrain);
            half = v.contains("vec4DownscaleProjectionCoord(vec4pos){pos.xy=pos.xy*0.5+0.5;"
                    + "pos.xy*=0.5;pos.xy=pos.xy*2.0-1.0;returnpos;}")
                    && v.contains("pos.xyz/=pos.w;pos=DownscaleProjectionCoord(pos);")
                    && v.contains("FinalVertexTransformTAA(gl_Position,preDownscaleProjPos);");
        }
        return lens || half ? new ShaderLayout(lens, half) : STANDARD;
    }

    // Ignore example code inside comments. No regex backtracking on a large shader.
    private static String compact(String source) {
        var result = new StringBuilder(source.length());
        for (int i = 0; i < source.length(); i++) {
            char ch = source.charAt(i);
            if (ch == '/' && i+1 < source.length()) {
                char next = source.charAt(i+1);
                if (next == '/') {
                    i = source.indexOf('\n',i+2);
                    if (i < 0) break;
                    continue;
                }
                if (next == '*') {
                    int end = source.indexOf("*/",i+2);
                    if (end < 0) break;
                    i = end+1;
                    continue;
                }
            }
            if (!Character.isWhitespace(ch)) result.append(ch);
        }
        return result.toString();
    }
}
