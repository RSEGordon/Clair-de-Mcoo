package dev.mcoo.lights.ui;

import dev.hiore.components.IconKey;
import dev.hiore.components.IconRegistry;
import dev.hiore.components.IconSpec;

/**
 * 客户端渲染面板页签用的 8×8 点阵图标（HiOre {@link IconRegistry}）。
 *
 * <p>HiOre 内置只有 CHECK / CHEVRON_DOWN / CLOSE / SEARCH / DOT / PLUS / MENU，没有齿轮和
 * 信息图标；这里按 8×8 点阵注册两个自定义图标，页签行通过 {@code OreTabs.Tab.of(label, icon)}
 * 显示。只在面板 init 时登记一次。</p>
 */
public final class PanelIcons {
    /** 「设置」页签的齿轮图标。 */
    public static final IconKey GEAR = IconKey.of("mcoo_lights:gear");
    /** 「关于」页签的 info 图标。 */
    public static final IconKey INFO = IconKey.of("mcoo_lights:info");

    private static boolean registered;

    private PanelIcons() {
    }

    /** 幂等登记；面板 init 在构建页签前调用。 */
    public static void ensureRegistered() {
        if (registered) {
            return;
        }
        registered = true;
        IconRegistry.register(GEAR, IconSpec.ofStrings(
                "..####..",
                ".#######",
                "##.##.##",
                "##....##",
                "##....##",
                "##.##.##",
                ".#######",
                "..####.."));
        IconRegistry.register(INFO, IconSpec.ofStrings(
                "..####..",
                ".#....#.",
                "#..#...#",
                "#..##..#",
                "#..#...#",
                "#..#...#",
                ".#....#.",
                "..####.."));
    }
}
