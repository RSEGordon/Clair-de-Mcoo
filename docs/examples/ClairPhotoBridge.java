package dev.mcoo.time;

import dev.mcoo.irisaddon.ClairHdrApi;
import static org.lwjgl.opengl.GL33C.*;

/** Optional adapter: load this class only after detecting ClairHdrApi v1. */
public final class ClairPhotoBridge implements ClairHdrApi.Listener, AutoCloseable {
    private float[] base;
    private int width, height;

    public ClairPhotoBridge() {
        ClairHdrApi.registerHdrListener(this);
    }

    /** Call once after capturing this frame's pre-tonemap, bottom-up, RGB float array. */
    public void arm(float[] rgb, int w, int h) {
        if (w <= 0 || h <= 0 || rgb.length != 3L * w * h) throw new IllegalArgumentException();
        base = rgb;
        width = w;
        height = h;
    }

    @Override public boolean wantsCapture(int w, int h) {
        return base != null && w == width && h == height;
    }

    @Override public void onLightTexture(int texture, int w, int h) {
        if (!wantsCapture(w, h)) return;
        float[] rgb = base;
        disarm(); // avoid double addition even if the pipeline runs again
        float[] light = new float[rgb.length];
        int bound = glGetInteger(GL_TEXTURE_BINDING_2D);
        int pbo = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
        int[] keys = {GL_PACK_ALIGNMENT, GL_PACK_ROW_LENGTH, GL_PACK_SKIP_ROWS,
                      GL_PACK_SKIP_PIXELS, GL_PACK_SWAP_BYTES};
        int[] saved = new int[keys.length];
        for (int i = 0; i < keys.length; i++) saved[i] = glGetInteger(keys[i]);
        try {
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
            for (int key : keys) glPixelStorei(key, key == GL_PACK_ALIGNMENT ? 1 : 0);
            glBindTexture(GL_TEXTURE_2D, texture);
            glGetTexImage(GL_TEXTURE_2D, 0, GL_RGB, GL_FLOAT, light);
        } finally {
            glBindTexture(GL_TEXTURE_2D, bound);
            for (int i = 0; i < keys.length; i++) glPixelStorei(keys[i], saved[i]);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
        }
        for (int i = 0; i < rgb.length; i++) rgb[i] += light[i];
    }

    /** Always call on frame end, cancellation or timeout, even when no callback arrived. */
    public void disarm() { base = null; }

    @Override public void close() {
        disarm();
        ClairHdrApi.unregisterHdrListener(this);
    }
}
