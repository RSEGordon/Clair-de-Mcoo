package dev.mcoo.irisaddon.mixin.vector;

import dev.mcoo.irisaddon.vector.EditorLights;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets="ml.mypals.vectorthree.fb.camera.CameraPreview", remap=false)
abstract class MenuMixin {
    @Inject(method="renderMenuItem()V", at=@At("RETURN"))
    private static void clair$menu(CallbackInfo ci) { EditorLights.menu(); }
}
