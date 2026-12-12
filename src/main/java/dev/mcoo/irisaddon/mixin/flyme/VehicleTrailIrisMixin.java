package dev.mcoo.irisaddon.mixin.flyme;

import java.util.Map;

import dev.mcoo.irisaddon.IrisAddonConfig;
import dev.mcoo.irisaddon.IrisCompat;
import dev.mcoo.irisaddon.IrisWingtipTrailCollector;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 挂钩 {@code flymetothemcoo} 的 {@code VehicleTrailController#tick}：
 * 当 Iris 光影与本模组翼尖涡流丝带启用时，抑制原版 20Hz 离散 {@code FIREWORK} 烟花粒子，
 * 交由 {@link dev.mcoo.irisaddon.IrisWingtipTrailRenderer} 绘制连续 GPU 涡流丝带。
 *
 * <p>关闭光影或关闭「翼尖涡流拖尾」开关时完全不介入，原版烟花粒子 100% 原样保留；
 * {@code require = 0} 兼容不含 {@code VehicleTrailController} 的旧版 flymetothemcoo。</p>
 */
@Mixin(targets = "dev.flymetothemcoo.adapter262.client.state.VehicleTrailController", remap = false)
public abstract class VehicleTrailIrisMixin {
    @Inject(method = "tick", at = @At("HEAD"), cancellable = true, require = 0)
    private static void mcooIris$suppressVanillaFireworkTrail(Minecraft minecraft, Map<?, ?> states,
                                                              CallbackInfo callbackInfo) {
        if (IrisCompat.shadersActive()
                && IrisAddonConfig.flymeEnabled()
                && IrisAddonConfig.flymeTrailEnabled()
                && IrisWingtipTrailCollector.stageReady()) {
            callbackInfo.cancel();
        }
    }
}
