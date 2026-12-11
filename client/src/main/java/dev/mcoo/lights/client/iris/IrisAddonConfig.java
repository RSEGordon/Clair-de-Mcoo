package dev.mcoo.lights.client.iris;

import dev.mcoo.lights.McooLightsClient;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Iris 附加模块配置（{@code config/mcoo_lights_iris.properties}）。
 *
 * <p>本类是**纯客户端、零 Iris 依赖**的：它只读写一个 properties 文件，Iris 缺席时也可以安全加载。
 * 光束（Phase 2）与 Bloom（Phase 3）共用同一份配置，Phase 3 直接读
 * {@link #bloomEnabled()} / {@link #bloomMinBrightness()} / {@link #bloomStrength()} /
 * {@link #bloomRadius()} / {@link #bloomGamma()} / {@link #bloomResolutionScale()}。</p>
 *
 * <p>缺文件时自动生成默认配置；启动时由 {@code McooLightsClient#onInitializeClient()} 调用
 * {@link #load()}。运行期通过 {@link #reloadIfChanged()} 做 1 秒节流的热重载（文件 mtime 变化才
 * 重新解析），因此手动改 properties 后无需重启游戏。</p>
 *
 * <p>字段用 {@code volatile}：渲染线程每帧读，配置线程/启动线程写。</p>
 */
public final class IrisAddonConfig {
    private static final String FILE_NAME = "mcoo_lights_iris.properties";
    private static final long RELOAD_CHECK_INTERVAL_NANOS = 1_000_000_000L;

    private static final String KEY_BEAM_ENABLED = "beam.enabled";
    private static final String KEY_BLOOM_ENABLED = "bloom.enabled";
    private static final String KEY_BLOOM_MIN_BRIGHTNESS = "bloom.minBrightness";
    private static final String KEY_BLOOM_STRENGTH = "bloom.strength";
    private static final String KEY_BLOOM_RADIUS = "bloom.radius";
    private static final String KEY_BLOOM_GAMMA = "bloom.gamma";
    private static final String KEY_BLOOM_RESOLUTION_SCALE = "bloom.resolutionScale";

    private static volatile boolean beamEnabled = true;
    private static volatile boolean bloomEnabled = true;
    private static volatile float bloomMinBrightness = 8.0f;
    private static volatile float bloomStrength = 1.0f;
    private static volatile float bloomRadius = 1.0f;
    private static volatile float bloomGamma = 1.5f;
    private static volatile float bloomResolutionScale = 0.5f;

    private static long lastModified = Long.MIN_VALUE;
    private static long lastCheckNanos;
    private static boolean loaded;
    private static boolean failureLogged;

    private IrisAddonConfig() {
    }

    /** 启动时加载（缺文件自动生成默认配置）。 */
    public static synchronized void load() {
        Path path = configFile();
        try {
            if (!Files.isRegularFile(path)) {
                writeDefaults(path);
                lastModified = Files.getLastModifiedTime(path).toMillis();
                loaded = true;
                McooLightsClient.LOGGER.info("Iris 附加模块配置已生成：{}（beam.enabled={}, bloom.enabled={}）",
                        path, beamEnabled, bloomEnabled);
                return;
            }
            read(path);
            loaded = true;
            McooLightsClient.LOGGER.info("Iris 附加模块配置已读取：beam.enabled={}, bloom.enabled={}, bloom.minBrightness={}, "
                            + "bloom.strength={}, bloom.radius={}, bloom.gamma={}, bloom.resolutionScale={}",
                    beamEnabled, bloomEnabled, bloomMinBrightness, bloomStrength, bloomRadius, bloomGamma,
                    bloomResolutionScale);
        } catch (Throwable throwable) {
            logFailure("读取", throwable);
        }
    }

    /**
     * 热重载：最多每秒检查一次文件 mtime，变化才重新读取。由 Iris 阶段钩子（每帧）调用。
     * 文件被删掉时重新生成默认配置。
     */
    public static synchronized void reloadIfChanged() {
        long now = System.nanoTime();
        if (now - lastCheckNanos < RELOAD_CHECK_INTERVAL_NANOS) {
            return;
        }
        lastCheckNanos = now;
        Path path = configFile();
        try {
            if (!Files.isRegularFile(path)) {
                writeDefaults(path);
                lastModified = Files.getLastModifiedTime(path).toMillis();
                loaded = true;
                McooLightsClient.LOGGER.info("Iris 附加模块配置被删除，已重新生成默认配置：{}", path);
                return;
            }
            long modified = Files.getLastModifiedTime(path).toMillis();
            if (loaded && modified == lastModified) {
                return;
            }
            read(path);
            lastModified = modified;
            loaded = true;
            McooLightsClient.LOGGER.info("Iris 附加模块配置已热重载：beam.enabled={}, bloom.enabled={}", beamEnabled,
                    bloomEnabled);
        } catch (Throwable throwable) {
            logFailure("热重载", throwable);
        }
    }

    public static boolean beamEnabled() {
        return beamEnabled;
    }

    public static boolean bloomEnabled() {
        return bloomEnabled;
    }

    public static float bloomMinBrightness() {
        return bloomMinBrightness;
    }

    public static float bloomStrength() {
        return bloomStrength;
    }

    public static float bloomRadius() {
        return bloomRadius;
    }

    public static float bloomGamma() {
        return bloomGamma;
    }

    public static float bloomResolutionScale() {
        return bloomResolutionScale;
    }

    private static void read(Path path) throws IOException {
        Map<String, String> values = new LinkedHashMap<>();
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) {
                continue;
            }
            int split = trimmed.indexOf('=');
            if (split <= 0) {
                continue;
            }
            values.put(trimmed.substring(0, split).trim().toLowerCase(Locale.ROOT),
                    trimmed.substring(split + 1).trim());
        }
        beamEnabled = parseBoolean(values.get(KEY_BEAM_ENABLED), true);
        bloomEnabled = parseBoolean(values.get(KEY_BLOOM_ENABLED), true);
        bloomMinBrightness = clamp(parseFloat(values.get(KEY_BLOOM_MIN_BRIGHTNESS), 8.0f), 0.0f, 15.0f);
        bloomStrength = clamp(parseFloat(values.get(KEY_BLOOM_STRENGTH), 1.0f), 0.0f, 8.0f);
        bloomRadius = clamp(parseFloat(values.get(KEY_BLOOM_RADIUS), 1.0f), 0.0f, 8.0f);
        bloomGamma = clamp(parseFloat(values.get(KEY_BLOOM_GAMMA), 1.5f), 0.1f, 8.0f);
        bloomResolutionScale = clamp(parseFloat(values.get(KEY_BLOOM_RESOLUTION_SCALE), 0.5f), 0.125f, 1.0f);
    }

    private static void writeDefaults(Path path) throws IOException {
        Files.createDirectories(path.getParent());
        StringBuilder out = new StringBuilder();
        out.append("# Mcoo Lights Iris 附加模块配置（纯客户端；改完保存后 1 秒内自动热重载）\n")
                .append("# beam.enabled: Iris 光影下自建光束 Pass 总开关；false = 不画 Iris 光束，也不走旧 RenderType 回退\n")
                .append("# bloom.*: Phase 3 Display Bloom 参数，本期先提供配置项\n");
        out.append(KEY_BEAM_ENABLED).append("=true\n");
        out.append(KEY_BLOOM_ENABLED).append("=true\n");
        out.append(KEY_BLOOM_MIN_BRIGHTNESS).append("=8\n");
        out.append(KEY_BLOOM_STRENGTH).append("=1.0\n");
        out.append(KEY_BLOOM_RADIUS).append("=1.0\n");
        out.append(KEY_BLOOM_GAMMA).append("=1.5\n");
        out.append(KEY_BLOOM_RESOLUTION_SCALE).append("=0.5\n");
        Files.writeString(path, out.toString(), StandardCharsets.UTF_8);
        beamEnabled = true;
        bloomEnabled = true;
        bloomMinBrightness = 8.0f;
        bloomStrength = 1.0f;
        bloomRadius = 1.0f;
        bloomGamma = 1.5f;
        bloomResolutionScale = 0.5f;
    }

    private static boolean parseBoolean(String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        if ("true".equalsIgnoreCase(raw) || "1".equals(raw) || "yes".equalsIgnoreCase(raw)) {
            return true;
        }
        if ("false".equalsIgnoreCase(raw) || "0".equals(raw) || "no".equalsIgnoreCase(raw)) {
            return false;
        }
        return fallback;
    }

    private static float parseFloat(String raw, float fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Float.parseFloat(raw);
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private static float clamp(float value, float min, float max) {
        if (Float.isNaN(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }

    private static Path configFile() {
        return FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME);
    }

    private static void logFailure(String action, Throwable throwable) {
        if (failureLogged) {
            return;
        }
        failureLogged = true;
        McooLightsClient.LOGGER.warn("Iris 附加模块配置{}失败，继续使用当前值（后续相同错误不再记录）", action, throwable);
    }
}
