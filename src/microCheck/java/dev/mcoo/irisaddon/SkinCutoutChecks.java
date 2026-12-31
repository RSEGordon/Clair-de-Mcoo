package dev.mcoo.irisaddon;

import java.util.Arrays;

/** Check the area and position of every covered texel, including mirrored player limbs. */
final class SkinCutoutChecks {
    static void run() {
        checkHeldItem();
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

    private static void checkHeldItem() {
        // A narrow shaft and wider tip on a 32x32 sprite. A hole in the tip
        // must stay open on both faces, including the mirrored, inset UVs.
        int size = 32;
        boolean[] pixels = new boolean[size * size];
        for (int y = 1; y < 31; y++) {
            int radius = y < 7 ? 3 : 1;
            Arrays.fill(pixels, y*size + 16-radius, y*size + 16+radius, true);
        }
        pixels[4*size+15] = false;
        SkinCutout mask = new SkinCutout(size, size, i -> pixels[i]);
        float[] face = {0,0,0, 32,0,0, 32,32,0, 0,32,0};
        for (boolean mirror : new boolean[]{false, true}) {
            float left = mirror ? .999f : .001f, right = 1f-left;
            float[] uv = {left,.001f, right,.001f, right,.999f, left,.999f};
            int[] hits = new int[pixels.length];
            float[] bounds = new float[8];
            int[] index = {0};
            mask.clip(face, uv, (x, y, z) -> {
                bounds[index[0]++] = x;
                bounds[index[0]++] = y;
                if (index[0] != 8) return;
                index[0] = 0;
                for (int row = (int) bounds[1]; row < bounds[5]; row++)
                    for (int col = (int) bounds[0]; col < bounds[4]; col++)
                        hits[row*size+col]++;
            });
            for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) {
                boolean solid = pixels[y*size + (mirror ? size-1-x : x)];
                if (hits[y*size+x] != (solid ? 1 : 0)) throw new AssertionError("Item silhouette mismatch");
            }
        }
        System.out.println("Held item silhouette, inset UVs and transparent holes passed");
    }
}
