package dev.mcoo.lights.mixin;

import dev.mcoo.lights.client.SearchlightCone;
import dev.mcoo.lights.client.iris.IrisBloomCollector;
import net.minecraft.client.renderer.entity.DisplayRenderer;
import net.minecraft.client.renderer.entity.state.BlockDisplayEntityRenderState;
import net.minecraft.client.renderer.entity.state.DisplayEntityRenderState;
import net.minecraft.world.entity.Display;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 展示实体提取渲染状态时：
 * <ul>
 *   <li>识别探照灯灯罩并记下光束参数（实体局部坐标）；</li>
 *   <li>对 Block Display 读取 {@code Display.RenderState.brightnessOverride()}，
 *       按连续亮度曲线把 Bloom 强度存进 renderState，供 submit 阶段使用。</li>
 * </ul>
 */
@Mixin(DisplayRenderer.class)
public abstract class DisplayRendererExtractMixin {
    @Inject(
            method = "extractRenderState(Lnet/minecraft/world/entity/Display;"
                    + "Lnet/minecraft/client/renderer/entity/state/DisplayEntityRenderState;F)V",
            at = @At("TAIL"))
    private void mcoo$extractSearchlightBeam(Display display, DisplayEntityRenderState state, float partialTick,
                                             CallbackInfo callback) {
        if (state instanceof SearchlightCone.BeamCarrier carrier) {
            carrier.mcoo$setBeamState(SearchlightCone.extract(display));
        }
        if (state instanceof BlockDisplayEntityRenderState
                && state instanceof IrisBloomCollector.BloomCarrier bloomCarrier) {
            bloomCarrier.mcoo$setBloomIntensity(IrisBloomCollector.computeIntensity(display));
        }
    }
}
