package dev.mcoo.irisaddon.mixin.flyme;

import dev.flymetothemcoo.adapter262.client.state.ClientProxyStateRegistry;
import dev.mcoo.irisaddon.IrisAddonConfig;
import dev.mcoo.irisaddon.IrisCompat;
import dev.mcoo.irisaddon.IrisGroundEffectsCollector;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 挂钩 {@code flymetothemcoo 26.48+} 的 {@code VehicleGroundEffectsController}：
 * 当 Iris 光影与地面载具车轮特效开启时，抑制原版生硬的篝火烟雾粒子（{@code CAMPFIRE_COSY_SMOKE}）
 * 与零散方块碎粒，交由 {@link dev.mcoo.irisaddon.IrisGroundEffectsRenderer} 绘制真实的后轮喷射
 * 3D 体积烧胎浓烟、松散路面彩色扬尘与持久地面刹车印。
 *
 * <p>关闭光影或关闭开关时 100% 放行原版；兼容旧版不含该类的 {@code flymetothemcoo}。</p>
 */
@Mixin(targets = "dev.flymetothemcoo.adapter262.client.state.VehicleGroundEffectsController", remap = false)
public abstract class VehicleGroundEffectsIrisMixin {
    @Inject(method = "emitTireSmoke", at = @At("HEAD"), cancellable = true, require = 0)
    private static void mcooIris$suppressVanillaCampfireBurnoutSmoke(
            ClientLevel level, ClientProxyStateRegistry.ClientProxyState proxyState,
            CallbackInfo callbackInfo) {
        if (IrisCompat.shadersActive()
                && IrisAddonConfig.flymeEnabled()
                && IrisAddonConfig.flymeGroundEffectsEnabled()
                && IrisGroundEffectsCollector.stageReady()) {
            callbackInfo.cancel();
        }
    }

    @Inject(method = "emitRollingDust", at = @At("HEAD"), cancellable = true, require = 0)
    private static void mcooIris$suppressVanillaRollingDust(
            ClientLevel level, ClientProxyStateRegistry.ClientProxyState proxyState,
            CallbackInfo callbackInfo) {
        if (IrisCompat.shadersActive()
                && IrisAddonConfig.flymeEnabled()
                && IrisAddonConfig.flymeGroundEffectsEnabled()
                && IrisGroundEffectsCollector.stageReady()) {
            callbackInfo.cancel();
        }
    }
}
