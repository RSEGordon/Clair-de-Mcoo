package dev.mcoo.irisaddon.mixin.iris;

import dev.mcoo.irisaddon.FireworkLights;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.FireworkParticles;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = {"net.minecraft.client.particle.FireworkParticles$SparkParticle",
        "net.minecraft.client.particle.FireworkParticles$OverlayParticle"})
abstract class FireworkParticleMixin extends SingleQuadParticle implements FireworkLights.Emitter {
    private FireworkParticleMixin(ClientLevel level, double x, double y, double z, TextureAtlasSprite sprite) {
        super(level,x,y,z,sprite);
    }

    // Inject only after vanilla's twinkle gate. Each target calls a different superclass.
    @Inject(method="extract", cancellable=true, require=0, at={
            @At(value="INVOKE", target="Lnet/minecraft/client/particle/SimpleAnimatedParticle;extract(Lnet/minecraft/client/renderer/state/level/QuadParticleRenderState;Lnet/minecraft/client/Camera;F)V"),
            @At(value="INVOKE", target="Lnet/minecraft/client/particle/SingleQuadParticle;extract(Lnet/minecraft/client/renderer/state/level/QuadParticleRenderState;Lnet/minecraft/client/Camera;F)V")})
    private void clair$firework(QuadParticleRenderState state, Camera camera, float partial, CallbackInfo ci) {
        boolean flash = (Object)this instanceof FireworkParticles.OverlayParticle;
        if (FireworkLights.collect(this,camera,partial,age,lifetime,xo,yo,zo,x,y,z,rCol,gCol,bCol,alpha,flash)
                && flash) ci.cancel();
    }
}
