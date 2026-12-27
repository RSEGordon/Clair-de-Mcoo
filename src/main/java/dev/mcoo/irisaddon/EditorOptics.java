package dev.mcoo.irisaddon;

import java.util.List;
import java.util.function.Supplier;

/** Render-thread bridge. No optional mod classes are referenced by the Iris pass. */
public final class EditorOptics {
    public enum Kind { POINT, AREA, SPOT }
    public record Emitter(VolumetricBeam beam, Kind kind, float edge,
                          float width, float height, float volume, float reflection,
                          boolean refract, boolean dispersion, float diffuse, int rays, int bounces, float waterDrop,
                          float shadow, float softness, int samples, boolean allowStraightGlass) {
        // A narrow, axis-normal panel sees parallel glass faces with negligible
        // lateral displacement. Keep its full-resolution transmitted footprint.
        boolean directGlass() {
            var a = beam.axis();
            return allowStraightGlass && kind == Kind.AREA && beam.tanHalf() <= .01f
                    && Math.max(Math.abs(a.x), Math.max(Math.abs(a.y), Math.abs(a.z))) >= .99999f;
        }
        // A chain of glass cells can filter the visibility atlas down to
        // zero. Keep the CPU and GPU on the same path for the entire emitter.
        Emitter checkGlass(net.minecraft.client.multiplayer.ClientLevel level, GpuVoxelGrid grid) {
            if (!refract || !directGlass()) return this;
            var a = beam.axis();
            int cells = 0;
            for (int i = 0; i < Math.min(beam.range(), 384); i++) {
                double t = i + .5;
                int code = grid.blockCodeAt(level, (int)Math.floor(beam.originX()+a.x*t),
                        (int)Math.floor(beam.originY()+a.y*t), (int)Math.floor(beam.originZ()+a.z*t));
                if (code == 1) break;
                if (code >= 2 && code <= 18 && ++cells > 2)
                    return new Emitter(beam, kind, edge, width, height, volume, reflection,
                            refract, dispersion, diffuse, rays, bounces, waterDrop, shadow, softness, samples, false);
            }
            return this;
        }
        public boolean secondary() { return rays > 0 && (reflection > 0 || refract || diffuse > 0); }
    }
    /** The five borrowed buffers live in Vector3. Clair owns all lighting and render targets. */
    public record Grid(int x, int y, int z, int nx, int ny, int nz, int entities, int[] buffers) {}
    public record Frame(List<Emitter> lights, Grid grid, float seconds) {}
    public static final Frame EMPTY = new Frame(List.of(), null, Float.NaN);
    public static boolean editorInstalled;
    public static Supplier<String> decoder;
    public static Supplier<Frame> source = () -> EMPTY;
    private static boolean submitted;
    private static float seconds = Float.NaN;
    private static boolean warned;

    static Frame collect() {
        submitted = false;
        seconds = Float.NaN;
        try {
            Frame frame = source.get();
            seconds = frame.seconds();
            warned = false;
            return frame;
        } catch (RuntimeException | LinkageError error) {
            if (!warned) McooLightIrisAddon.LOGGER.warn("Clair could not collect editor lights, using Vector3", error);
            warned = true;
            return EMPTY;
        }
    }
    static float time(long origin) {
        return Float.isFinite(seconds) ? seconds : (float)((System.nanoTime() - origin) * 1e-9);
    }
    static void submitted() { submitted = true; }
    public static boolean delivered() { return submitted; }
    public static void clear() { submitted = false; }
    public static void finishCapture() { if (HdrPhotoFrame.deferred()) HdrPhotoFrame.finish(); }
    private EditorOptics() {}
}
