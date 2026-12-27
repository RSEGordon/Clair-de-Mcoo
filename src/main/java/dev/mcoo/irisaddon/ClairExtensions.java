package dev.mcoo.irisaddon;

import java.util.List;
import net.fabricmc.loader.api.FabricLoader;

/** The same extension instances receive config, preset and render callbacks. */
final class ClairExtensions {
    private ClairExtensions() {}

    static final List<ClairExtension> ALL = List.copyOf(
            FabricLoader.getInstance().getEntrypoints("clair:extension", ClairExtension.class));
}
