package dev.mcoo.irisaddon.mixin.flyme;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.flymetothemcoo.adapter262.client.render.DeferredRenderBuffer;
import dev.flymetothemcoo.adapter262.client.render.bbmodel.*;
import dev.mcoo.irisaddon.FlyMeLightBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value=BBModelRenderer.class, remap=false)
abstract class NozzleIrisMixin {
    @Inject(method="renderObject", at=@At("HEAD"), require=0)
    private static void mcoo$beginObject(BBModel model, BBObject object, PoseStack pose,
                                         DeferredRenderBuffer buffer, int light, float alpha,
                                         LodSelection lod, ModelPartContext ctx,
                                         ModelPartRenderHandler handler, PartTransform transform,
                                         float animTime, @Coerce Object highlight, boolean emissive,
                                         BBModelRenderer.ObjectRenderHook hook, BBAnimation anim,
                                         float partialTick, CallbackInfo ci) {
        FlyMeLightBridge.pushWheelObject(object != null ? object.name : null);
    }

    @Inject(method="renderObject", at=@At("RETURN"), require=0)
    private static void mcoo$endObject(BBModel model, BBObject object, PoseStack pose,
                                       DeferredRenderBuffer buffer, int light, float alpha,
                                       LodSelection lod, ModelPartContext ctx,
                                       ModelPartRenderHandler handler, PartTransform transform,
                                       float animTime, @Coerce Object highlight, boolean emissive,
                                       BBModelRenderer.ObjectRenderHook hook, BBAnimation anim,
                                       float partialTick, CallbackInfo ci) {
        FlyMeLightBridge.popWheelObject();
    }

    @Inject(method="renderFaces", at=@At("HEAD"), require=0)
    private static void mcoo$nozzle(BBFaceContainer faces, PoseStack pose, DeferredRenderBuffer buffer,
                                    int light, float alpha, ModelPartRenderHandler handler,
                                    @Coerce Object highlight, CallbackInfo ci) {
        FlyMeLightBridge.captureNozzle(faces, pose);
        FlyMeLightBridge.captureGroundWheel(faces, pose);
    }
}
