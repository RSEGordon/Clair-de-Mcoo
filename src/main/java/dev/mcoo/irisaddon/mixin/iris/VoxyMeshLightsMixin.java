package dev.mcoo.irisaddon.mixin.iris;

import dev.mcoo.irisaddon.VoxyLights;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets="me.cortex.voxy.client.core.rendering.building.RenderDataFactory", remap=false)
abstract class VoxyMeshLightsMixin {
    @Inject(method="generateMesh", at=@At("RETURN"), require=0)
    private void clair$mesh(@Coerce Object section, CallbackInfoReturnable<?> cir) {
        VoxyLights.mesh(this,section);
    }
}
