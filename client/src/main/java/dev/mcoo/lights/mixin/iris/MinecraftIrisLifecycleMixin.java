package dev.mcoo.lights.mixin.iris;

import dev.mcoo.lights.client.iris.IrisStageHooks;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 世界卸载 / 客户端退出时释放 Iris 适配层的 GPU 资源。
 *
 * <p>这个 Mixin 同样放在独立的 Iris 配置里：Iris 缺席时它根本不会应用，也就不存在
 * “没有 Iris 却去加载 Iris 资源释放代码”的问题。</p>
 */
@Mixin(Minecraft.class)
public abstract class MinecraftIrisLifecycleMixin {
    @Inject(method = "clearClientLevel", at = @At("HEAD"), require = 0)
    private void mcoo$onClearClientLevel(Screen screen, CallbackInfo callbackInfo) {
        IrisStageHooks.onWorldUnload();
    }

    @Inject(method = "close", at = @At("HEAD"), require = 0)
    private void mcoo$onClose(CallbackInfo callbackInfo) {
        IrisStageHooks.onClientShutdown();
    }
}
