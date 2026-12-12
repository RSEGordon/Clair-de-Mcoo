package dev.mcoo.irisaddon.ui;

import dev.hiore.components.IconKey;
import dev.hiore.components.IconRegistry;
import dev.hiore.components.IconSpec;

/**
 * 面板页签的 8×8 点阵图标（HiOre {@link IconRegistry}）。
 *
 * <p>HiOre 内置图标只有 CHECK / CHEVRON_DOWN / CLOSE / SEARCH / DOT / PLUS / MENU，
 * 没有光束/光晕/飞机/信息；这里登记四个本模组专用图标，仅在面板 init 时幂等登记一次。</p>
 */
final class IrisAddonPanelIcons {
    static final IconKey BEAM = IconKey.of("mcoo_light_iris_addon:beam");
    static final IconKey BLOOM = IconKey.of("mcoo_light_iris_addon:bloom");
    static final IconKey STARBURST = IconKey.of("mcoo_light_iris_addon:starburst");
    static final IconKey PLANE = IconKey.of("mcoo_light_iris_addon:plane");
    static final IconKey INFO = IconKey.of("mcoo_light_iris_addon:info");

    private static boolean registered;

    private IrisAddonPanelIcons() {
    }

    static void ensureRegistered() {
        if (registered) {
            return;
        }
        registered = true;
        IconRegistry.register(BEAM, IconSpec.ofStrings(
                "...##...",
                "..####..",
                ".######.",
                "..####..",
                "...##...",
                "...##...",
                "..####..",
                ".######."));
        IconRegistry.register(BLOOM, IconSpec.ofStrings(
                "...##...",
                "...##...",
                ".######.",
                "..####..",
                ".######.",
                "...##...",
                "...##...",
                "........"));
        IconRegistry.register(STARBURST, IconSpec.ofStrings(
                "...#....",
                "#..#..#.",
                ".#.#.#..",
                "..###...",
                "#######.",
                "..###...",
                ".#.#.#..",
                "#..#..#."));
        IconRegistry.register(PLANE, IconSpec.ofStrings(                "...#....",
                "..###...",
                ".#####..",
                "#######.",
                ".#####..",
                "...#....",
                "..#.#...",
                "........"));
        IconRegistry.register(INFO, IconSpec.ofStrings(
                "..####..",
                ".#....#.",
                "#..##..#",
                "#..##..#",
                "#......#",
                "#..##..#",
                ".#....#.",
                "..####.."));
    }
}
