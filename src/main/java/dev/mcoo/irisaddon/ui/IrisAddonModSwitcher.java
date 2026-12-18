package dev.mcoo.irisaddon.ui;

import dev.hiore.adapter262.HiOreScreenRegistry;
import dev.hiore.components.LiteralText;
import dev.mcoo.irisaddon.McooLightIrisAddon;

/**
 * 把本模组的配置面板注册进 HiOre 的跨模组切换抽屉。
 *
 * <p><b>只有本类直接引用 {@code dev.hiore.*}</b>（除了同样反射加载的
 * {@link IrisAddonPanelScreen}）。HiOre 是 Java 25（class 69），本模组编译到 release 21；
 * 主类在 {@code HiOreBridge.available()} 为 true 时才通过反射调用 {@link #register()}，
 * 因此未安装 HiOre 的客户端永远不会加载本类，零 {@code NoClassDefFoundError}。</p>
 */
public final class IrisAddonModSwitcher {
    /** 抽屉 currentId 与 {@link #register()} 必须一致。 */
    public static final String SCREEN_ID = McooLightIrisAddon.MOD_ID + ":panel";
    /** 排在 Mcoo Lights（100）之后，保持 Mcoo 系列相邻。 */
    private static final int PRIORITY = 110;

    private static boolean registered;

    private IrisAddonModSwitcher() {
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
                    null,
                    PRIORITY,
                    HiOreBridge::available,
                    () -> IrisAddonPanelUi.open()));
            registered = true;
            McooLightIrisAddon.LOGGER.info("HiOre 跨模组切换条目已注册：{}（priority={}）", SCREEN_ID, PRIORITY);
        } catch (Throwable throwable) {
            McooLightIrisAddon.LOGGER.warn("HiOre 跨模组切换条目注册失败（不影响其它功能）", throwable);
        }
    }
}
