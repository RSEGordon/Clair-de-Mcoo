package dev.mcoo.irisaddon.ui;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Fabric entrypoint "clair:panel". Modules supply page contents, not HiOre screens.
 * The host owns icons, scrolling, layout, theme, refresh, presets and persistence.
 * Supply a tightly cropped monochrome assets/&lt;mod id&gt;/ui/brand.svg to opt in
 * to a HiOre launcher that opens the first page from this provider.
 */
public interface ClairPanelExtension {
    record Page(String group, String title, String description, String icon,
                Consumer<Column> left, Consumer<Column> right) {}

    record Mod(String id, String name) {}

    interface Column {
        void section(String title);
        void toggle(String title, BooleanSupplier read, Consumer<Boolean> write);
        void toggles(String left, BooleanSupplier readLeft, Consumer<Boolean> writeLeft,
                     String right, BooleanSupplier readRight, Consumer<Boolean> writeRight);
        void slider(String title, float min, float max, Supplier<Float> read,
                    Consumer<Float> write, Function<Float, String> format);
        default void slider(String title, float min, float max, Supplier<Float> read, Consumer<Float> write) {
            slider(title, min, max, read, write, value -> Math.round(value * 100f) + "%");
        }
    }

    /** Icon ids resolve to assets/<mod id>/ui/<icon>.svg. A null right column uses full width. */
    List<Page> pages();
    default List<Mod> relatedMods() { return List.of(); }
}
