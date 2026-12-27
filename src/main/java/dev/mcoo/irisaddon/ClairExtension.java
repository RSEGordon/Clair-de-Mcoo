package dev.mcoo.irisaddon;

import java.util.Map;

/**
 * Optional client modules are discovered via the Fabric entrypoint "clair:extension".
 * Keep this class and your settings independent of optional Iris and HiOre types.
 * Settings share Clair's main file, hot reload and custom preset. Use a unique key prefix.
 */
public interface ClairExtension {
    default void initialize() {}
    void readSettings(Map<String, String> values);
    void writeSettings(StringBuilder out);
    void applyPreset(IrisAddonConfig.Preset preset);

    /** Called only from the Iris pipeline. Return null when the source mod is absent. */
    default ClairRenderExtension createRenderer() { return null; }
}
