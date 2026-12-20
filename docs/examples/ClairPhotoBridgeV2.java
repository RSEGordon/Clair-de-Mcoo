package dev.mcoo.time;

import dev.mcoo.irisaddon.ClairHdrApiV2;
import java.util.function.Consumer;
import static dev.mcoo.irisaddon.ClairHdrApiV2.*;
import static org.lwjgl.opengl.GL33C.*;

/** Load only after probing ClairHdrApiV2. All methods are render-thread only. */
public final class ClairPhotoBridgeV2 implements Listener, AutoCloseable {
    private final Consumer<Frame> viewfinder;
    private Request shutter;
    private float[] base;
    private int width, height;

    public ClairPhotoBridgeV2(Consumer<Frame> viewfinder) {
        this.viewfinder = viewfinder;
        ClairHdrApiV2.register(this);
    }

    /** Pass the bottom-up, interleaved RGB array just captured from Iris. */
    public void arm(float[] rgb, int w, int h, boolean bloom, boolean stars, Lens lens) {
        if (w <= 0 || h <= 0 || rgb.length != 3L * w * h) throw new IllegalArgumentException();
        base = rgb;
        width = w;
        height = h;
        shutter = new Request(SCENE | (bloom ? BLOOM : 0) | (stars ? STARS : 0)
                | (viewfinder == null ? 0 : SOURCES), lens);
    }

    private static final Request PREVIEW = new Request(SOURCES, null);

    @Override public Request request(int w, int h) {
        if (base != null && width == w && height == h) return shutter;
        return viewfinder == null ? null : PREVIEW;
    }

    @Override public void onFrame(Frame frame) {
        Request request = shutter;
        float[] rgb = base;
        disarm();
        if (rgb != null && width == frame.width() && height == frame.height()
                && frame.scene() != 0 && (!request.wants(BLOOM) || frame.bloom() != 0)
                && (!request.wants(STARS) || frame.stars() != 0)) {
            addLayers(rgb, frame.scene(), frame.bloom(), frame.stars());
        }
        if (viewfinder != null) viewfinder.accept(frame); // consume visibility synchronously
    }

    // CPU example for an existing EXR writer. Prefer GPU addition when the base is a texture.
    private static void addLayers(float[] rgb, int... textures) {
        int bound = glGetInteger(GL_TEXTURE_BINDING_2D);
        int pbo = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
        int[] keys = {GL_PACK_ALIGNMENT, GL_PACK_ROW_LENGTH, GL_PACK_SKIP_ROWS,
                      GL_PACK_SKIP_PIXELS, GL_PACK_SWAP_BYTES};
        int[] saved = new int[keys.length];
        for (int i = 0; i < keys.length; i++) saved[i] = glGetInteger(keys[i]);
        float[] layer = new float[rgb.length];
        try {
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
            for (int key : keys) glPixelStorei(key, key == GL_PACK_ALIGNMENT ? 1 : 0);
            for (int texture : textures) {
                if (texture == 0) continue;
                glBindTexture(GL_TEXTURE_2D, texture);
                glGetTexImage(GL_TEXTURE_2D, 0, GL_RGB, GL_FLOAT, layer);
                for (int i = 0; i < rgb.length; i++) rgb[i] += layer[i];
            }
        } finally {
            glBindTexture(GL_TEXTURE_2D, bound);
            for (int i = 0; i < keys.length; i++) glPixelStorei(keys[i], saved[i]);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
        }
    }

    public void disarm() { base = null; shutter = null; }

    @Override public void close() {
        disarm();
        ClairHdrApiV2.unregister(this);
    }
}
