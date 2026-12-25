package dev.mcoo.irisaddon;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/** Render-thread handshake. Never suppress direct transmission unless this light
 * actually delivered traced geometry to the current Iris framebuffer. */
public final class EditorOptics {
    public enum Kind { POINT, AREA, SPOT }
    public record Emitter(Object key, VolumetricBeam beam, Kind kind, float edge,
                          float width, float height, float volume, float reflection,
                          boolean refract, float diffuse, int rays, int bounces) {}
    public static Runnable capture = () -> {};
    public static Supplier<List<Emitter>> source = List::of;
    private static final Set<Object> transmitted = new HashSet<>();
    public static boolean replacesTransmission(Object light) { return transmitted.contains(light); }
    public static void clear() { transmitted.clear(); }
    static void accept(Emitter light) { transmitted.add(light.key()); }

    static List<Emitter> collect() {
        clear();
        try {
            return source.get();
        } catch (RuntimeException | LinkageError error) {
            McooLightIrisAddon.LOGGER.warn("Disabling Vector3 secondary lighting after editor error", error);
            source = List::of;
            return List.of();
        }
    }
    private EditorOptics() {}
}
