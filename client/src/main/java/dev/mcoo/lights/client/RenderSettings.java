package dev.mcoo.lights.client;

import dev.mcoo.lights.McooLightsClient;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 客户端渲染设置（L 键面板里的「客户端渲染」/「探照灯」菜单）。
 *
 * <p>两个开关都只影响**本机画面**，语义统一为“关 = 与没装本模组时完全一样”：</p>
 * <ul>
 *   <li>{@link #isPapiEnabled() PAPI 灯}：关掉后 {@code PapiDisplayMixin} 不再按本地玩家改灯头颜色，
 *       灯头回到服务端同步的红/白（数据包“最近玩家”兜底，也就是没装模组的玩家看到的效果）；</li>
 *   <li>{@link #isSearchlightEnabled() 探照灯}：关掉后不画锥形光束、不算方块遮挡、不扩展剔除盒，
 *       没装模组的玩家看到的就是这种“只有灯体、没有光柱”的效果。</li>
 * </ul>
 *
 * <p>另有 {@link #segments() 光束精度}：遮挡射线数 = 锥面分段数，六档
 * {@link #SEGMENT_OPTIONS}（16/24/32/48/64/128，默认 32）。改它会让
 * {@link BeamOcclusion#reset()} 清空缓存，下一帧/下一轮重算时按新段数走。</p>
 *
 * <p>设置存在客户端 {@code config/mcoo_lights_render.txt}（每行 {@code key=value}），
 * 启动时读回；没文件或坏行一律按默认值（全开 / 32 段）。渲染线程每帧读，字段用 {@code volatile}。</p>
 *
 * <p>注意：本类**不依赖 Fabric API**，也不和 HiOre 绑定——没装 HiOre 时面板打不开，
 * 但设置值仍然有效（默认全开 / 32 段，通常不需要手动改）。</p>
 */
public final class RenderSettings {
    private static final String FILE_NAME = "mcoo_lights_render.txt";
    private static final String KEY_PAPI = "papi";
    private static final String KEY_SEARCHLIGHT = "searchlight";
    private static final String KEY_SEGMENTS = "segments";

    /** 光束精度六档：遮挡射线数 = 锥面圆周分段数（必须与渲染共用，见 SearchlightCone#radials）。 */
    public static final int[] SEGMENT_OPTIONS = {16, 24, 32, 48, 64, 128};
    public static final int DEFAULT_SEGMENTS = 32;

    /** PAPI 灯头逐人着色（默认开）。 */
    private static volatile boolean papi = true;
    /** 探照灯锥形光束 + 方块遮挡（默认开）。 */
    private static volatile boolean searchlight = true;
    /** 光束精度：遮挡射线 / 锥面分段（默认 32）。 */
    private static volatile int segments = DEFAULT_SEGMENTS;

    private RenderSettings() {
    }

    public static boolean isPapiEnabled() {
        return papi;
    }

    public static boolean isSearchlightEnabled() {
        return searchlight;
    }

    /** 当前光束精度（遮挡射线数 = 锥面分段数）。 */
    public static int segments() {
        return segments;
    }

    /** 是否六档之一。 */
    public static boolean isSupportedSegments(int value) {
        for (int option : SEGMENT_OPTIONS) {
            if (option == value) {
                return true;
            }
        }
        return false;
    }

    /** 面板拨动开关：立即生效并落盘。 */
    public static void setPapi(boolean enabled) {
        if (papi == enabled) {
            return;
        }
        papi = enabled;
        save();
    }

    /** 面板拨动开关：立即生效并落盘。 */
    public static void setSearchlight(boolean enabled) {
        if (searchlight == enabled) {
            return;
        }
        searchlight = enabled;
        save();
    }

    /** 面板切换光束精度：立即生效（清遮挡缓存，下一轮按新段数重算）并落盘。 */
    public static void setSegments(int value) {
        if (!isSupportedSegments(value) || segments == value) {
            return;
        }
        segments = value;
        BeamOcclusion.reset();
        McooLightsClient.LOGGER.info("光束精度已切换：{} 段（遮挡射线 / 锥面分段）", value);
        save();
    }

    /** 客户端启动时读回上次的设置（坏行/缺项按默认：全开、32 段）。 */
    public static synchronized void load() {
        Path path = configFile();
        if (!Files.isRegularFile(path)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                int split = trimmed.indexOf('=');
                if (split <= 0) {
                    continue;
                }
                String key = trimmed.substring(0, split).trim().toLowerCase(Locale.ROOT);
                String value = trimmed.substring(split + 1).trim();
                if (KEY_SEGMENTS.equals(key)) {
                    try {
                        int parsed = Integer.parseInt(value);
                        if (isSupportedSegments(parsed)) {
                            segments = parsed;
                        }
                    } catch (NumberFormatException ignored) {
                        // 坏值按默认 32
                    }
                    continue;
                }
                boolean enabled = Boolean.parseBoolean(value);
                if (KEY_PAPI.equals(key)) {
                    papi = enabled;
                } else if (KEY_SEARCHLIGHT.equals(key)) {
                    searchlight = enabled;
                }
            }
            McooLightsClient.LOGGER.info("客户端渲染设置已读取：PAPI={} 探照灯={} 光束精度={} 段",
                    papi, searchlight, segments);
        } catch (Throwable throwable) {
            McooLightsClient.LOGGER.warn("客户端渲染设置读取失败，使用默认值（全开 / 32 段）", throwable);
        }
    }

    /** 落盘；设置变化频率很低（手点），直接覆盖写。 */
    private static synchronized void save() {
        try {
            Map<String, String> values = new LinkedHashMap<>();
            values.put(KEY_PAPI, Boolean.toString(papi));
            values.put(KEY_SEARCHLIGHT, Boolean.toString(searchlight));
            values.put(KEY_SEGMENTS, Integer.toString(segments));
            StringBuilder out = new StringBuilder();
            out.append("# mcoo_lights 客户端渲染设置（L 键面板）：false = 与未安装模组的效果一致\n");
            for (Map.Entry<String, String> entry : values.entrySet()) {
                out.append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
            }
            Files.writeString(configFile(), out.toString(), StandardCharsets.UTF_8);
        } catch (Throwable throwable) {
            McooLightsClient.LOGGER.warn("客户端渲染设置保存失败", throwable);
        }
    }

    private static Path configFile() {
        return FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME);
    }
}
