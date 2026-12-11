package dev.mcoo.lights.client;

import dev.mcoo.lights.McooLightsClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Interaction;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 探照灯「每盏灯的射程 / 张角 / 亮度」客户端缓存 —— 数据来自**服务端共享总线**（D61 / D63）。
 *
 * <p>每盏灯同格有两个 <b>0 尺寸 interaction</b>（都没有碰撞盒 → 原版不渲染、Jade 也指不到，
 * 但实体元数据本来就会同步），各写一个 {@code CustomName}：</p>
 *
 * <ul>
 *   <li>{@code airport_search_bus}：{@code "mcoo_beam <射程> <张角>"}（D61）；</li>
 *   <li>{@code airport_search_bus_light}：{@code "mcoo_beam_light <亮度百分比>"}（D63，10..150，100 = 原亮度）。</li>
 * </ul>
 *
 * <p>两条总线互相独立（旧客户端只认第一条，所以加亮度不能改第一条的格式）。这里把同格两条
 * 合并成一份 {@link BeamConfig}：缺哪条就用那条的默认值（射程 100 / 张角 45° / 亮度 100%）。</p>
 *
 * <p>缓存由客户端 tick 每 {@value #SCAN_INTERVAL_TICKS} tick 扫一次玩家 {@value #SCAN_RADIUS} 格内的
 * interaction 刷新；渲染每帧按灯的方块坐标查 {@link #get(BlockPos)}。本地改值时面板先
 * {@link #setLocal} 写成乐观值，观感即时；面板打开时 {@link #refreshAt} 立刻读同格箱子。</p>
 *
 * <p>回收灯时数据包把两条总线一起删掉，同一格重放的新灯没有总线 → 扫描到"没有 payload 的箱子"
 * 就把旧条目清掉，新灯自动回到默认值。</p>
 */
public final class BeamConfigStore {
    /** 默认射程（格）/ 张角（外锥全角）/ 亮度（百分比）。灯上还没有共享值时用这套。 */
    public static final float DEFAULT_RANGE = 100.0f;
    public static final float DEFAULT_ANGLE = 45.0f;
    public static final float DEFAULT_BRIGHTNESS = 100.0f;
    public static final float MIN_RANGE = 10.0f;
    public static final float MAX_RANGE = 200.0f;
    public static final float MIN_ANGLE = 5.0f;
    public static final float MAX_ANGLE = 80.0f;
    public static final float MIN_BRIGHTNESS = 10.0f;
    public static final float MAX_BRIGHTNESS = 150.0f;

    /** 两条共享总线的字符串前缀，与数据包 {@code search_beam_name} / {@code search_beam_light_name} 一致。 */
    public static final String BUS_PREFIX = "mcoo_beam";
    public static final String LIGHT_BUS_PREFIX = "mcoo_beam_light";
    private static final BeamConfig DEFAULTS =
            new BeamConfig(DEFAULT_RANGE, DEFAULT_ANGLE, DEFAULT_BRIGHTNESS);
    /** 1 秒扫一次玩家周围的总线（光束遮挡是每 0.2s，这里改值频率低得多）。 */
    private static final int SCAN_INTERVAL_TICKS = 20;
    /** 扫描半径与遮挡一致（覆盖 200 格最大射程），超出范围的灯本来就看不到。 */
    private static final double SCAN_RADIUS = MAX_RANGE + 8.0;
    /** 面板打开时找"这一格"的箱子：箱子与灯罩同在灯的方块内，给 1 格余量再按 blockPosition 精确过滤。 */
    private static final double BOX_SEARCH_INFLATE = 1.0;

    /** 每盏灯（方块坐标）一份，渲染线程会并发读，用 ConcurrentHashMap。 */
    private static final Map<Long, BeamConfig> CONFIGS = new ConcurrentHashMap<>();

    private static int tickCounter;
    private static ClientLevel lastLevel;
    private static boolean tickFailureLogged;

    private BeamConfigStore() {
    }

    /** 某盏灯当前的射程/张角/亮度；服务端还没给值（或 pos 为空）就是默认值。渲染每帧调用，必须便宜。 */
    public static BeamConfig get(BlockPos lampPos) {
        if (lampPos == null) {
            return DEFAULTS;
        }
        return CONFIGS.getOrDefault(lampPos.asLong(), DEFAULTS);
    }

    /**
     * 面板改值后的**乐观**缓存：让本机光柱立刻按新参数画，不必等下一轮扫描。
     * 真正的权威值仍由数据包写进总线；扫描到箱子后会用服务端值覆盖这里。
     */
    public static void setLocal(BlockPos lampPos, float range, float angleDeg, float brightness) {
        if (lampPos == null) {
            return;
        }
        CONFIGS.put(lampPos.asLong(), clamp(range, angleDeg, brightness));
    }

    /** 面板打开时立刻读一次"这一格"的两条总线（不等 1 秒扫描），保证显示的是最新共享值。 */
    public static void refreshAt(Level level, BlockPos lampPos) {
        if (level == null || lampPos == null) {
            return;
        }
        long key = lampPos.asLong();
        BeamConfig merged = null;
        boolean sawBox = false;
        for (Interaction box : level.getEntitiesOfClass(Interaction.class,
                new AABB(lampPos).inflate(BOX_SEARCH_INFLATE))) {
            if (!lampPos.equals(box.blockPosition())) {
                continue;
            }
            sawBox = true;
            Component name = box.getCustomName();
            Float brightness = parseLight(name);
            if (brightness != null) {
                merged = mergeBrightness(merged, brightness);
                continue;
            }
            float[] beam = parseBeam(name);
            if (beam != null) {
                merged = mergeBeam(merged, beam);
            }
        }
        if (merged != null) {
            CONFIGS.put(key, merged);
        } else if (sawBox) {
            // 箱子在但两条总线都没有名字 = 新灯（回收重放/修复），旧条目作废，回到默认值。
            CONFIGS.remove(key);
        }
    }

    /** 客户端每 tick 调用（由 MinecraftTickMixin 注入），内部按 1 秒节流。 */
    public static void tick(Minecraft minecraft) {
        if (!RenderSettings.isSearchlightEnabled()) {
            return;
        }
        try {
            tickInternal(minecraft);
        } catch (Throwable throwable) {
            // 缓存刷新是观感增强，绝不能因为一次异常把客户端 tick 打断；同样的错误只记一次。
            if (!tickFailureLogged) {
                tickFailureLogged = true;
                McooLightsClient.LOGGER.warn("探照灯共享值扫描 tick 失败（后续相同错误不再记录）", throwable);
            }
        }
    }

    private static void tickInternal(Minecraft minecraft) {
        if (minecraft == null) {
            return;
        }
        ClientLevel level = minecraft.level;
        LocalPlayer player = minecraft.player;
        if (level == null || player == null) {
            lastLevel = null;
            tickCounter = 0;
            CONFIGS.clear();
            return;
        }
        if (level != lastLevel) {
            // 换维度/换服务器：别的维度的共享值作废。
            lastLevel = level;
            tickCounter = 0;
            CONFIGS.clear();
        }
        if (++tickCounter < SCAN_INTERVAL_TICKS) {
            return;
        }
        tickCounter = 0;
        scan(level, player);
    }

    private static void scan(ClientLevel level, LocalPlayer player) {
        List<Interaction> boxes = level.getEntitiesOfClass(Interaction.class,
                new AABB(player.blockPosition()).inflate(SCAN_RADIUS));
        if (boxes.isEmpty()) {
            return;
        }
        Map<Long, BeamConfig> found = new HashMap<>();
        Set<Long> seen = new HashSet<>();
        for (Interaction box : boxes) {
            long key = box.blockPosition().asLong();
            seen.add(key);
            Component name = box.getCustomName();
            Float brightness = parseLight(name);
            if (brightness != null) {
                found.put(key, mergeBrightness(found.get(key), brightness));
                continue;
            }
            float[] beam = parseBeam(name);
            if (beam != null) {
                found.put(key, mergeBeam(found.get(key), beam));
            }
        }
        for (Long key : seen) {
            BeamConfig config = found.get(key);
            if (config != null) {
                CONFIGS.put(key, config);
            } else {
                CONFIGS.remove(key);
            }
        }
    }

    /** 亮度总线先到/后到都行：只换亮度，另一条总线的值保留（缺省用默认值）。 */
    private static BeamConfig mergeBrightness(BeamConfig base, float brightness) {
        BeamConfig source = base == null ? DEFAULTS : base;
        return new BeamConfig(source.range(), source.angleDeg(), clampBrightness(brightness));
    }

    private static BeamConfig mergeBeam(BeamConfig base, float[] beam) {
        BeamConfig source = base == null ? DEFAULTS : base;
        return clamp(beam[0], beam[1], source.brightness());
    }

    /** 解析射程/张角总线 {@code "mcoo_beam <射程> <张角>"}；不是本模组的名字 / 格式不对就返回 {@code null}。 */
    static float[] parseBeam(Component name) {
        if (name == null) {
            return null;
        }
        String text = name.getString().trim();
        if (!text.startsWith(BUS_PREFIX) || text.startsWith(LIGHT_BUS_PREFIX)) {
            return null;
        }
        String[] parts = text.substring(BUS_PREFIX.length()).trim().split("\\s+");
        if (parts.length != 2) {
            return null;
        }
        try {
            return new float[]{clampRange(Float.parseFloat(parts[0])), clampAngle(Float.parseFloat(parts[1]))};
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    /** 解析亮度总线 {@code "mcoo_beam_light <百分比>"}；格式不对返回 {@code null}。 */
    static Float parseLight(Component name) {
        if (name == null) {
            return null;
        }
        String text = name.getString().trim();
        if (!text.startsWith(LIGHT_BUS_PREFIX)) {
            return null;
        }
        String rest = text.substring(LIGHT_BUS_PREFIX.length()).trim();
        if (rest.isEmpty()) {
            return null;
        }
        try {
            return clampBrightness(Float.parseFloat(rest));
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static BeamConfig clamp(float range, float angleDeg, float brightness) {
        return new BeamConfig(clampRange(range), clampAngle(angleDeg), clampBrightness(brightness));
    }

    private static float clampRange(float range) {
        return Math.max(MIN_RANGE, Math.min(MAX_RANGE, range));
    }

    private static float clampAngle(float angleDeg) {
        return Math.max(MIN_ANGLE, Math.min(MAX_ANGLE, angleDeg));
    }

    private static float clampBrightness(float brightness) {
        return Math.max(MIN_BRIGHTNESS, Math.min(MAX_BRIGHTNESS, brightness));
    }

    /** 每盏灯的光束参数：射程（格）/ 外锥全角（度）/ 亮度（百分比，100 = 原亮度）。 */
    public record BeamConfig(float range, float angleDeg, float brightness) {
    }
}
