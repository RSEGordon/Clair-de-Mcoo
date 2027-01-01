package dev.mcoo.irisaddon.mixin.client;

import dev.hiore.components.platform.IInputSink;
import dev.mcoo.irisaddon.ui.IrisAddonPanelScreen;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Route both passive hover and active input through the owning screen's projection. */
@Pseudo
@Mixin(targets = "dev.hiore.adapter262.OreFabricScreenHost", remap = false)
abstract class HiOreInputMixin {
    // The bridge has converted Minecraft GUI units to HiOre units, but neither
    // the old HiOreHost nor the new SceneTickDriver has applied scene fit yet.
    @ModifyArg(method = "bindScreenEvents", index = 1, require = 0, at = @At(value = "INVOKE",
            target = "Ldev/hiore/adapter262/Fabric26InputBridge;<init>(Lnet/minecraft/client/gui/screens/Screen;Ldev/hiore/components/platform/IInputSink;I)V"))
    private IInputSink clair$route(Screen screen, IInputSink sink, int preferredGuiScale) {
        if (!(screen instanceof IrisAddonPanelScreen panel) || !(sink instanceof IInputSink.Routing route))
            return sink;
        // Once Done/Esc commits the settings, the outgoing screen is paint-only.
        return (IInputSink.Routing) event -> panel.exiting() || route.dispatch(panel.adjustPointer(event));
    }
}
