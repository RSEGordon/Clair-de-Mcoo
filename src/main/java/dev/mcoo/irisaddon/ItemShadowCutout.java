package dev.mcoo.irisaddon;

import it.unimi.dsi.fastutil.floats.FloatArrayList;
import java.util.WeakHashMap;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.resources.model.geometry.BakedQuad;

/** Cache local faces, never an entity pose. Atlas reloads replace both weak keys. */
final class ItemShadowCutout {
    private static final WeakHashMap<SpriteContents, SkinCutout> masks = new WeakHashMap<>();
    private static final WeakHashMap<BakedQuad, float[]> faces = new WeakHashMap<>();
    private static final float[] FULL = new float[0];

    private ItemShadowCutout() {}

    /** null means use the original quad, zero vertices means fully transparent. */
    static float[] vertices(BakedQuad quad) {
        if (quad == null || quad.materialInfo() == null || quad.materialInfo().sprite() == null) return null;
        var sprite = quad.materialInfo().sprite();
        var contents = sprite.contents();
        if (contents == null || contents.transparency().isOpaque()) return null;
        float[] cached = faces.get(quad);
        if (cached == null) {
            try {
                float du = sprite.getU1() - sprite.getU0(), dv = sprite.getV1() - sprite.getV0();
                if (du <= 0 || dv <= 0) return null;
                float[] xyz = new float[12], uv = new float[8];
                for (int i = 0; i < 4; i++) {
                    var p = quad.position(i);
                    xyz[i*3] = p.x();
                    xyz[i*3+1] = p.y();
                    xyz[i*3+2] = p.z();
                    long packed = quad.packedUV(i);
                    uv[i*2] = (UVPair.unpackU(packed) - sprite.getU0()) / du;
                    uv[i*2+1] = (UVPair.unpackV(packed) - sprite.getV0()) / dv;
                }
                SkinCutout mask = masks.computeIfAbsent(contents, ItemShadowCutout::mask);
                var points = new FloatArrayList(12);
                mask.clip(xyz, uv, (x, y, z) -> {
                    points.add(x);
                    points.add(y);
                    points.add(z);
                });
                cached = points.size() == 12 && java.util.Arrays.equals(xyz, points.elements())
                        ? FULL : points.toFloatArray();
            } catch (RuntimeException unavailable) {
                // A custom sprite can lose its CPU pixels during a reload.
                return null;
            }
            faces.put(quad, cached);
        }
        return cached == FULL ? null : cached;
    }

    private static SkinCutout mask(SpriteContents sprite) {
        int w = sprite.width();
        // Generated animated item models share one silhouette across their frames.
        int[] frames = sprite.getUniqueFrames().toIntArray();
        return new SkinCutout(w, sprite.height(), i -> {
            for (int frame : frames) if (!sprite.isTransparent(frame, i % w, i / w)) return true;
            return false;
        });
    }
}
