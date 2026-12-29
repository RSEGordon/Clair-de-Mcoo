package dev.mcoo.irisaddon.ui;

import dev.hiore.adapter262.HiOreScreenRegistry;
import dev.hiore.components.LiteralText;
import dev.mcoo.irisaddon.McooLightIrisAddon;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;

/** Registers the optional HiOre drawer and the 2.0 catalog under one id. */
public final class IrisAddonModSwitcher {
    /** 抽屉 currentId 与 {@link #register()} 必须一致。 */
    public static final String SCREEN_ID = McooLightIrisAddon.MOD_ID;
    /** 排在 Mcoo Lights（100）之后，保持 Mcoo 系列相邻。 */
    private static final int PRIORITY = 110;

    private static boolean registered;

    private IrisAddonModSwitcher() {
    }

    /** HiOre 1.x only has the drawer. Resolve the optional 2.0 entry before laying out the rail. */
    static Runnable hubAction() {
        try {
            var open = Class.forName("dev.hiore.adapter262.HiOreModHubScreen").getMethod("open", Screen.class);
            return () -> {
                Screen parent = Minecraft.getInstance().level == null ? new TitleScreen() : null;
                try {
                    open.invoke(null, parent);
                } catch (ReflectiveOperationException | LinkageError failure) {
                    McooLightIrisAddon.LOGGER.warn("HiOre 模组中心打开失败", failure);
                }
            };
        } catch (ClassNotFoundException | NoSuchMethodException legacy) {
            return null;
        } catch (LinkageError failure) {
            McooLightIrisAddon.LOGGER.warn("HiOre 模组中心不可用，保留切换模组入口", failure);
            return null;
        }
    }

    /** 客户端 init 调用一次；失败只记日志，不影响面板/渲染的其它功能。 */
    public static void register() {
        if (registered || !HiOreBridge.available()) {
            return;
        }
        try {
            IrisAddonPanelIcons.ensureRegistered();
            HiOreScreenRegistry.register(new HiOreScreenRegistry.Entry(
                    SCREEN_ID,
                    new LiteralText("Clair de Mcoo"),
                    IrisAddonPanelIcons.RADIANCE,
                    SCREEN_ID + ":assets/clair_de_mcoo/icon.png",
                    PRIORITY,
                    HiOreBridge::available,
                    () -> IrisAddonPanelUi.open()));
            registered = true;
            try {
                Class.forName("dev.hiore.adapter262.HiOreModCatalog")
                        .getMethod("registerLauncher", String.class, Runnable.class)
                        .invoke(null, SCREEN_ID, (Runnable) IrisAddonPanelUi::open);
            } catch (ClassNotFoundException | NoSuchMethodException legacy) {
                // HiOre 1.x exposes the drawer only.
            } catch (ReflectiveOperationException | LinkageError failure) {
                McooLightIrisAddon.LOGGER.warn("HiOre 聚合页入口注册失败，保留抽屉入口", failure);
            }
            McooLightIrisAddon.LOGGER.info("HiOre 跨模组切换条目已注册：{}（priority={}）", SCREEN_ID, PRIORITY);
        } catch (Throwable throwable) {
            McooLightIrisAddon.LOGGER.warn("HiOre 跨模组切换条目注册失败（不影响其它功能）", throwable);
        }
    }
}
