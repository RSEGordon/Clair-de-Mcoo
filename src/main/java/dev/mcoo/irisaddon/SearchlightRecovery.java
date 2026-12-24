package dev.mcoo.irisaddon;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

import dev.mcoo.lights.client.RenderSettings;
import dev.mcoo.lights.client.SearchlightCone;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Display;
import net.minecraft.world.phys.AABB;

/** Shared by the optional Lights mixin and off-screen recovery. */
public final class SearchlightRecovery {
    private static final MethodHandle MODEL_SCALE = optionalField("modelScale", float.class);
    private static final MethodHandle LASER = optionalField("laser", boolean.class);

    private SearchlightRecovery() {}

    private static MethodHandle optionalField(String name, Class<?> type) {
        try {
            return MethodHandles.publicLookup().findVirtual(SearchlightCone.BeamState.class,
                    name, MethodType.methodType(type));
        } catch (NoSuchMethodException | IllegalAccessException legacy) {
            // Older Lights builds predate multiple sizes or the laser flag.
            return null;
        }
    }

    public static void submit(SearchlightCone.BeamState state, double x, double y, double z) {
        var config = SearchlightCone.configFor(state.pos());
        if (config == null) return;
        if (LASER != null) {
            try {
                if ((boolean) LASER.invokeExact(state)) {
                    var origin = state.origin();
                    var dir = state.direction();
                    // LC reports the centre of the 1/16-block deep quartz aperture.
                    float front = .03125f;
                    VolumetricBeamCollector.addLaser(state.pos(), x + origin.x + front * dir.x,
                            y + origin.y + front * dir.y, z + origin.z + front * dir.z, dir,
                            config.range() - front, SearchlightGeometry.LASER_RADIUS,
                            1f, 1f, 1f, config.brightness() / 100f);
                    return;
                }
            } catch (Throwable error) {
                throw new IllegalStateException("Cannot submit Mcoo Lights laser", error);
            }
        }
        float scale = 1f;
        if (MODEL_SCALE != null) {
            try {
                scale = (float) MODEL_SCALE.invokeExact(state);
            } catch (Throwable error) {
                throw new IllegalStateException("Cannot read Mcoo Lights model scale", error);
            }
        }
        VolumetricBeamCollector.addSearchlight(state.pos(), x, y, z, state.origin(), state.direction(),
                config.range(), config.angleDeg(), config.brightness(), scale);
    }

    static void refresh(BlockPos pos) {
        var level = Minecraft.getInstance().level;
        if (level == null || !RenderSettings.isSearchlightEnabled() || !IrisCompat.shadersActive()) return;
        for (var lamp : level.getEntitiesOfClass(Display.BlockDisplay.class, new AABB(pos).inflate(.01))) {
            if (lamp.isRemoved() || !pos.equals(lamp.blockPosition())) continue;
            var state = SearchlightCone.extract(lamp);
            if (state == null || !state.on()) continue;
            var p = lamp.getPosition(BeamEntityOccluder.currentPartialTick());
            submit(state, p.x, p.y, p.z);
        }
    }
}
