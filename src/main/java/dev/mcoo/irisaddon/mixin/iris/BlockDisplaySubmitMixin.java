package dev.mcoo.irisaddon.mixin.iris;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.mcoo.irisaddon.IrisBloomCollector;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.DisplayRenderer;
import net.minecraft.client.renderer.entity.state.BlockDisplayEntityRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 在 Block Display 真正提交方块模型之前，把本帧的 Bloom 候选几何登记下来。
 *
 * <p>注入点选在 {@code BlockDisplayRenderer#submitInner} HEAD，而不是
 * {@code DisplayRenderer#submit} TAIL：</p>
 * <ul>
 *   <li>{@code submitInner} 的 {@link PoseStack} 已经包含实体位置、朝向、Display transformation，
 *       但还没有乘 {@code BlockModelRenderState.transformation}（原版在
 *       {@code BlockModelRenderState#submitModel} 里才乘）；</li>
 *   <li>此时 {@code state.blockModel} 已由 extract 阶段填好真实 {@code modelParts} / FRAPI mesh；</li>
 *   <li>{@code DisplayRenderer#submit} TAIL 已经 popPose，拿不到正确矩阵。</li>
 * </ul>
 *
 * <p>本 Mixin 只读状态，不取消、不修改原版提交；原 Block Display 的颜色/材质/亮度 100% 不变。</p>
 */
@Mixin(DisplayRenderer.BlockDisplayRenderer.class)
public abstract class BlockDisplaySubmitMixin {
    @Inject(
            method = "submitInner(Lnet/minecraft/client/renderer/entity/state/BlockDisplayEntityRenderState;"
                    + "Lcom/mojang/blaze3d/vertex/PoseStack;"
                    + "Lnet/minecraft/client/renderer/SubmitNodeCollector;IF)V",
            at = @At("HEAD"),
            require = 0
    )
    private void mcooIris$collectBloom(BlockDisplayEntityRenderState state, PoseStack poseStack,
                                       SubmitNodeCollector collector, int lightCoords, float partialTick,
                                       CallbackInfo callback) {
        float intensity = 0.0F;
        if (state instanceof IrisBloomCollector.BloomCarrier carrier) {
            intensity = carrier.mcooIris$bloomIntensity();
        }
        IrisBloomCollector.collect(state, poseStack, intensity);
    }
}
