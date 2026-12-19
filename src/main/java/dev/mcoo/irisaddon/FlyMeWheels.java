package dev.mcoo.irisaddon;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;
import java.util.Optional;

/** Optional FlyMe 1.9 adapter. Scratch data is consumed synchronously on the render thread. */
final class FlyMeWheels {
    static final int LIMIT = 16;
    private static final String API = "dev.flymetothemcoo.api.";
    private static final FlyMeWheels INSTANCE = resolve();

    static final class Contact {
        boolean grounded, spinning;
        double x, y, z;
        float halfWidth, slip;
    }

    final Contact[] contacts = new Contact[LIMIT];
    long tick;
    int mask;
    private final MethodHandle query, entity, physicsTick, wheels, index, grounded, driven,
            x, y, z, width, ratio, angle, power;
    private boolean reported;

    private static FlyMeWheels resolve() {
        try {
            return new FlyMeWheels();
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            return null;
        }
    }

    private static MethodHandle getter(Class<?> type, String name, Class<?> result) throws ReflectiveOperationException {
        return MethodHandles.publicLookup().findVirtual(type, name, MethodType.methodType(result))
                .asType(MethodType.methodType(result, Object.class));
    }

    private FlyMeWheels() throws ReflectiveOperationException {
        Class<?> frame = Class.forName(API + "GroundWheelTelemetry");
        Class<?> wheel = Class.forName(API + "WheelTelemetry");
        query = MethodHandles.publicLookup().findStatic(Class.forName(API + "FlyMeApi"), "getGroundWheelTelemetry",
                MethodType.methodType(Optional.class, int.class, float.class));
        entity = getter(frame, "entityId", int.class);
        physicsTick = getter(frame, "physicsTick", long.class);
        wheels = getter(frame, "wheels", List.class);
        index = getter(wheel, "wheelIndex", int.class);
        grounded = getter(wheel, "grounded", boolean.class);
        driven = getter(wheel, "driven", boolean.class);
        x = getter(wheel, "contactX", double.class);
        y = getter(wheel, "contactY", double.class);
        z = getter(wheel, "contactZ", double.class);
        width = getter(wheel, "wheelWidth", float.class);
        ratio = getter(wheel, "slipRatio", float.class);
        angle = getter(wheel, "slipAngleDeg", float.class);
        power = getter(wheel, "slipPower", float.class);
        for (int i = 0; i < LIMIT; i++) contacts[i] = new Contact();
    }

    static boolean available() { return INSTANCE != null; }

    static FlyMeWheels read(int id, float partialTick) {
        if (INSTANCE == null) return null;
        try {
            return INSTANCE.sample(id, partialTick) ? INSTANCE : null;
        } catch (Throwable error) {
            if (error instanceof VirtualMachineError fatal) throw fatal;
            if (!INSTANCE.reported) {
                INSTANCE.reported = true;
                System.getLogger("Clair de Mcoo").log(System.Logger.Level.WARNING, "FlyMe wheel query failed", error);
            }
            return null;
        }
    }

    private boolean sample(int id, float partialTick) throws Throwable {
        Optional<?> result = (Optional<?>) query.invokeExact(id, partialTick);
        Object frame = result.orElse(null);
        if (frame == null || (int) entity.invokeExact(frame) != id) return false;
        tick = (long) physicsTick.invokeExact(frame);
        List<?> list = (List<?>) wheels.invokeExact(frame);
        if (list.isEmpty() || list.size() > LIMIT) return false;
        mask = 0;
        for (int i = 0; i < list.size(); i++) {
            Object wheel = list.get(i);
            int slot = (int) index.invokeExact(wheel);
            if (slot < 0 || slot >= LIMIT || (mask & (1 << slot)) != 0) return false;
            mask |= 1 << slot;
            Contact c = contacts[slot];
            c.grounded = (boolean) grounded.invokeExact(wheel);
            c.slip = 0;
            c.spinning = false;
            if (!c.grounded) continue;
            c.x = (double) x.invokeExact(wheel);
            c.y = (double) y.invokeExact(wheel);
            c.z = (double) z.invokeExact(wheel);
            float breadth = (float) width.invokeExact(wheel);
            if (!Double.isFinite(c.x) || !Double.isFinite(c.y) || !Double.isFinite(c.z) || !Float.isFinite(breadth)) return false;
            c.halfWidth = .5f * Math.clamp(breadth, .05f, 2f);
            float longitudinal = (float) ratio.invokeExact(wheel);
            c.slip = intensity(longitudinal, (float) angle.invokeExact(wheel), (float) power.invokeExact(wheel));
            c.spinning = c.slip > 0 && longitudinal >= .05f && (boolean) driven.invokeExact(wheel);
        }
        return true;
    }

    static float intensity(float ratio, float angle, float watts) {
        if (!(watts > 0) || !Float.isFinite(watts) || !Float.isFinite(ratio) || !Float.isFinite(angle)
                || (Math.abs(ratio) < .05f && Math.abs(angle) < 6f)) return 0;
        return watts / (watts + 10000f);
    }
}
