package dev.mcoo.irisaddon;

import java.util.ArrayList;
import net.minecraft.client.Camera;
import net.minecraft.util.Mth;

/** Particle extraction precedes Iris world rendering. Drain once at the optical pass. */
public final class FireworkLights {
    /** Marks just the two vanilla particles that need CPU extraction for Clair. */
    public interface Emitter {}

    public static boolean active() {
        return (IrisAddonConfig.fireworkHaloEnabled() || (IrisAddonConfig.fireworkStarsEnabled()
                && (IrisAddonConfig.starburstEnabled() || !ClairHdrApiV2.listeners.isEmpty())))
                && IrisPointLightCollector.stageReady() && IrisCompat.shadersActive();
    }
    private static final int MAX_SPARKS = 1536;
    private static final SparkBudget budget = new SparkBudget(MAX_SPARKS);
    private static final ArrayList<IrisPointLightCollector.PointLight> sparks = new ArrayList<>(MAX_SPARKS);
    private static final ArrayList<IrisPointLightCollector.PointLight> flashes = new ArrayList<>(16);

    private FireworkLights() {}

    public static void clear() {
        budget.clear();
        sparks.clear();
        flashes.clear();
    }

    public static boolean collect(Object particle, Camera camera, float partial, int age, int lifetime,
                                  double xo, double yo, double zo, double x, double y, double z,
                                  float red, float green, float blue, float alpha, boolean flash) {
        if (!active() || IrisCompat.shadowPass() || (flash && flashes.size() >= 16)) return false;
        var eye = camera.position();
        float dx = (float)(Mth.lerp(partial, xo, x) - eye.x);
        float dy = (float)(Mth.lerp(partial, yo, y) - eye.y);
        float dz = (float)(Mth.lerp(partial, zo, z) - eye.z);
        if (camera.forwardVector().dot(dx, dy, dz) <= .05f) return false;
        float t = Math.clamp((age + partial) / Math.max(1, lifetime), 0f, 1f);
        float fade = (1-t)*(1-t)*(1+2*t);
        float radius = flash ? 4f + 5f*t : .24f;
        float intensity = flash ? 1.45f * fade : alpha * fade * (.055f + .49f * Math.min(1f, t*3.5f));
        if (intensity < .005f) return flash;
        // Trail children start halfway through their lifetime. Keep their glow but
        // avoid generating a second full star on every trailing particle.
        int id = System.identityHashCode(particle);
        float star = !IrisAddonConfig.fireworkStarsEnabled() ? 0 : flash ? .85f : t >= .5f ? 0 : (id & 3) == 0 ? 1f : .26f;
        int slot = flash ? -1 : budget.select(id, intensity, t);
        if (!flash && slot < 0) return false;
        var light = IrisPointLightCollector.PointLight.firework(id, dx, dy, dz, radius,
                red, green, blue, intensity, star);
        if (flash) flashes.add(light);
        else if (slot == sparks.size()) sparks.add(light);
        else sparks.set(slot, light);
        return !flash || IrisAddonConfig.fireworkHaloEnabled() || IrisAddonConfig.starburstEnabled();
    }

    static void submit() {
        if (flashes.isEmpty() && sparks.isEmpty()) return;
        IrisPointLightCollector.appendFireworks(flashes, sparks);
        clear();
    }
}
