package dev.mcoo.irisaddon.mixin.mcoo_lights;

import dev.mcoo.irisaddon.BlockDisplayPerfCache;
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
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** A loaded lamp can illuminate the view even if its mount and primary cone are off screen. */
@Mixin(EntityRenderer.class)
abstract class LoadedSearchlightMixin {
    @Unique private static final java.util.WeakHashMap<Display.BlockDisplay, Object[]>
            mcooIris$nonBeams = new java.util.WeakHashMap<>();

    @Inject(method = "shouldRender", at = @At("RETURN"), cancellable = true, require = 1)
    private void mcoo$keepLoadedLamp(Entity entity, Frustum frustum, double x, double y, double z,
                                     CallbackInfoReturnable<Boolean> result) {
        if (result.getReturnValueZ() || !(entity instanceof Display.BlockDisplay display)
                || !VolumetricBeamCollector.stageReady() || !IrisAddonConfig.beamEnabled()
                || !RenderSettings.isSearchlightEnabled() || !IrisCompat.shadersActive()
                || IrisCompat.shadowPass()) return;
        // Only cache negative results for the addon's off-screen recovery. Changes
        // to either the display transformation or block state must re-run detection.
        var state = display.renderState();
        if (state == null) return;
        if (display instanceof BlockDisplayPerfCache.Carrier perfCarrier) {
            if (perfCarrier.mcooIris$cullState() == state && !perfCarrier.mcooIris$searchlightScale()) return;
            var block = display.blockRenderState();
            if (block == null) return;
            if (perfCarrier.mcooIris$nonBeamState() == state
                    && perfCarrier.mcooIris$nonBeamBlock() == block.blockState()) return;
            SearchlightCone.BeamState beam = SearchlightCone.extract(display);
            if (beam == null) perfCarrier.mcooIris$setNonBeam(state, block.blockState());
            else perfCarrier.mcooIris$setNonBeam(null, null);
            if (beam != null && beam.on()) result.setReturnValue(true);
            return;
        }
        var block = display.blockRenderState();
        if (block == null) return;
        Object[] last = mcooIris$nonBeams.get(display);
        if (last != null && last[0] == state && last[1] == block.blockState()) return;
        SearchlightCone.BeamState beam = SearchlightCone.extract(display);
        if (beam == null) mcooIris$nonBeams.put(display, new Object[]{state, block.blockState()});
        else mcooIris$nonBeams.remove(display);
        if (beam != null && beam.on()) result.setReturnValue(true);
    }
}
