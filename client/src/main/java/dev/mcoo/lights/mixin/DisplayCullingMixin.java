package dev.mcoo.lights.mixin;

import dev.mcoo.lights.client.SearchlightCone;
import net.minecraft.client.renderer.entity.DisplayRenderer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 探照灯的锥形光束有 30 格长，但灯罩实体的包围盒只有 0.3 格：
 * 灯一离开视锥（哪怕是灯在身后、光在前方），实体就被剔除，光也跟着消失。
 *
 * <p>把灯罩的剔除包围盒扩成"整条光束的包围盒"，这样只要光束可能出现在画面里，
 * 实体就不会被剔除，{@code submit} 才会执行；代价只是这盏灯多渲染几次。</p>
 */
@Mixin(DisplayRenderer.class)
public abstract class DisplayCullingMixin {
    @Inject(
            method = "getBoundingBoxForCulling(Lnet/minecraft/world/entity/Display;)"
                    + "Lnet/minecraft/world/phys/AABB;",
            at = @At("HEAD"),
            cancellable = true)
    private void mcoo$searchlightCullingBox(Display display, CallbackInfoReturnable<AABB> callback) {
        AABB box = SearchlightCone.cullingBox(display);
        if (box != null) {
            callback.setReturnValue(box);
        }
    }
}
