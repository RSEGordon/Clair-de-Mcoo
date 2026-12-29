package dev.mcoo.irisaddon.mixin.vector;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.mcoo.irisaddon.vector.PlayerShadowParts;
import java.util.List;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.player.PlayerModel;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Keep Vector3's pose evaluation, duplicate suppression and EMF cleanup around the visit. */
@Pseudo
@Mixin(targets = "ml.mypals.vectorthree.mc.light.EntityParts", remap = false)
abstract class EntityPartsMixin {
    @Shadow @Final private List<Matrix4f> parts;

    @Redirect(method = "submitModel", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/model/geom/ModelPart;visit(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/model/geom/ModelPart$Visitor;)V"))
    private void clair$visitSkin(ModelPart root, PoseStack poses, ModelPart.Visitor visitor,
                                 Model<?> model, Object state, PoseStack stack, RenderType type,
                                 int light, int overlay, int color, TextureAtlasSprite sprite,
                                 int outline, ModelFeatureRenderer.CrumblingOverlay crumbling) {
        if (sprite == null && model instanceof PlayerModel player && state instanceof AvatarRenderState avatar) {
            visitor = PlayerShadowParts.wrap(player, avatar, visitor, parts);
        }
        root.visit(poses, visitor);
    }
}
