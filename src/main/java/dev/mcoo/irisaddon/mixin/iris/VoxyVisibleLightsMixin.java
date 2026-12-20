package dev.mcoo.irisaddon.mixin.iris;

import dev.mcoo.irisaddon.VoxyLights;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets="me.cortex.voxy.client.core.VoxyRenderSystem", remap=false)
abstract class VoxyVisibleLightsMixin {
    @Inject(method="renderOpaque", at=@At("RETURN"), require=0)
    private void clair$visible(CallbackInfo ci) { VoxyLights.visible(this); }

    @Inject(method="shutdown", at=@At("HEAD"), require=0)
    private void clair$shutdown(CallbackInfo ci) { VoxyLights.shutdown(); }
}
