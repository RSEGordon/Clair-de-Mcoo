package dev.mcoo.irisaddon;

import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/** Optional client API. No Minecraft, Iris or GL classes in the public signatures. */
public final class ClairHdrApi {
    private ClairHdrApi() {}

    public static int version() { return 1; }

    public interface Listener {
        /** Called on the render thread. Return true only for a matching HDR shutter frame. */
        boolean wantsCapture(int width, int height);

        /** Borrowed GL_TEXTURE_2D, RGBA32F. Consume synchronously and restore any GL state you change. */
        void onLightTexture(int texture, int width, int height);
    }

    static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    /** Duplicate registration is ignored. Registration changes take effect on the next frame. */
    public static boolean registerHdrListener(Listener listener) {
        return listeners.addIfAbsent(Objects.requireNonNull(listener));
    }

    public static boolean unregisterHdrListener(Listener listener) {
        return listeners.remove(listener);
    }
}
