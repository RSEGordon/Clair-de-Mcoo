package dev.mcoo.lights.ui;

import dev.mcoo.lights.McooLightsClient;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Interaction;

/**
 * 探照灯面板入口：HiOre 是可选依赖，**没装**时退回"数据包原生交互"（不弹面板、不报错）。
 *
 * <p>但**装了旧版 HiOre**（低于面板要求）时不再静默跳过：客户端启动阶段直接抛错终止游戏，
 * 并给出"更新 HiOre"的明确提示。原因：旧版（如 26.46.57）没有 {@code OreBox}，面板类根本
 * 加载不了，静默跳过只会表现为"右键没反应"，排查成本很高。</p>
 *
 * <p>HiOre 的 class 版本是 69（Java 25），本模组编译目标是 21，所以屏幕类只能反射实例化，
 * 避免没装 HiOre 的玩家在类加载阶段就炸。</p>
 */
public final class SearchlightUi {
    /** 面板用低层 OreBox/OreButton 拼"一行两个按钮"，需要 HiOre >= 26.52.57。 */
    private static final int[] MIN_HIORE = {26, 52, 57};
    /** 已装 HiOre 的版本号（未装 = null）。 */
    private static final String HIORE_VERSION = detectHioreVersion();
    /** 面板可用（没装 HiOre，或版本够）。 */
    private static final boolean HIORE = HIORE_VERSION != null && versionAtLeast(HIORE_VERSION, MIN_HIORE);
    /** 装了 HiOre 但版本太低 → 启动时直接崩。 */
    private static final boolean HIORE_TOO_OLD = HIORE_VERSION != null && !HIORE;
    private static final float EPS = 1.0e-3f;

    private SearchlightUi() {
    }

    private static String detectHioreVersion() {
        if (!FabricLoader.getInstance().isModLoaded("hiore")) {
            return null;
        }
        return FabricLoader.getInstance().getModContainer("hiore")
                .map(container -> container.getMetadata().getVersion().getFriendlyString())
                .orElse("");
    }

    private static boolean versionAtLeast(String raw, int[] minimum) {
        int[] version = parseVersion(raw);
        for (int i = 0; i < 3; i++) {
            if (version[i] != minimum[i]) {
                return version[i] > minimum[i];
            }
        }
        return true;
    }

    /**
     * 客户端启动时调用：**装了 HiOre 但版本低于面板要求** → 抛异常终止游戏。
     *
     * <p>26.46.57 及更旧的版本没有 {@code OreBox}，面板类无法加载；静默跳过会让玩家只看到
     * "右键没反应"。这里硬失败，日志/崩溃报告里能直接看到要更新 HiOre。没装 HiOre 不触发
     * （面板是可选功能，数据包原生开关照常可用）。</p>
     */
    public static void checkRequirementOrCrash() {
        if (!HIORE_TOO_OLD) {
            return;
        }
        String message = "Mcoo Lights 面板（光束灯控制 / 客户端渲染）需要 HiOre >= " + minVersionText()
                + "，当前安装的是 " + HIORE_VERSION
                + "。请更新 HiOre（或删除 mcoo_lights 客户端模组）。";
        McooLightsClient.LOGGER.error(message);
        throw new IllegalStateException(message);
    }

    private static String minVersionText() {
        return MIN_HIORE[0] + "." + MIN_HIORE[1] + "." + MIN_HIORE[2];
    }

    private static int[] parseVersion(String raw) {
        int[] out = {0, 0, 0};
        String numeric = raw.split("[+-]")[0];
        String[] parts = numeric.split("\\.");
        for (int i = 0; i < 3 && i < parts.length; i++) {
            try {
                out[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException ignored) {
                out[i] = 0;
            }
        }
        return out;
    }

    public static boolean available() {
        return HIORE;
    }

    /** 只认探照灯的三个交互箱尺寸（0.5×0.25 底座 / 0.5×0.5 灯头 / 0.375×0.25 后盖）。 */
    public static boolean isSearchlightBox(Entity entity) {
        if (!(entity instanceof Interaction)) {
            return false;
        }
        float w = entity.getBbWidth();
        float h = entity.getBbHeight();
        return (Math.abs(w - 0.5f) < EPS && (Math.abs(h - 0.25f) < EPS || Math.abs(h - 0.5f) < EPS))
                || (Math.abs(w - 0.375f) < EPS && Math.abs(h - 0.25f) < EPS);
    }

    public static void open(int boxEntityId) {
        if (!HIORE) {
            return;
        }
        try {
            Class<?> type = Class.forName("dev.mcoo.lights.ui.SearchlightPanelScreen");
            Object screen = type.getConstructor(int.class).newInstance(boxEntityId);
            Minecraft.getInstance().setScreenAndShow((Screen) screen);
        } catch (Throwable throwable) {
            McooLightsClient.LOGGER.error("探照灯面板打开失败（HiOre）", throwable);
        }
    }
}
