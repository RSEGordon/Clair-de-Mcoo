package dev.mcoo.irisaddon.ui;

import dev.hiore.theme.ColorRole;
import dev.hiore.theme.OreTheme;
import dev.hiore.theme.OreTokens;

/**
 * 与 Mcoo Lights 面板保持同一视觉语言：HiOre DARK 主题，只把选中页签/主按钮的下唇
 * 改成淡金色，让 Mcoo 系列模组在跨模组抽屉与页签上有一致的暖色识别点。
 */
final class IrisAddonTheme {
    private static final int LIP_COLOR = 0xFFFFE08A;

    static final OreTheme DARK_GLOW = OreTokens.DARK.derive()
            .override(ColorRole.ACCENT_LIP, LIP_COLOR)
            .override(ColorRole.TEXT_SECONDARY, 0xFFE4E7EB)
            .override(ColorRole.TEXT_MUTED, 0xFFCDD2D8)
            .build();

    private IrisAddonTheme() {
    }
}
