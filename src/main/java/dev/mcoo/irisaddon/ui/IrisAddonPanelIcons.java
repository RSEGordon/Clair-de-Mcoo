package dev.mcoo.irisaddon.ui;

import dev.hiore.components.IconKey;
import dev.hiore.components.IconRegistry;
import dev.hiore.components.IconSpec;

/**
 * HiOre 抽屉和面板共用的 8×8 点阵图标。抽屉可在面板打开前显示。
 */
final class IrisAddonPanelIcons {
    static final IconKey ADVANCED = IconKey.of("mcoo_light_iris_addon:advanced");
    static final IconKey GROUND = IconKey.of("mcoo_light_iris_addon:ground");
    static final IconKey RADIANCE = IconKey.of("mcoo_light_iris_addon:radiance");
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
        IconRegistry.register(ADVANCED, IconSpec.ofStrings(
                "..##....",
                "########",
                "..##....",
                "........",
                ".....##.",
                "########",
                ".....##.",
                "........"));
        IconRegistry.register(GROUND, IconSpec.ofStrings(
                "..####..",
                ".#....#.",
                ".#....#.",
                "########",
                "#.####.#",
                "########",
                ".##..##.",
                "........"));
        IconRegistry.register(RADIANCE, IconSpec.ofStrings(
                "...##...",
                "#..##..#",
                ".#....#.",
                "...##...",
                "..####..",
                ".######.",
                "........",
                "########"));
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
        IconRegistry.register(PLANE, IconSpec.ofStrings(
                "...#....",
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
        registered = true;
    }
}
