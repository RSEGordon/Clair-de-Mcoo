package dev.mcoo.irisaddon.mixin.client;

import dev.mcoo.irisaddon.ui.IrisAddonModSwitcher;
import net.fabricmc.loader.api.FabricLoader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArgs;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

/** HiOre 26.70.90 uses the registry id as detail for optional dependencies
 * and drops the icon when converting a catalog item to a hub card. */
@Pseudo
@Mixin(targets = "dev.hiore.adapter262.HiOreModHubScreen", remap = false)
abstract class HiOreHubMixin {
    @ModifyArgs(method = "lambda$init$1", require = 0, at = @At(value = "INVOKE",
            target = "Ldev/hiore/components/scene/ToolHubScene$Tool;<init>(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ldev/hiore/components/IconKey;ZLjava/lang/Runnable;Ljava/lang/Runnable;)V"))
    private void clair$decorateCard(Args args) {
        String id = args.get(0);
        var icon = IrisAddonModSwitcher.hubIcon(id);
        if (icon == null) return;
        if (id.equals(args.get(2))) {
            FabricLoader.getInstance().getModContainer(id).ifPresent(mod ->
                    args.set(2, mod.getMetadata().getDescription()));
        }
        if (args.get(3) == null) args.set(3, icon);
    }
}
