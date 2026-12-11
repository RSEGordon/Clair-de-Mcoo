package dev.mcoo.lights.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.mcoo.lights.client.SearchlightCone;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.DisplayRenderer;
import net.minecraft.client.renderer.entity.state.DisplayEntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 展示实体提交几何之后，追加探照灯的锥形光束（自定义三角形 + 半透明 color-only render type）。
 */
@Mixin(DisplayRenderer.class)
public abstract class DisplaySubmitMixin {
    @Inject(
            method = "submit(Lnet/minecraft/client/renderer/entity/state/DisplayEntityRenderState;"
                    + "Lcom/mojang/blaze3d/vertex/PoseStack;"
                    + "Lnet/minecraft/client/renderer/SubmitNodeCollector;"
                    + "Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At("TAIL"))
    private void mcoo$submitSearchlightBeam(DisplayEntityRenderState state, PoseStack poseStack,
                                            SubmitNodeCollector collector, CameraRenderState camera,
                                            CallbackInfo callback) {
        SearchlightCone.submit(state, poseStack, collector);
    }
}
