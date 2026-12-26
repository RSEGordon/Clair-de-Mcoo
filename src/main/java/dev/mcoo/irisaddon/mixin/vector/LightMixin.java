package dev.mcoo.irisaddon.mixin.vector;

import dev.mcoo.irisaddon.EditorOptics;
import dev.mcoo.irisaddon.EditorRadiance;
import dev.mcoo.irisaddon.vector.EditorLights;
import java.util.List;
import ml.mypals.vectorthree.core.light.Light;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets="ml.mypals.vectorthree.mc.light.LightRenderer", remap=false)
abstract class LightMixin {
    @Shadow private static com.mojang.blaze3d.pipeline.RenderTarget surfaceTarget;
    @Shadow private static com.mojang.blaze3d.pipeline.RenderTarget volumeTarget;
    @Shadow static List<Light> activeLights() { throw new AssertionError(); }

    @Inject(method="<clinit>", at=@At("RETURN"))
    private static void clair$register(CallbackInfo ci) {
        EditorOptics.editorInstalled = true;
        EditorOptics.decoder = dev.mcoo.irisaddon.vector.EditorShaders::visibility;
        EditorOptics.source = () -> EditorLights.emitters(LightMixin::activeLights);
    }

    @Inject(method="render", at=@At("HEAD"), cancellable=true)
    private static void clair$prepare(CallbackInfo ci) {
        if (EditorOptics.delivered()) {
            // The beam pass has already filled both display and linear capture.
            EditorOptics.clear();
            EditorOptics.finishCapture();
            ci.cancel();
        } else {
            EditorLights.prepare(false);
        }
    }

    @Inject(method="render", at=@At("RETURN"))
    private static void clair$finish(CallbackInfo ci) {
        if (EditorRadiance.deferred()) {
            boolean fog = activeLights().stream().anyMatch(l -> l.volume() > 0);
            boolean ready = ml.mypals.vectorthree.mc.vfx.effects.DepthOfFieldEffect.hasCapturedDepth();
            EditorRadiance.deliver(ready ? surfaceTarget : null, fog ? volumeTarget : null);
        }
    }
}
