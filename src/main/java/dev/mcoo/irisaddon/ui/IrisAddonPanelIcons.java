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
    static final IconKey LASER = IconKey.of("clair_de_mcoo:laser");
    static final IconKey BEAM = IconKey.of("clair_de_mcoo:beam");
    static final IconKey BLOOM = IconKey.of("clair_de_mcoo:bloom");
    static final IconKey STARBURST = IconKey.of("clair_de_mcoo:starburst");
    static final IconKey INFO = IconKey.of("clair_de_mcoo:info");

    static final IconKey SWITCH = IconKey.of("clair_de_mcoo:switch");
    static final IconKey HUB = IconKey.of("clair_de_mcoo:hub");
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
            // The text label is sufficient on clients without SVG support.
        } catch (ReflectiveOperationException | java.io.IOException | LinkageError unavailable) {
            dev.mcoo.irisaddon.McooLightIrisAddon.LOGGER.warn("HiOre SVG {}", path, unavailable);
        }
        if (!IconRegistry.isRegistered(key)) {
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
        register(SWITCH, "ui/switch");
        register(HUB, "ui/hub");
        registered = true;
    }
}
