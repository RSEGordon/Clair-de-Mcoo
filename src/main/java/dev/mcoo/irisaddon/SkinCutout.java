package dev.mcoo.irisaddon;

import java.util.BitSet;
import java.util.function.IntPredicate;

/** Nearest-filtered skin or item coverage. Reuse the clipped faces in every shadow path. */
final class SkinCutout {
    @FunctionalInterface
    interface VertexSink { void vertex(float x, float y, float z); }

    private final int width, height;
    private final BitSet solid;

    SkinCutout(int width, int height, int[] pixels) {
        // Vanilla entityTranslucent discards alpha < 0.1 before applying lighting.
        this(width, height, i -> (pixels[i] >>> 24) >= 26);
    }

    SkinCutout(int width, int height, IntPredicate covered) {
        this.width = width;
        this.height = height;
        solid = new BitSet(width * height);
        for (int i = 0; i < width * height; i++) if (covered.test(i)) solid.set(i);
    }

    boolean opaque(float u, float v) {
        int x = Math.clamp((int)(u * width), 0, width - 1);
        int y = Math.clamp((int)(v * height), 0, height - 1);
        return solid.get(y * width + x);
    }

    // Player cubes use rectangular UVs. Work along vertices 0->1 and 0->3 so that
    // mirrored limbs, rotated faces and the current pose all use the same mapping.
    void clip(float[] xyz, float[] uv, VertexSink sink) {
        int x = Math.round(uv[0] * width), y = Math.round(uv[1] * height);
        int dx = Math.round(uv[2] * width) - x, dy = Math.round(uv[3] * height) - y;
        int ex = Math.round(uv[6] * width) - x, ey = Math.round(uv[7] * height) - y;
        int w = Math.abs(dx) + Math.abs(dy), h = Math.abs(ex) + Math.abs(ey);
        // A custom 3D skin mesh may map a whole side wall to a single texel.
        if (w == 0 || h == 0 || !((dx == 0 && ey == 0) || (dy == 0 && ex == 0))
                || x < 0 || y < 0 || x > width || y > height
                || x+dx+ex < 0 || x+dx+ex > width || y+dy+ey < 0 || y+dy+ey > height) {
            if (opaque((uv[0]+uv[2]+uv[4]+uv[6]) * .25f, (uv[1]+uv[3]+uv[5]+uv[7]) * .25f))
                full(xyz, sink);
            return;
        }
        int across = Integer.signum(dx) + Integer.signum(dy) * width;
        int down = Integer.signum(ex) + Integer.signum(ey) * width;
        int start = (y - (dy < 0 || ey < 0 ? 1 : 0)) * width + x - (dx < 0 || ex < 0 ? 1 : 0);
        // Merge equal adjacent spans vertically. Even a completely solid HD face
        // stays one quad. No per-pixel vertices, texture readbacks or GL changes.
        for (int row = 0; row < h; row++) {
            int base = start + row * down;
            for (int i = 0; i < w;) {
                if (!solid.get(base + i * across)) { i++; continue; }
                int left = i++;
                while (i < w && solid.get(base + i * across)) i++;
                if (row > 0 && sameRun(base - down, across, w, left, i)) continue;
                int bottom = row + 1;
                while (bottom < h && sameRun(start + bottom * down, across, w, left, i)) bottom++;
                if (left == 0 && i == w && row == 0 && bottom == h) { full(xyz, sink); return; }
                float a = (float)left / w, b = (float)i / w, c = (float)row / h, d = (float)bottom / h;
                point(xyz, a, c, sink);
                point(xyz, b, c, sink);
                point(xyz, b, d, sink);
                point(xyz, a, d, sink);
            }
        }
    }

    private boolean sameRun(int base, int step, int w, int left, int right) {
        if (left > 0 && solid.get(base + (left - 1) * step)) return false;
        if (right < w && solid.get(base + right * step)) return false;
        for (int i = left; i < right; i++) if (!solid.get(base + i * step)) return false;
        return true;
    }

    private static void full(float[] p, VertexSink sink) {
        for (int i = 0; i < 12; i += 3) sink.vertex(p[i], p[i+1], p[i+2]);
    }

    private static void point(float[] p, float a, float b, VertexSink sink) {
        sink.vertex(p[0] + a*(p[3]-p[0]) + b*(p[9]-p[0]),
                    p[1] + a*(p[4]-p[1]) + b*(p[10]-p[1]),
                    p[2] + a*(p[5]-p[2]) + b*(p[11]-p[2]));
    }
}
