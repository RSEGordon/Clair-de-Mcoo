package dev.mcoo.irisaddon.mixin.iris;

import dev.mcoo.irisaddon.FireworkLights;
import net.minecraft.client.particle.SingleQuadParticle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** AsyncParticles' GPU queue bypasses SingleQuadParticle.extract. Opt out per
 * particle, not via its per-class cache, so toggles and shader reloads work. */
@Pseudo
@Mixin(targets="fun.qu_an.minecraft.asyncparticles.client.core.particle.gpu_acceleration.GpuParticleBehavior", remap=false)
abstract class AsyncFireworkMixin {
    @Inject(method="canRenderFast(Lnet/minecraft/client/particle/SingleQuadParticle;)Z",
            at=@At("HEAD"), cancellable=true, require=0)
    private void clair$extractFireworks(SingleQuadParticle particle, CallbackInfoReturnable<Boolean> result) {
        if (particle instanceof FireworkLights.Emitter && FireworkLights.active()) result.setReturnValue(false);
    }
}
