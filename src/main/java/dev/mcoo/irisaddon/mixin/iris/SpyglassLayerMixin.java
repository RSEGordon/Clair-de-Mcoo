package dev.mcoo.irisaddon.mixin.iris;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.mcoo.irisaddon.SpyglassPoses;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.model.player.PlayerModel;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.layers.PlayerItemInHandLayer;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.Items;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PlayerItemInHandLayer.class)
abstract class SpyglassLayerMixin {
    @Unique private static final boolean clair$emf = FabricLoader.getInstance().isModLoaded("entity_model_features");

    @Inject(method = "renderItemHeldToEye", at = @At("HEAD"), cancellable = true)
    private void clair$spyglass(AvatarRenderState state, HumanoidArm side, PoseStack stack,
                                SubmitNodeCollector nodes, int light, CallbackInfo ci) {
        if (!clair$emf || !(side == HumanoidArm.LEFT ? state.leftHandItemStack : state.rightHandItemStack)
                .is(Items.SPYGLASS)) return;
        if (!(((PlayerItemInHandLayer<?, ?>) (Object) this).getParentModel() instanceof PlayerModel model)) return;
        Matrix4f pose = SpyglassPoses.resolve(model, state, side, nodes);
        if (pose == null) return;
        stack.pushPose();
        try {
            stack.mulPose(pose);
            state.heldOnHead.submit(stack, nodes, light, OverlayTexture.NO_OVERLAY, state.outlineColor);
        } finally {
            stack.popPose();
        }
        ci.cancel();
    }
}
