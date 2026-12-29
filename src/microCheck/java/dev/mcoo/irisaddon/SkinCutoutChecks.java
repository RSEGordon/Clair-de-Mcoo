package dev.mcoo.irisaddon;

import java.util.Arrays;

/** Check the area and position of every covered texel, including mirrored player limbs. */
final class SkinCutoutChecks {
    static void run() {
        for (int size : new int[]{64, 128}) {
            int[] pixels = new int[size * size];
            int step = size / 64;
            int x = 40 * step, y = 8 * step, w = 8 * step, h = 8 * step;
            float[] xyz = {0,0,2, 1,0,2, 1,1,2, 0,1,2};
            float[] uv = {.625f,.125f, .75f,.125f, .75f,.25f, .625f,.25f};
            new SkinCutout(size,size,pixels).clip(xyz, uv, (a,b,c) -> {
                throw new AssertionError("Transparent hat cast a shadow");
            });
            for (int i = 0; i < h; i++) for (int j = 0; j < w; j++)
                pixels[(y+i)*size+x+j] = ((i * 7 + j * 13) % 5 < 2 ? 26 : 25) << 24;
            for (int rotate = 0; rotate < 4; rotate++) for (int flip : new int[]{-1,1}) {
                float[] map = new float[8];
                for (int k = 0; k < 4; k++)
                    System.arraycopy(uv, 2*((rotate+k*flip+4)%4), map, k*2, 2);
                boolean[] seen = new boolean[w*h];
                int[] count = {0};
                float[] points = new float[8];
                new SkinCutout(size,size,pixels).clip(xyz, map, (a,b,c) -> {
                    if (c != 2) throw new AssertionError("Face moved out of plane");
                    points[count[0]++] = a;
                    points[count[0]++] = b;
                    if (count[0] < 8) return;
                    count[0] = 0;
                    for (int j = Math.round(points[1]*h); j < Math.round(points[5]*h); j++)
                        for (int i = Math.round(points[0]*w); i < Math.round(points[4]*w); i++) {
                            if (seen[j*w+i]) throw new AssertionError("Overlapping spans");
                            seen[j*w+i] = true;
                        }
                });
                for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) {
                    float a = (i+.5f)/w, b = (j+.5f)/h;
                    int u = (int)(size*(map[0]+a*(map[2]-map[0])+b*(map[6]-map[0])));
                    int v = (int)(size*(map[1]+a*(map[3]-map[1])+b*(map[7]-map[1])));
                    if (seen[j*w+i] != ((pixels[v*size+u] >>> 24) >= 26))
                        throw new AssertionError("Skin UV orientation or alpha threshold");
                }
            }
            Arrays.fill(pixels, -1);
            int[] n = {0};
            new SkinCutout(size,size,pixels).clip(xyz, uv, (a,b,c) -> n[0]++);
            if (n[0] != 4) throw new AssertionError("Solid quad unnecessarily split");
        }
        System.out.println("Skin cutout, mirrored UVs and alpha threshold checks passed");
    }
}
