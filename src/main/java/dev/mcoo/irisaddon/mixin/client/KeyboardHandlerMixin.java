package dev.mcoo.irisaddon.mixin.client;

import dev.mcoo.irisaddon.ui.IrisAddonKeys;
import dev.mcoo.irisaddon.ui.IrisAddonPanelUi;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.lwjgl.glfw.GLFW;

/**
 * 可选的「打开 Mcoo Radiance 面板」快捷键（默认未绑定）。
 *
 * <p>在 {@link KeyboardHandler#keyPress} 的 HEAD 截获，只有真正打开面板成功才取消事件；
 * HiOre 不可用时放行，不影响玩家把该键绑到其它用途。玩家从任意 Mcoo 面板的左上角汉堡
 * 抽屉切换过来时不会经过这里。</p>
 */
@Mixin(KeyboardHandler.class)
public abstract class KeyboardHandlerMixin {
    @Inject(
            method = "keyPress(JILnet/minecraft/client/input/KeyEvent;)V",
            at = @At("HEAD"),
            cancellable = true)
    private void mcooIrisAddon$openPanel(long window, int action, KeyEvent event, CallbackInfo callback) {
        if (action != GLFW.GLFW_PRESS) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.player == null || minecraft.gui.screen() != null) {
            return;
        }
        if (window != minecraft.getWindow().handle()) {
            return;
        }
        if (!IrisAddonKeys.OPEN_PANEL.matches(event)) {
            return;
        }
        if (IrisAddonPanelUi.open()) {
            callback.cancel();
        }
    }
}
