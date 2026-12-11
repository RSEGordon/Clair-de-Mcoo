package dev.mcoo.lights.ui;

import dev.hiore.theme.ColorRole;
import dev.hiore.theme.OreTheme;
import dev.hiore.theme.OreTokens;

/**
 * 模组面板主题：HiOre 的 DARK 主题 + 把 accent 下唇（{@link ColorRole#ACCENT_LIP}）改成淡黄色，
 * 替代默认深绿。
 *
 * <p>HiOre 的 {@code OreSegmentedControl} 选中段下方那条 2px 条用的是 {@code ACCENT_LIP}；
 * PRIMARY 按钮（"完成"）的下唇也用同一个角色，所以会一起变成淡黄——看起来像按钮底边的
 * 一点点高光，整体仍是绿色按钮。</p>
 *
 * <p>只改这一种颜色，不碰文字/表面/绿色主色（{@link ColorRole#ACCENT_DEFAULT} 等）。要再调
 * 只改 {@link #LIP_COLOR} 即可；这是纯客户端视觉，不影响任何交互。</p>
 */
final class PanelTheme {
    /** 淡黄（ARGB，不透明）：在深灰选中块上有一点“光感”，又不会抢主色。 */
    static final int LIP_COLOR = 0xFFFFE08A;
    /** 两个面板共用的主题实例（HiOre 的 OreTheme 不可变，可安全共享）。 */
    static final OreTheme DARK_GLOW = OreTokens.DARK.derive()
            .override(ColorRole.ACCENT_LIP, LIP_COLOR)
            .build();

    private PanelTheme() {
    }
}
