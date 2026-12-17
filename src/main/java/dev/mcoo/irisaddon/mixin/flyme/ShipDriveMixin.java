package dev.mcoo.irisaddon.mixin.flyme;

import dev.mcoo.irisaddon.FlyMeLightBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets="dev.flymetothemcoo.adapter262.client.input.VehicleInputSender$SampleSink", remap=false)
abstract class ShipDriveMixin {
    @Inject(method="setSpaceshipAxes(FFFFFF)V", at=@At("RETURN"), require=0)
    private void mcoo$drive(float lift, float yaw, float pitch, float roll, float drive, float slide, CallbackInfo ci) {
        FlyMeLightBridge.captureShipDrive(drive);
    }
}
