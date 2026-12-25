package dev.mcoo.irisaddon.mixin.vector;

import dev.mcoo.irisaddon.EditorOptics;
import dev.mcoo.irisaddon.vector.EditorLights;
import java.util.List;
import ml.mypals.vectorthree.core.light.Light;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.*;

@Mixin(targets="ml.mypals.vectorthree.mc.light.LightRenderer", remap=false)
abstract class LightMixin {
    @Shadow private static com.mojang.blaze3d.pipeline.RenderTarget surfaceTarget;
    @Shadow private static com.mojang.blaze3d.pipeline.RenderTarget volumeTarget;
    @Shadow static List<Light> activeLights() { throw new AssertionError(); }

    @Shadow private static Light shown(Light light) { throw new AssertionError(); }

    @Inject(method="render", at=@At("HEAD"), cancellable=true)
    private static void clair$prepare(CallbackInfo ci) {
        if (EditorLights.skipDuplicate()) { ci.cancel(); return; }
        EditorLights.prepare();
    }

    @Inject(method="render", at=@At("RETURN"))
    private static void clair$finish(CallbackInfo ci) {
        EditorOptics.clear();
        if (EditorLights.capturing()) {
            boolean fog = activeLights().stream().anyMatch(l -> l.volume() > 0);
            dev.mcoo.irisaddon.EditorRadiance.add(surfaceTarget, fog ? volumeTarget : null);
        }
    }

    @Redirect(method="render", at=@At(value="INVOKE",
            target="Lml/mypals/vectorthree/mc/light/LightRenderer;shown(Lml/mypals/vectorthree/core/light/Light;)Lml/mypals/vectorthree/core/light/Light;"))
    private static Light clair$select(Light light) {
        Light transformed = shown(light);
        EditorLights.select(transformed);
        return transformed;
    }

    @ModifyArg(method="render", at=@At(value="INVOKE", ordinal=18,
            target="Lcom/mojang/blaze3d/buffers/Std140Builder;putVec4(FFFF)Lcom/mojang/blaze3d/buffers/Std140Builder;"), index=3)
    private static float clair$medium(float unused) { return EditorLights.clipTransmission(); }

    @Inject(method="<clinit>", at=@At("RETURN"))
    private static void clair$register(CallbackInfo ci) {
        EditorOptics.capture = EditorLights::capture;
        EditorOptics.source = () -> EditorLights.emitters(LightMixin::activeLights);
    }

    @Inject(method="shown", at=@At("RETURN"), cancellable=true)
    private static void clair$soften(Light original, CallbackInfoReturnable<Light> cir) {
        Light light = cir.getReturnValue();
        if (light != null) cir.setReturnValue(EditorLights.adjust(light));
    }

    // WorldX.w and WorldY.w are unused padding in Vector3's LightSettings block.
    @ModifyArg(method="render", at=@At(value="INVOKE", ordinal=16,
            target="Lcom/mojang/blaze3d/buffers/Std140Builder;putVec4(FFFF)Lcom/mojang/blaze3d/buffers/Std140Builder;"), index=3)
    private static float clair$samples(float unused) { return EditorLights.samples(); }

    @ModifyArg(method="render", at=@At(value="INVOKE", ordinal=17,
            target="Lcom/mojang/blaze3d/buffers/Std140Builder;putVec4(FFFF)Lcom/mojang/blaze3d/buffers/Std140Builder;"), index=3)
    private static float clair$spread(float unused) { return EditorLights.spread(); }
}
