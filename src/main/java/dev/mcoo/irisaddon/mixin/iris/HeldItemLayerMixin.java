package dev.mcoo.irisaddon.mixin.iris;

import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.mcoo.irisaddon.HeldItemPoses;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.layers.ItemInHandLayer;
import net.minecraft.client.renderer.entity.state.ArmedEntityRenderState;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.ItemStack;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ItemInHandLayer.class)
abstract class HeldItemLayerMixin {
    @Inject(method = "submitArmWithItem", at = @At("HEAD"))
    private void clair$base(ArmedEntityRenderState state, ItemStackRenderState model, ItemStack item,
                            HumanoidArm arm, PoseStack pose, SubmitNodeCollector nodes, int light,
                            CallbackInfo ci, @Share("clairParent") LocalRef<Matrix4f> parent) {
        if (state instanceof AvatarRenderState && !model.isEmpty() && HeldItemPoses.visible(nodes)) {
            parent.set(new Matrix4f(pose.last().pose()));
        }
    }

    @Inject(method = "submitArmWithItem", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/item/ItemStackRenderState;submit(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;III)V"))
    private void clair$grip(ArmedEntityRenderState state, ItemStackRenderState model, ItemStack item,
                            HumanoidArm arm, PoseStack pose, SubmitNodeCollector nodes, int light,
                            CallbackInfo ci, @Share("clairParent") LocalRef<Matrix4f> parent) {
        if (parent.get() != null && state instanceof AvatarRenderState player) {
            HeldItemPoses.record(player, arm, model, parent.get(), pose.last().pose());
        }
    }
}
