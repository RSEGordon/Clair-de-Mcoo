package dev.mcoo.irisaddon.mixin.flyme;

import dev.mcoo.irisaddon.FlyMeLightBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** FlyMe 26.62 submits the stock ship plume independently of submitExhaust's return value. */
@Pseudo
@Mixin(targets = "dev.flymetothemcoo.adapter262.client.render.ShipPlumeRenderer", remap = false)
abstract class ShipPlumeIrisMixin {
    @Inject(method = "submit", at = @At("HEAD"), cancellable = true, require = 0)
    private static void mcoo$skipReplacedPlume(CallbackInfo ci) {
        if (FlyMeLightBridge.ownsShipExhaust()) ci.cancel();
    }
}
