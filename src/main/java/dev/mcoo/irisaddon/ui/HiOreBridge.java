package dev.mcoo.irisaddon.ui;

import dev.mcoo.irisaddon.McooLightIrisAddon;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;

/**
 * HiOre 可选依赖检测（<b>不引用任何 {@code dev.hiore.*} 类型</b>）。
 *
 * <p>HiOre 26.52.57 起提供 {@code HiOreScreenRegistry} / {@code HiOreHost} 与面板组件；
 * 本模组的配置面板依赖这些 API。未安装 HiOre 或版本偏旧时只记录一条日志并跳过 UI 注册，
 * 光束、Bloom、飞机灯光等所有渲染功能照常工作。</p>
 *
 * <p>本类可以在没有 HiOre 的客户端安全加载：版本检测只经过 Fabric Loader 元数据。
 * 真正引用 {@code dev.hiore.*} 的 {@link IrisAddonModSwitcher} 与
 * {@link IrisAddonPanelScreen} 必须由 {@link IrisAddonPanelUi} / 主类反射加载。</p>
 */
public final class HiOreBridge {
    public static final String MOD_ID = "hiore";
    /** 面板使用低层 OreBox/OreTabs/OreSlider，需要 HiOre >= 26.52.57。 */
    private static final int[] MIN_VERSION = {26, 52, 57};

    private static final String VERSION = detectVersion();
    private static final boolean AVAILABLE = VERSION != null && versionAtLeast(VERSION, MIN_VERSION);

    private HiOreBridge() {
    }

    /** HiOre 已安装且版本 >= 26.52.57。 */
    public static boolean available() {
        return AVAILABLE;
    }

    /** HiOre 的 friendly version；未安装时返回 {@code null}。 */
    public static String versionText() {
        return VERSION;
    }

    public static String minimumVersionText() {
        return MIN_VERSION[0] + "." + MIN_VERSION[1] + "." + MIN_VERSION[2];
    }

    private static String detectVersion() {
        try {
            if (!FabricLoader.getInstance().isModLoaded(MOD_ID)) {
                McooLightIrisAddon.LOGGER.info(
                        "未检测到 HiOre：配置面板与跨模组切换按钮已跳过（渲染功能不受影响）");
                return null;
            }
            String version = FabricLoader.getInstance().getModContainer(MOD_ID)
                    .map(ModContainer::getMetadata)
                    .map(metadata -> metadata.getVersion().getFriendlyString())
                    .orElse("");
            if (version.isBlank() || !versionAtLeast(version, MIN_VERSION)) {
                McooLightIrisAddon.LOGGER.warn(
                        "HiOre 版本 {} 低于面板要求 {}：跳过配置面板与跨模组切换注册（渲染功能不受影响）",
                        version.isBlank() ? "未知" : version, minimumVersionText());
                return version.isBlank() ? null : version;
            }
            McooLightIrisAddon.LOGGER.info("HiOre {} 已检测到：配置面板与跨模组切换可用", version);
            return version;
        } catch (Throwable throwable) {
            McooLightIrisAddon.LOGGER.warn("HiOre 版本检测失败：跳过配置面板（渲染功能不受影响）", throwable);
            return null;
        }
    }

    private static boolean versionAtLeast(String raw, int[] minimum) {
        int[] version = parseVersion(raw);
        for (int i = 0; i < minimum.length; i++) {
            if (version[i] != minimum[i]) {
                return version[i] > minimum[i];
            }
        }
        return true;
    }

    private static int[] parseVersion(String raw) {
        int[] out = {0, 0, 0};
        if (raw == null || raw.isBlank()) {
            return out;
        }
        String numeric = raw.trim().split("[+-]", 2)[0];
        String[] parts = numeric.split("\\.");
        for (int i = 0; i < out.length && i < parts.length; i++) {
            try {
                out[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException ignored) {
                out[i] = 0;
            }
        }
        return out;
    }
}
