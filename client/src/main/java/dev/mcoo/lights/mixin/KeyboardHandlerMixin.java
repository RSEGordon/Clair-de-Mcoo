package dev.mcoo.lights.mixin;

import dev.mcoo.lights.client.McooLightsKeys;
import dev.mcoo.lights.ui.ClientRenderPanelUi;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.lwjgl.glfw.GLFW;

/**
 * 按键 {@code L}（可改键）打开客户端渲染面板：在 {@link KeyboardHandler#keyPress} 的 HEAD 拦截。
 *
 * <p>为什么不在 tick 里 {@code KeyMapping.consumeClick()}：{@code L} 同时是原版「进度」的默认键，
 * {@code Gui.handleKeybinds()} 会在 tick 里先消费掉 {@code keyAdvancements}、打开进度界面，
 * 随后 {@code setScreen} 触发的 {@code KeyMapping.releaseAll()} 会把我们的 clickCount 清掉——
 * 结果就是只弹出「进度」。这里在按键进入游戏前截住：面板成功打开就取消整个按键事件
 * （原版进度这一下也不会触发），面板打不开（没装 HiOre）则放行，让 L 继续走原版逻辑。</p>
 *
 * <p>只在“没有界面且玩家存在”时拦截；改键后动态跟随（{@link McooLightsKeys#OPEN_RENDER_PANEL}），
 * 玩家把本模组的键改到别处后，L 会自动恢复成原版「进度」。</p>
 */
@Mixin(KeyboardHandler.class)
public abstract class KeyboardHandlerMixin {
    @Inject(
            method = "keyPress(JILnet/minecraft/client/input/KeyEvent;)V",
            at = @At("HEAD"),
            cancellable = true)
    private void mcoo$openRenderPanel(long window, int action, KeyEvent event, CallbackInfo callback) {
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
        if (!McooLightsKeys.OPEN_RENDER_PANEL.matches(event)) {
            return;
        }
        if (ClientRenderPanelUi.open()) {
            callback.cancel();
        }
    }
}
