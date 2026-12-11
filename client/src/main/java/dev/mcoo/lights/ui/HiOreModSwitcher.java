package dev.mcoo.lights.ui;

import dev.hiore.adapter262.HiOreScreenRegistry;
import dev.hiore.components.LiteralText;
import dev.hiore.components.OreIcons;
import dev.mcoo.lights.McooLightsClient;

/**
 * 把 MLA 的**主界面**（L 键客户端渲染面板）注册进 HiOre 的跨模组切换器。
 *
 * <p>HiOre 26.52.57+ 提供 {@code HiOreScreenRegistry} 与 {@code HiOreHost#openModSwitcher(String)}：
 * 各模组注册自己的主界面，UI 左上角的汉堡按钮 / 全局键打开同一个左侧抽屉，抽屉按 priority 排序、
 * 当前项带强调条。这里只注册**全局面板**；右键探照灯的单灯交互面板不注册（灯光交互 UI 逻辑不变）。</p>
 *
 * <p>HiOre 是可选依赖：没装 / 版本不够时 {@link SearchlightUi#available()} 为 false，直接跳过；
 * 启动阶段的版本硬检查仍在 {@link SearchlightUi#checkRequirementOrCrash()}。</p>
 */
public final class HiOreModSwitcher {
    /** 注册 id（抽屉 currentId 与 {@link #register()} 必须一致）。 */
    public static final String SCREEN_ID = McooLightsClient.MOD_ID + ":panel";

    private HiOreModSwitcher() {
    }

    /** 客户端 init 调用一次；失败只记日志，不影响面板/渲染的其它功能。 */
    public static void register() {
        if (!SearchlightUi.available()) {
            return;
        }
        try {
            HiOreScreenRegistry.register(new HiOreScreenRegistry.Entry(
                    SCREEN_ID,
                    new LiteralText("Mcoo Lights"),
                    OreIcons.MENU,
                    null,
                    100,
                    SearchlightUi::available,
                    () -> ClientRenderPanelUi.open()
            ));
            McooLightsClient.LOGGER.info("HiOre 跨模组切换条目已注册：{}", SCREEN_ID);
        } catch (Throwable throwable) {
            McooLightsClient.LOGGER.warn("HiOre 跨模组切换条目注册失败（不影响其它功能）", throwable);
        }
    }
}
