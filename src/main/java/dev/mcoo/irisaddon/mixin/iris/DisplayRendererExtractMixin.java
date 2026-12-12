package dev.mcoo.irisaddon.mixin.iris;

import dev.mcoo.irisaddon.IrisBloomCollector;
import net.minecraft.client.renderer.entity.DisplayRenderer;
import net.minecraft.client.renderer.entity.state.BlockDisplayEntityRenderState;
import net.minecraft.client.renderer.entity.state.DisplayEntityRenderState;
import net.minecraft.world.entity.Display;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 展示实体提取渲染状态时，对 Block Display 读取 {@code Display.RenderState.brightnessOverride()}，
 * 按连续亮度曲线把 Bloom 强度存进 renderState，供 submit 阶段使用。
 *
 * <p>只读原版状态，不修改任何原对象；与官方模组自己的 {@code extractRenderState} TAIL 注入
 * （写 {@code mcoo$beamState}）互不干扰。</p>
 */
@Mixin(DisplayRenderer.class)
public abstract class DisplayRendererExtractMixin {
    @Inject(
            method = "extractRenderState(Lnet/minecraft/world/entity/Display;"
                    + "Lnet/minecraft/client/renderer/entity/state/DisplayEntityRenderState;F)V",
            at = @At("TAIL"),
            require = 0
    )
    private void mcooIris$extractBloomIntensity(Display display, DisplayEntityRenderState state,
                                                float partialTick, CallbackInfo callback) {
        if (state instanceof BlockDisplayEntityRenderState
                && state instanceof IrisBloomCollector.BloomCarrier bloomCarrier) {
            bloomCarrier.mcooIris$setBloomIntensity(IrisBloomCollector.computeIntensity(display));
            // Round 4: block map colour for the starburst hue (tint is applied per-quad later).
            bloomCarrier.mcooIris$setEmissiveColor(IrisBloomCollector.computeEmissiveColor(display));
        }
    }
}
