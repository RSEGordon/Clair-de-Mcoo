package dev.mcoo.irisaddon.mixin.flyme;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.mcoo.irisaddon.IrisAddonConfig;
import dev.mcoo.irisaddon.IrisCompat;
import dev.mcoo.irisaddon.IrisWingtipTrailCollector;
import net.minecraft.client.renderer.texture.OverlayTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 挂钩 {@code flymetothemcoo} 的 {@code WingWakeRenderer}：
 * <ol>
 *   <li>在 Iris 光影下，当阴影 Pass 或本模组 GPU 尾迹云已接管时直接跳过原生 {@code WingWakeRenderer#submit}，
 *       避免关闭再开启尾迹云瞬间残留轨迹点触发崩溃或重影；</li>
 *   <li>当用户在光影下主动关闭本模组尾迹云、回退到 {@code flymetothemcoo} 原生 {@code WingWakeRenderer} 时，
 *       在其 {@code vertex()} 末尾自动补齐 Iris 扩展顶点格式所需的 {@code Overlay} 与 {@code Normal}，
 *       根治 {@code BufferBuilder.endLastVertex(): Missing elements in vertex} 崩端。</li>
 * </ol>
 */
@Mixin(targets = "dev.flymetothemcoo.adapter262.client.render.WingWakeRenderer", remap = false)
public abstract class WingWakeIrisMixin {
    @Inject(method = "submit", at = @At("HEAD"), cancellable = true, require = 0)
    private static void mcooIris$suppressNativeWingWake(
            @Coerce Object wake,
            @Coerce Object state,
            PoseStack poseStack,
            @Coerce Object collector,
            @Coerce Object cameraPos,
            CallbackInfo ci) {
        if (!IrisCompat.shadersActive()) {
            return;
        }
        if (IrisCompat.shadowPass()) {
            ci.cancel();
            return;
        }
        if (IrisAddonConfig.flymeEnabled()
                && IrisAddonConfig.flymeTrailEnabled()
                && IrisWingtipTrailCollector.stageReady()) {
            ci.cancel();
        }
    }

    @Inject(method = "vertex", at = @At("RETURN"), require = 0)
    private static void mcooIris$completeVertexForIris(
            VertexConsumer consumer,
            PoseStack.Pose pose,
            @Coerce Object point,
            float side,
            boolean curl,
            CallbackInfo ci) {
        if (!IrisCompat.shadersActive() || consumer == null || pose == null) {
            return;
        }
        consumer.setOverlay(OverlayTexture.NO_OVERLAY);
        consumer.setNormal(pose, 0.0F, 1.0F, 0.0F);
    }
}
