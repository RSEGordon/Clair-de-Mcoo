package dev.mcoo.irisaddon;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/** Optional, client-only photography contract. All callbacks run on the render thread. */
public final class ClairHdrApiV2 {
    private ClairHdrApiV2() {}

    public static final int SCENE = 1, BLOOM = 2, STARS = 4, SOURCES = 8;
    public static int version() { return 2; }
    public static int capabilities() { return SCENE | BLOOM | STARS | SOURCES; }

    /** Optical settings for the requested star texture only. */
    public record Lens(int blades, float intensity, float length) {
        public Lens {
            if (blades < 3 || blades > 16 || !(intensity >= 0 && intensity <= 16)
                    || !(length >= .4f && length <= 2f)) throw new IllegalArgumentException("Invalid lens");
        }
        public int spikes() { return (blades & 1) == 0 ? blades : blades * 2; }
    }

    /** Bitwise OR of desired layers. A null lens inherits the current aperture parameters. */
    public record Request(int layers, Lens lens) {
        public Request {
            if ((layers & ~capabilities()) != 0) throw new IllegalArgumentException("Unknown layer");
        }
        public boolean wants(int flag) { return (layers & flag) != 0; }
    }

    public enum Kind { WORLD, DISPLAY, VEHICLE, FIREWORK }

    /** ID is stable within a world and kind. UV origin is bottom left. RGB precedes visibility. */
    public record Source(Kind kind, long id, float u, float v, float depthBlocks,
                         float red, float green, float blue, float radiusPixels) {}

    /** Read-only borrowed GL_TEXTURE_2D names, valid only inside onFrame. Zero means absent.
     * Visibility is one row; red at column i corresponds to sources().get(i). */
    public record Frame(int width, int height, int scene, int bloom, int stars,
                        List<Source> sources, int visibility) {}

    public interface Listener {
        /** Return null to skip this frame. Do not change GL state here. */
        Request request(int width, int height);
        /** Opt in only if the consumer runs after the editor's normal light pass. */
        default boolean afterEditorLights() { return false; }
        /** Consume synchronously, restoring any GL state you change before returning. */
        void onFrame(Frame frame);
    }

    static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    public static boolean register(Listener listener) { return listeners.addIfAbsent(Objects.requireNonNull(listener)); }
    public static boolean unregister(Listener listener) { return listeners.remove(listener); }
}
