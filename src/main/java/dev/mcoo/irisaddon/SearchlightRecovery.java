package dev.mcoo.irisaddon;

import dev.mcoo.lights.client.RenderSettings;
import dev.mcoo.lights.client.SearchlightCone;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Display;
import net.minecraft.world.phys.AABB;

/** Loaded only after the optional searchlight integration has submitted actual lamps. */
final class SearchlightRecovery {
    static void refresh(BlockPos pos) {
        var level = Minecraft.getInstance().level;
        if (level == null || !RenderSettings.isSearchlightEnabled() || !IrisCompat.shadersActive()) return;
        for (var lamp : level.getEntitiesOfClass(Display.BlockDisplay.class, new AABB(pos).inflate(.01))) {
            if (lamp.isRemoved() || !pos.equals(lamp.blockPosition())) continue;
            var state = SearchlightCone.extract(lamp);
            if (state == null || !state.on()) continue;
            var config = SearchlightCone.configFor(pos);
            if (config == null) continue;
            var p = lamp.getPosition(BeamEntityOccluder.currentPartialTick());
            VolumetricBeamCollector.addSearchlight(pos, p.x, p.y, p.z, state.origin(),
                    state.direction(), config.range(), config.angleDeg(), config.brightness());
        }
    }
}
