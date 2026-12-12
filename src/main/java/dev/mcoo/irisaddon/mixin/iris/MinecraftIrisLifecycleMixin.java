package dev.mcoo.irisaddon.mixin.iris;

import dev.mcoo.irisaddon.IrisStageHooks;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 世界断开 / 卸载 / 客户端退出时释放 Iris 适配层的 GPU 资源。
 *
 * <p>MC 26.2 的 {@code Minecraft}（已用 {@code javap -p} 核实）里，“退出世界回主菜单”的
 * 精确方法是：</p>
 * <pre>
 *   public void disconnect(Screen, boolean)
 *   public void disconnect(Screen, boolean, boolean)
 *   public void clearClientLevel(Screen)      // disconnect 内部真正清场景的一步
 *   public void exitWorldAndClose()           // 标题界面“退出游戏”前先断开世界
 *   public void close()
 * </pre>
 * <p>这里同时挂 {@code disconnect}（两个重载）与 {@code exitWorldAndClose}，并保留原有的
 * {@code clearClientLevel} / {@code close}。全部 {@code require = 0}：MC 版本变动导致某个
 * 方法消失时只少一次清理，不会崩客户端。重复调用是幂等的（资源已释放时各 destroy() 直接返回）。</p>
 */
@Mixin(Minecraft.class)
public abstract class MinecraftIrisLifecycleMixin {
    @Inject(method = "disconnect(Lnet/minecraft/client/gui/screens/Screen;Z)V", at = @At("HEAD"), require = 0)
    private void mcooIris$onDisconnect2(Screen screen, boolean save, CallbackInfo callbackInfo) {
        IrisStageHooks.onWorldUnload();
    }

    @Inject(method = "disconnect(Lnet/minecraft/client/gui/screens/Screen;ZZ)V", at = @At("HEAD"), require = 0)
    private void mcooIris$onDisconnect3(Screen screen, boolean save, boolean stopServer,
                                        CallbackInfo callbackInfo) {
        IrisStageHooks.onWorldUnload();
    }

    @Inject(method = "clearClientLevel", at = @At("HEAD"), require = 0)
    private void mcooIris$onClearClientLevel(Screen screen, CallbackInfo callbackInfo) {
        IrisStageHooks.onWorldUnload();
    }

    @Inject(method = "exitWorldAndClose", at = @At("HEAD"), require = 0)
    private void mcooIris$onExitWorldAndClose(CallbackInfo callbackInfo) {
        IrisStageHooks.onClientShutdown();
    }

    @Inject(method = "close", at = @At("HEAD"), require = 0)
    private void mcooIris$onClose(CallbackInfo callbackInfo) {
        IrisStageHooks.onClientShutdown();
    }
}
