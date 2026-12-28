package dev.mcoo.irisaddon.mixin.iris;

import com.google.common.collect.ImmutableSet;
import dev.mcoo.irisaddon.IrisPipelineAccess;
import net.irisshaders.iris.pipeline.FinalPassRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Observe the exact flip snapshot used to build Iris's final read framebuffer.
 * No hook on this Iris version means no snapshot and ordinary post-final lighting. */
@Mixin(FinalPassRenderer.class)
abstract class FinalPassInputMixin implements IrisPipelineAccess.FinalInput {
    @Unique private Boolean mcooIris$finalAlt;

    @ModifyArg(method = "<init>", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/targets/RenderTargets;createGbufferFramebuffer(Lcom/google/common/collect/ImmutableSet;[I)Lnet/irisshaders/iris/gl/framebuffer/GlFramebuffer;"),
            index = 0, require = 0)
    private ImmutableSet<Integer> mcooIris$readFinalSide(ImmutableSet<Integer> flipped) {
        mcooIris$finalAlt = flipped.contains(0);
        return flipped;
    }

    @Override
    public Boolean mcooIris$finalColorAlt() {
        return mcooIris$finalAlt;
    }
}
