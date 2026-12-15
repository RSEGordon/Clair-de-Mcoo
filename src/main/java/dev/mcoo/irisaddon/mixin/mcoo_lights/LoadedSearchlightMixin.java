package dev.mcoo.irisaddon.mixin.mcoo_lights;

import dev.mcoo.irisaddon.IrisAddonConfig;
import dev.mcoo.irisaddon.IrisCompat;
import dev.mcoo.irisaddon.VolumetricBeamCollector;
import dev.mcoo.lights.client.RenderSettings;
import dev.mcoo.lights.client.SearchlightCone;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** A loaded lamp can illuminate the view even if its mount and primary cone are off screen. */
@Mixin(EntityRenderer.class)
abstract class LoadedSearchlightMixin {
    @Inject(method = "shouldRender", at = @At("RETURN"), cancellable = true, require = 1)
    private void mcoo$keepLoadedLamp(Entity entity, Frustum frustum, double x, double y, double z,
                                     CallbackInfoReturnable<Boolean> result) {
        if (result.getReturnValueZ() || !(entity instanceof Display.BlockDisplay display)
                || !VolumetricBeamCollector.stageReady() || !IrisAddonConfig.beamEnabled()
                || !RenderSettings.isSearchlightEnabled() || !IrisCompat.shadersActive()
                || IrisCompat.shadowPass()) return;
        SearchlightCone.BeamState beam = SearchlightCone.extract(display);
        if (beam != null && beam.on()) result.setReturnValue(true);
    }
}
