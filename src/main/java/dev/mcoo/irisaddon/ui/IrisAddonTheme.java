package dev.mcoo.irisaddon.ui;

import dev.hiore.adapter262.HiOreHost;
import dev.hiore.theme.ColorRole;
import dev.hiore.theme.OreTheme;
import dev.hiore.theme.OreTokens;
import dev.hiore.theme.Radius;
import dev.mcoo.irisaddon.IrisAddonConfig;
import java.lang.reflect.Method;
import java.util.Locale;

/** Follow the hub unless the user chose Clair's local glass theme. */
final class IrisAddonTheme {
    private static final int LIP_COLOR = 0xFFFFE08A;

    static final OreTheme DARK_GLOW = OreTokens.DARK.derive()
            .override(ColorRole.ACCENT_LIP, LIP_COLOR)
            .override(ColorRole.TEXT_SECONDARY, 0xFFE4E7EB)
            .override(ColorRole.TEXT_MUTED, 0xFFCDD2D8)
            .build();

    private static final String[] NAMES = {"Ore", "Modern", "Soft", "Vision"};
    private static OreTheme vision;
    private final OreTheme[] themes = new OreTheme[NAMES.length];
    private Method setTheme;
    private int index;

    IrisAddonTheme() {
        themes[0] = DARK_GLOW;
        // HiOre 1.x lacks the catalog, extra tokens and live theme setter.
        try {
            Class<?> catalog = Class.forName("dev.hiore.adapter262.HiOreModCatalog");
            String name = IrisAddonConfig.visionTheme() ? "vision" : System.getProperty("hiore.hubTheme", "");
            if (name.isBlank()) name = (String) catalog.getMethod("hubThemeName").invoke(null);
            OreTheme rounded = (OreTheme) OreTokens.class.getField("SOFT").get(null);
            themes[0] = palette(rounded, 0xff247c63, 0xff83e4c1, 0xff193f36);
            themes[1] = palette(rounded, 0xff386fe1, 0xff8abaff, 0xff203859);
            themes[2] = palette(rounded, 0xff8055d6, 0xffc2a8ff, 0xff39295c);
            if (vision == null) vision = VisionGlass.palette(rounded);
            themes[3] = vision;
            setTheme = HiOreHost.class.getMethod("setTheme", OreTheme.class);
            index = switch (name.trim().toLowerCase(Locale.ROOT)) {
                case "modern" -> 1;
                case "soft" -> 2;
                case "vision" -> 3;
                default -> 0;
            };
        } catch (ReflectiveOperationException | LinkageError ignored) {
            // Keep the original gold-accented panel.
        }
    }

    private Object previousFont;
    private Method restore;
    void mountFont() {
        if (previousFont != null || !switchable()) return;
        try {
            Class<?> fonts = Class.forName("dev.hiore.adapter262.OreFonts");
            if ((boolean) fonts.getMethod("isHdFontActive").invoke(null)) return;
            Class<?> family = Class.forName("dev.hiore.adapter262.OreFonts$Family");
            Object snapshot = fonts.getMethod("snapshot").invoke(null);
            restore = fonts.getMethod("restore", snapshot.getClass());
            previousFont = snapshot;
            fonts.getMethod("setBodyFamily", family).invoke(null, family.getField("HARMONY").get(null));
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            releaseFont();
        }
    }

    void releaseFont() {
        if (previousFont == null) return;
        try {
            restore.invoke(null, previousFont);
        } catch (ReflectiveOperationException | LinkageError failure) {
            dev.mcoo.irisaddon.McooLightIrisAddon.LOGGER.warn("HiOre 字体恢复失败", failure);
        } finally {
            previousFont = null;
        }
    }

    private static OreTheme palette(OreTheme base, int accent, int ink, int selected) {
        return base.derive()
                .override(Radius.LG, PanelElements.PANEL_RADIUS)
                .override(ColorRole.SURFACE_BASE, 0xff11151e)
                .override(ColorRole.SURFACE_CARD, 0xff1c2230)
                .override(ColorRole.SURFACE_RAISED_PRESSED, selected)
                .override(ColorRole.SURFACE_RAISED_HOVER, 0xff2a3344)
                .override(ColorRole.SURFACE_SUNKEN, 0xff121722)
                .override(ColorRole.TEXT_PRIMARY, 0xfff2f5fc)
                .override(ColorRole.TEXT_SECONDARY, 0xffc3cde0)
                .override(ColorRole.TEXT_MUTED, 0xff9baac2)
                .override(ColorRole.ICON_PRIMARY, ink)
                .override(ColorRole.SLIDER_TRACK, 0xff384359)
                .override(ColorRole.SLIDER_FILL, accent)
                .override(ColorRole.SLIDER_KNOB, 0xffeef4ff)
                .override(ColorRole.SWITCH_TRACK, 0xff45516a)
                .override(ColorRole.SECONDARY_DEFAULT, 0xff30394c)
                .override(ColorRole.SECONDARY_HOVER, 0xff414c63)
                .override(ColorRole.TEXT_ON_LIGHT, 0xffeaf0ff)
                .override(ColorRole.ACCENT_DEFAULT, accent)
                .override(ColorRole.ACCENT_LIP, ink)
                .build();
    }

    OreTheme current() { return themes[index]; }
    static boolean isVision(OreTheme theme) { return vision != null && theme == vision; }
    boolean switchable() { return setTheme != null; }
    String label() { return "主题 " + NAMES[index]; }

    boolean cycle(HiOreHost host) {
        int next = (index + 1) % themes.length;
        try {
            setTheme.invoke(host, themes[next]);
            index = next;
            IrisAddonConfig.setVisionTheme(isVision(current()));
            return true;
        } catch (ReflectiveOperationException | LinkageError failure) {
            dev.mcoo.irisaddon.McooLightIrisAddon.LOGGER.warn("HiOre 主题切换失败", failure);
            return false;
        }
    }
}
