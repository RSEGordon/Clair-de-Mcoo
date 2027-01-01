package dev.mcoo.irisaddon.ui;

import dev.mcoo.irisaddon.McooLightIrisAddon;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

/**
 * 配置面板入口：反射实例化 {@link IrisAddonPanelScreen}，避免未安装 HiOre 时加载
 * 任何直接引用 {@code dev.hiore.*} 的类。
 */
public final class IrisAddonPanelUi {
    private static boolean unavailableLogged;

    private IrisAddonPanelUi() {
    }

    /** 打开面板；HiOre 不可用或创建失败时返回 false（按键事件会继续放行）。 */
    public static boolean open() {
        return open(McooLightIrisAddon.MOD_ID);
    }

    static boolean open(String screenId) {
        if (!HiOreBridge.available()) {
            if (!unavailableLogged) {
                unavailableLogged = true;
                McooLightIrisAddon.LOGGER.info(
                        "配置面板需要 HiOre >= {}，本次已跳过（渲染功能不受影响）",
                        HiOreBridge.minimumVersionText());
            }
            return false;
        }
        try {
            Class<?> type = Class.forName("dev.mcoo.irisaddon.ui.IrisAddonPanelScreen");
            Object screen = type.getConstructor(String.class).newInstance(screenId);
            // setScreenAndShow forces renderFrame(false) with no world behind the glass.
            // Present the panel with the next regular world frame instead.
            Minecraft.getInstance().gui.setScreen((Screen) screen);
            return true;
        } catch (Throwable throwable) {
            McooLightIrisAddon.LOGGER.error("Clair de Mcoo 面板打开失败（HiOre）", throwable);
            return false;
        }
    }
}
