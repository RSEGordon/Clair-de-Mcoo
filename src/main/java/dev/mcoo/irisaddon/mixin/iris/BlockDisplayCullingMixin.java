package dev.mcoo.irisaddon.mixin.iris;

import dev.mcoo.irisaddon.BlockDisplayPerfCache;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 为默认 {@code noCulling=true}（未设 width/height）的静态 {@link Display.BlockDisplay} 补上保守视锥剔除，
 * 并在 Iris Shadow Pass 中跳过不产生可见阴影的微型自发光灯泡与远距微型灯座。
 */
@Mixin(EntityRenderer.class)
public abstract class BlockDisplayCullingMixin {
    @Inject(method = "shouldRender", at = @At("HEAD"), cancellable = true, require = 0)
    private void mcooIris$cullBlockDisplay(Entity entity, Frustum frustum, double x, double y, double z,
                                           CallbackInfoReturnable<Boolean> cir) {
        if (entity instanceof Display.BlockDisplay display
                && BlockDisplayPerfCache.shouldSkipRender(display, frustum, x, y, z)) {
            cir.setReturnValue(false);
        }
    }
}
