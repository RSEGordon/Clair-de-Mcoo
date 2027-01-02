package dev.mcoo.irisaddon.ui;

import dev.hiore.components.IconKey;
import dev.hiore.components.IconRegistry;
import dev.hiore.components.IconSpec;

/**
 * HiOre 2 SVG symbols. A single legacy fallback keeps older clients loadable.
 */
public final class IrisAddonPanelIcons {
    static final IconKey ADVANCED = IconKey.of("clair_de_mcoo:advanced");
    public static final IconKey RADIANCE = IconKey.of("clair_de_mcoo:radiance");
    static final IconKey HUB_LOGO = IconKey.of("clair_de_mcoo:hub_logo");
    private static final IconKey SILLAGE_LOGO = IconKey.of("clair_de_mcoo_sillage:brand");
    static final IconKey LASER = IconKey.of("clair_de_mcoo:laser");
    static final IconKey BEAM = IconKey.of("clair_de_mcoo:beam");
    static final IconKey BLOOM = IconKey.of("clair_de_mcoo:bloom");
    static final IconKey STARBURST = IconKey.of("clair_de_mcoo:starburst");
    static final IconKey INFO = IconKey.of("clair_de_mcoo:info");

    static final IconKey HUB = IconKey.of("clair_de_mcoo:hub");
    static final IconKey WINDOW_OPEN = IconKey.of("clair_de_mcoo:window_open");
    static final IconKey WINDOW_DOCK = IconKey.of("clair_de_mcoo:window_dock");
    static final IconKey WINDOW_CLOSE = IconKey.of("clair_de_mcoo:window_close");
    static final IconKey WINDOW_FOLD = IconKey.of("clair_de_mcoo:window_fold");
    static final IconKey WINDOW_RAIL = IconKey.of("clair_de_mcoo:window_rail");
    static final IconKey WINDOW_TOP = IconKey.of("clair_de_mcoo:window_top");
    private static boolean registered;

    private IrisAddonPanelIcons() {
    }

    private static void register(IconKey key, String name) {
        registerPath(key, "/assets/clair_de_mcoo/" + name + ".svg");
    }

    static IconKey extensionIcon(String id) {
        IconKey key = IconKey.of(id);
        if (!IconRegistry.isRegistered(key)) {
            String[] parts = id.split(":", 2);
            registerPath(key, "/assets/" + parts[0] + "/ui/" + parts[1] + ".svg");
        }
        return key;
    }

    static IconKey sillageLogo() {
        // Sillage 1.1.1+ registers its own cropped ui/brand.svg in the shared hub.
        if (!IconRegistry.isRegistered(SILLAGE_LOGO)) registerLogoBitmap(SILLAGE_LOGO);
        return SILLAGE_LOGO;
    }

    // Monochrome 16px samples of the two brand SVGs for HiOre 1.x and older Sillage builds.
    private static void registerLogoBitmap(IconKey key) {
        IconRegistry.register(key, key.equals(HUB_LOGO)
                ? IconSpec.ofGrid(16, 0x07e0, 0x1ff8, 0x3ffc, 0x7ff8, 0x7ff6, 0xffee, 0xffdd, 0xffbb,
                        0xff76, 0xfeed, 0xfddb, 0x7bb6, 0x776e, 0x2edc, 0x0db8, 0x0360)
                : IconSpec.ofGrid(16, 0x07e0, 0x1ff8, 0x3ffc, 0x7ff8, 0x7ff6, 0xffe6, 0xffd9, 0xff9d,
                        0xff66, 0xfe75, 0xfcbb, 0x79d6, 0x766e, 0x2e9c, 0x0db8, 0x0360));
    }

    private static void registerPath(IconKey key, String path) {
        try (var in = IrisAddonPanelIcons.class.getResourceAsStream(path)) {
            if (in == null) throw new java.io.IOException(path);
            String svg = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            if (key.equals(HUB_LOGO)) {
                // The hub provides its own padding. Keep the original margin in the panel and drawer.
                svg = svg.replace("viewBox=\"0 0 1024 1024\"", "viewBox=\"168 168 688 688\"");
            }
            IconRegistry.class.getMethod("registerSvg", IconKey.class, String.class).invoke(null, key, svg);
        } catch (NoSuchMethodException oldVersion) {
            // Use bitmap icons on clients without SVG support.
        } catch (ReflectiveOperationException | java.io.IOException | LinkageError unavailable) {
            dev.mcoo.irisaddon.McooLightIrisAddon.LOGGER.warn("HiOre SVG {}", path, unavailable);
        }
        if (IconRegistry.isRegistered(key)) return;
        if (key.equals(HUB_LOGO) || key.equals(SILLAGE_LOGO)) {
            registerLogoBitmap(key);
        } else if (key.equals(WINDOW_CLOSE)) {
            IconRegistry.register(key, IconSpec.ofStrings(
                    "........", ".#....#.", "..#..#..", "...##...",
                    "...##...", "..#..#..", ".#....#.", "........"));
        } else if (key.equals(HUB)) {
            IconRegistry.register(key, IconSpec.ofStrings(
                    "###..###", "#.#..#.#", "###..###", "........",
                    "........", "###..###", "#.#..#.#", "###..###"));
        } else {
            IconRegistry.register(key, IconSpec.ofStrings(
                    "........", "........", "........", "...##...",
                    "...##...", "........", "........", "........"));
        }
    }

    static void ensureRegistered() {
        if (registered) return;
        register(RADIANCE, "clair-white");
        register(HUB_LOGO, "clair-white");
        register(BEAM, "ui/beam");
        register(ADVANCED, "ui/advanced");
        register(LASER, "ui/laser");
        register(BLOOM, "ui/bloom");
        register(STARBURST, "ui/starburst");
        register(INFO, "ui/info");
        register(HUB, "ui/hub");
        register(WINDOW_OPEN, "ui/window_open");
        register(WINDOW_DOCK, "ui/window_dock");
        register(WINDOW_CLOSE, "ui/window_close");
        register(WINDOW_FOLD, "ui/window_fold");
        register(WINDOW_RAIL, "ui/window_rail");
        register(WINDOW_TOP, "ui/window_top");
        registered = true;
    }
}
