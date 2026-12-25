package dev.mcoo.irisaddon.mixin.vector;

import dev.mcoo.irisaddon.vector.EditorLights;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets="com.moulberry.flashback.editor.ui.ReplayUI", remap=false)
abstract class OverlayMixin {
    @Inject(method="drawOverlayInternal", at=@At(value="INVOKE", target="Lcom/moulberry/flashback/editor/ui/windows/TimelineWindow;render()V"))
    private static void clair$draw(CallbackInfo ci) { EditorLights.draw(); }
}
