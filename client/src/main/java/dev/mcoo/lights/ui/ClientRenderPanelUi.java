package dev.mcoo.lights.ui;

import dev.mcoo.lights.McooLightsClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

/**
 * 客户端渲染面板入口：反射打开 {@link ClientRenderPanelScreen}。
 *
 * <p>按键 {@code L}（{@link dev.mcoo.lights.client.McooLightsKeys#OPEN_RENDER_PANEL}）在
 * {@code KeyboardHandler} 层被拦截后调到这里。
 * HiOre 是可选依赖（版本检查统一在 {@link SearchlightUi}）：**没装**就不弹面板、只记一次日志；
 * **装了但版本低于 26.52.57** 时启动阶段已由 {@code SearchlightUi.checkRequirementOrCrash()} 终止游戏。</p>
 *
 * <p>屏幕类只能反射实例化：HiOre 是 Java 25（class 69），本模组编译到 21，直接 {@code new}
 * 会在没装 HiOre 的客户端类加载阶段就炸。</p>
 */
public final class ClientRenderPanelUi {
    private static boolean unavailableLogged;

    private ClientRenderPanelUi() {
    }

    /** 尝试打开面板；HiOre 不可用/打开失败返回 false（调用方据此决定是否放行这个按键）。 */
    public static boolean open() {
        if (!SearchlightUi.available()) {
            if (!unavailableLogged) {
                unavailableLogged = true;
                McooLightsClient.LOGGER.info("客户端渲染面板需要 HiOre >= 26.52.57，本次已跳过（L 键不弹面板）");
            }
            return false;
        }
        Minecraft minecraft = Minecraft.getInstance();
        try {
            Class<?> type = Class.forName("dev.mcoo.lights.ui.ClientRenderPanelScreen");
            Object screen = type.getConstructor().newInstance();
            minecraft.setScreenAndShow((Screen) screen);
            return true;
        } catch (Throwable throwable) {
            McooLightsClient.LOGGER.error("客户端渲染面板打开失败（HiOre）", throwable);
            return false;
        }
    }
}
