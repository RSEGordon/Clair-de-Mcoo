package dev.mcoo.irisaddon.mixin.flyme;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.mcoo.irisaddon.EntityModelShadowPass;
import dev.mcoo.irisaddon.IrisAddonConfig;
import dev.mcoo.irisaddon.IrisCompat;
import dev.mcoo.irisaddon.IrisStageHooks;
import dev.mcoo.irisaddon.UnderglowPass;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** FlyMe has already resolved model bounds, visibility, airborne fade and animated RGB here. */
@Pseudo
@Mixin(targets = "dev.flymetothemcoo.adapter262.client.render.VehicleUnderglowRenderer", remap = false)
public abstract class VehicleUnderglowIrisMixin {
    @Inject(method = "orb", at = @At("HEAD"), cancellable = true, require = 0)
    private static void clair$orb(VertexConsumer vertices, PoseStack.Pose pose, float x, float z,
                                  float radiusX, float radiusZ, int rgb, float strength, CallbackInfo ci) {
        clair$light(pose, x, 0, z, radiusX, radiusZ, rgb, strength, ci);
    }

    // 26.74.145 draws two longitudinal strips. This runs only when another
    // FlyMe API provider hasn't claimed the underglow, with the full chassis pose.
    @Inject(method = "strip", at = @At("HEAD"), cancellable = true, require = 0)
    private static void clair$strip(VertexConsumer vertices, PoseStack.Pose pose, float minX, float maxX,
                                    float minZ, float maxZ, float y, int rgb, float strength, CallbackInfo ci) {
        if (!IrisAddonConfig.flymeEnabled() || !IrisCompat.shadersActive()) return;
        if (EntityModelShadowPass.isExtractingShadow() || IrisCompat.shadowPass()) {
            ci.cancel();
        } else if (IrisStageHooks.isInWorldRender()
                && UnderglowPass.addStrip(pose.pose(), minX, maxX, minZ, maxZ, y, rgb, strength)) {
            ci.cancel();
        }
    }

    private static void clair$light(PoseStack.Pose pose, float x, float y, float z, float rx, float rz,
                                    int rgb, float strength, CallbackInfo ci) {
        if (!IrisAddonConfig.flymeEnabled() || !IrisCompat.shadersActive()) return;
        if (EntityModelShadowPass.isExtractingShadow() || IrisCompat.shadowPass()) {
            ci.cancel();
        } else if (IrisStageHooks.isInWorldRender()
                && UnderglowPass.add(pose.pose(), x, y, z, rx, rz, rgb, strength)) {
            ci.cancel();
        }
    }
}
