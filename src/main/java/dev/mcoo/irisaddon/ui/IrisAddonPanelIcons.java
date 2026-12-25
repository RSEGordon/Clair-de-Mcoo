package dev.mcoo.irisaddon.ui;

import dev.hiore.components.IconKey;
import dev.hiore.components.IconRegistry;
import dev.hiore.components.IconSpec;

/**
 * HiOre 抽屉和面板共用的 8×8 点阵图标。抽屉可在面板打开前显示。
 */
final class IrisAddonPanelIcons {
    static final IconKey ADVANCED = IconKey.of("clair_de_mcoo:advanced");
    static final IconKey GROUND = IconKey.of("clair_de_mcoo:ground");
    static final IconKey RADIANCE = IconKey.of("clair_de_mcoo:radiance");
    static final IconKey LASER = IconKey.of("clair_de_mcoo:laser");
    static final IconKey BEAM = IconKey.of("clair_de_mcoo:beam");
    static final IconKey BLOOM = IconKey.of("clair_de_mcoo:bloom");
    static final IconKey STARBURST = IconKey.of("clair_de_mcoo:starburst");
    static final IconKey PLANE = IconKey.of("clair_de_mcoo:plane");
    static final IconKey INFO = IconKey.of("clair_de_mcoo:info");

    private static boolean registered;

    private IrisAddonPanelIcons() {
    }

    static void ensureRegistered() {
        if (registered) {
            return;
        }
        IconRegistry.register(LASER, IconSpec.ofStrings(
                ".....#..",
                "....###.",
                ".....#..",
                "....#...",
                ".#.#....",
                "..#.....",
                ".###....",
                "##......"));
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
