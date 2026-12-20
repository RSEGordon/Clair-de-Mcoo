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
    private static final int MAX_SPARKS = 768;
    private static final ArrayList<IrisPointLightCollector.PointLight> lights = new ArrayList<>();

    private FireworkLights() {}

    public static void clear() { lights.clear(); }

    public static boolean collect(Object particle, Camera camera, float partial, int age, int lifetime,
                                  double xo, double yo, double zo, double x, double y, double z,
                                  float red, float green, float blue, float alpha, boolean flash) {
        if (!active() || IrisCompat.shadowPass()
                || lights.size() >= (flash ? MAX_SPARKS + 16 : MAX_SPARKS)) return false;
        var eye = camera.position();
        float dx = (float)(Mth.lerp(partial, xo, x) - eye.x);
        float dy = (float)(Mth.lerp(partial, yo, y) - eye.y);
        float dz = (float)(Mth.lerp(partial, zo, z) - eye.z);
        float t = Math.clamp((age + partial) / Math.max(1, lifetime), 0f, 1f);
        float fade = (1-t)*(1-t)*(1+2*t);
        float radius = flash ? 4f + 5f*t : .24f;
        float intensity = flash ? 1.45f * fade : alpha * fade * (.055f + .49f * Math.min(1f, t*3.5f));
        if (intensity < .005f) return flash;
        // Trail children start halfway through their lifetime. Keep their glow but
        // avoid generating a second full star on every trailing particle.
        int id = System.identityHashCode(particle);
        float star = !IrisAddonConfig.fireworkStarsEnabled() ? 0 : flash ? .85f : t >= .5f ? 0 : (id & 3) == 0 ? 1f : .26f;
        lights.add(new IrisPointLightCollector.PointLight(dx,dy,dz,0,0,1,radius,radius,
                red,green,blue,intensity,star,false,false,false,id,true));
        return !flash || IrisAddonConfig.fireworkHaloEnabled() || IrisAddonConfig.starburstEnabled();
    }

    static void submit() {
        for (var light : lights) IrisPointLightCollector.add(light);
        clear();
    }
}
