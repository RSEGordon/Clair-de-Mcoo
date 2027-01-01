package dev.mcoo.irisaddon.mixin.client;

import dev.hiore.components.platform.IInputEvent;
import dev.mcoo.irisaddon.ui.IrisAddonPanelScreen;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Invert the display projection before HiOre applies the scene offset and fit. */
@Pseudo
@Mixin(targets = "dev.hiore.adapter262.HiOreHost", remap = false)
abstract class HiOreInputMixin {
    // Once Done/Esc commits the settings, the outgoing screen is paint-only.
    @Inject(method = "dispatchInput", at = @At("HEAD"), cancellable = true, require = 0)
    private static void clair$closing(CallbackInfoReturnable<Boolean> result) {
        if (Minecraft.getInstance().gui.screen() instanceof IrisAddonPanelScreen panel && panel.exiting())
            result.setReturnValue(true);
    }

    @ModifyVariable(method = "dispatchInput", at = @At("HEAD"), argsOnly = true, ordinal = 0, require = 0)
    private static IInputEvent clair$mapPointer(IInputEvent event) {
        return Minecraft.getInstance().gui.screen() instanceof IrisAddonPanelScreen panel
                ? panel.adjustPointer(event) : event;
    }
}
