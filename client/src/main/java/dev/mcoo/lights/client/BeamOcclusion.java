package dev.mcoo.lights.client;

import dev.mcoo.lights.McooLightsClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Display;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.joml.Vector3f;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 探照灯光柱的**方块遮挡 + 玻璃透光/染色**（客户端 26.12.12，D52）。
 *
 * <p>问题：{@link SearchlightCone} 画的是固定射程（默认 100 格）的锥面，深度测试只保证"不画在墙里"，
 * 锥面会在墙后继续延伸满射程，从墙后/侧面看就像"穿墙"。这里把锥面在**第一个挡住光的方块处**切断。</p>
 *
 * <p>算法（每盏灯、每 {@value #UPDATE_INTERVAL_TICKS} tick = 0.2s）：</p>
 * <ol>
 *   <li>取玩家 {@value #LAMP_RADIUS} 格内、开着（{@code brightness >= 10}）的探照灯灯罩；</li>
 *   <li>沿锥面圆周 N 个方向（N = {@link SearchlightCone#segments() 光束精度}，默认 32，六档
 *       16/24/32/48/64/128；与渲染锥面共用 {@link SearchlightCone#radials}，所以裁剪点正好落在
 *       画出来的锥面上）从灯口做
 *       {@code ClientLevel.clip(ClipContext.Block.COLLIDER, Fluid.NONE)}；</li>
 *   <li>命中的方块如果是**可透光玻璃**（玻璃 / 染色玻璃 / 玻璃板 / 染色玻璃板，见
 *       {@link #isTransmissiveGlass}），记录交点的轴向长度与染色，从该方块外继续 clip；
 *       直到第一个不透光的方块（含遮光玻璃 {@code tinted_glass}）为止：</li>
 * </ol>
 *
 * <p>结果按扇区缓存 {@link Sector}（轴向长度 + 玻璃交界面 + 每段颜色），
 * {@link SearchlightCone#emitCone} 把该扇区的锥面按交界面切成几段：玻璃前保持白色，
 * 过玻璃后的段乘上玻璃的染色（多层玻璃颜色相乘、每次拉满亮度保留色相）。
 * 液体（水/岩浆，{@code Fluid.NONE}）不参与遮挡。</p>
 *
 * <p><b>只算已加载区块、绝不加载区块</b>：只处理 {@code level.isLoaded(pos)} 的灯；
 * {@code getBlockState} 对未加载区块返回空区块（空气），不会触发加载，所以射线进未加载区
 * 就是"没打到"，该扇区保持满射程——不闪、不卡。</p>
 *
 * <p><b>纯客户端</b>：不发网络包、不加数据包逻辑、服务器零开销。玩家离开 208 格或灯灭后条目会被
 * 清掉（下次靠近/开灯在 0.2s 内重算）；射程/张角在面板改过但还没重算时 {@link #sectorsFor} 返回
 * {@code null}，光柱按新参数满射程画（最多 0.2s）。</p>
 *
 * <p>调试开关：{@code -Dmcoo.searchlight.occlusion=false} 关闭遮挡与玻璃透光（A/B 对比用）。</p>
 */
public final class BeamOcclusion {
    /** 白色（没有玻璃染色时的光柱颜色）。 */
    public static final int WHITE = 0xFFFFFF;
    /** 一条射线最多穿过多少层玻璃；超过就在最后一层交界面截止（防病态场景无限循环）。 */
    private static final int MAX_GLASS_LAYERS = 16;
    /** 从玻璃方块里往外挪的余量（格），避免下一次 clip 又立刻命中同一块玻璃。 */
    private static final double GLASS_PROGRESS = 1.0E-4;
    /** 更新间隔：4 tick = 0.2s。墙面变化最多滞后这么久。 */
    private static final int UPDATE_INTERVAL_TICKS = 4;
    /** 只算玩家周围这么多格内的灯（远端灯不花 CPU；要覆盖 200 格最大射程，取 MAX_RANGE + 余量）。 */
    private static final double LAMP_RADIUS = BeamConfigStore.MAX_RANGE + 8.0;
    /** 射程/张角比较容差：面板写的是 float，没改过时应当完全相等。 */
    private static final float CONFIG_EPSILON = 1.0E-3f;
    /** 方向与轴向的夹角余弦下限；低于它说明方向退化（数学上不会发生）。 */
    private static final double MIN_AXIS_COS = 1.0E-4;

    /** 开发开关：-Dmcoo.searchlight.occlusion=false 关闭遮挡与玻璃透光（A/B 对比用）。 */
    private static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("mcoo.searchlight.occlusion", "true"));
    /** 开发开关：-Dmcoo.searchlight.occlusion.debug=true 每次重算打一条耗时日志（调段数/射程时用）。 */
    private static final boolean DEBUG_TIMING =
            Boolean.getBoolean("mcoo.searchlight.occlusion.debug");

    /** 每盏灯（方块坐标）一份 N 个扇区的裁剪结果；渲染线程并发读。 */
    private static final Map<Long, Entry> CACHE = new ConcurrentHashMap<>();

    private static int tickCounter;
    private static ClientLevel lastLevel;
    private static boolean failureLogged;
    private static boolean announced;

    private BeamOcclusion() {
    }

    /**
     * 渲染线程读：这盏灯当前 N 个扇区的裁剪结果（轴向长度 + 玻璃交界面 + 每段颜色）。
     * 没有缓存、缓存的射程/张角与当前配置不符、或缓存的段数与当前光束精度不符时返回
     * {@code null}（= 满射程的白色光柱）。
     *
     * <p>返回的数组只读：发布后不再修改，所以渲染线程可以安全地共享。</p>
     */
    public static Sector[] sectorsFor(BlockPos lampPos, BeamConfigStore.BeamConfig config) {
        if (!ENABLED || lampPos == null || config == null) {
            return null;
        }
        Entry entry = CACHE.get(lampPos.asLong());
        if (entry == null) {
            return null;
        }
        if (entry.segments() != SearchlightCone.segments()
                || Math.abs(entry.range() - config.range()) > CONFIG_EPSILON
                || Math.abs(entry.angleDeg() - config.angleDeg()) > CONFIG_EPSILON) {
            return null;
        }
        return entry.sectors();
    }

    /** 光束精度/开关变化时调用：清空缓存，下一轮按新段数重算（渲染侧最多 0.2s 满射程）。 */
    public static void reset() {
        CACHE.clear();
    }

    /** 客户端每 tick 调用（由 {@code MinecraftTickMixin} 注入），内部按 4 tick 节流。 */
    public static void tick(Minecraft minecraft) {
        if (!ENABLED || !RenderSettings.isSearchlightEnabled()) {
            return;
        }
        try {
            tickInternal(minecraft);
        } catch (Throwable throwable) {
            // 遮挡是观感增强，绝不能因为一次异常把客户端 tick 打断；同样的错误只记一次。
            if (!failureLogged) {
                failureLogged = true;
                McooLightsClient.LOGGER.warn("探照灯光柱遮挡 tick 失败（后续相同错误不再记录）", throwable);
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
            CACHE.clear();
            return;
        }
        if (level != lastLevel) {
            // 换维度/换服务器：别的维度的命中长度全部作废。
            lastLevel = level;
            tickCounter = 0;
            CACHE.clear();
        }
        if (++tickCounter < UPDATE_INTERVAL_TICKS) {
            return;
        }
        tickCounter = 0;
        update(level, player);
    }

    private static void update(ClientLevel level, LocalPlayer player) {
        long started = System.nanoTime();
        int segments = SearchlightCone.segments();
        List<Display.BlockDisplay> displays = level.getEntitiesOfClass(Display.BlockDisplay.class,
                new AABB(player.blockPosition()).inflate(LAMP_RADIUS));
        Set<Long> nearby = new HashSet<>();
        for (Display.BlockDisplay display : displays) {
            try {
                SearchlightCone.BeamState beam = SearchlightCone.extract(display);
                if (beam == null || !beam.on()) {
                    continue;
                }
                BlockPos pos = beam.pos();
                if (!level.isLoaded(pos)) {
                    // 灯所在的区块都没加载：不冒险算，也不为它加载区块。
                    continue;
                }
                long key = pos.asLong();
                nearby.add(key);
                BeamConfigStore.BeamConfig config = SearchlightCone.configFor(pos);
                CACHE.put(key, new Entry(cast(level, display, beam, config, segments),
                        config.range(), config.angleDeg(), segments));
            } catch (Throwable throwable) {
                // 单盏灯读失败（实体同步中断等）不能影响其它灯，也不能让旧条目被误删。
            }
        }
        // 离开范围的灯（或已经灭了的灯）没有再算的意义：删掉条目 = 恢复满射程，避免拿旧数据乱裁。
        for (Long key : CACHE.keySet()) {
            if (!nearby.contains(key)) {
                CACHE.remove(key);
            }
        }
        if (!announced && !nearby.isEmpty()) {
            announced = true;
            McooLightsClient.LOGGER.info("探照灯光柱方块遮挡已启用：{} 格内每盏灯每 {} tick 做 {} 条射线裁剪（玻璃透光/染色）",
                    (int) LAMP_RADIUS, UPDATE_INTERVAL_TICKS, segments);
        }
        if (DEBUG_TIMING) {
            long elapsedMicros = (System.nanoTime() - started) / 1000L;
            McooLightsClient.LOGGER.info("探照灯遮挡重算：{} 盏灯 × {} 段（射程受每灯配置），用时 {} ms",
                    nearby.size(), segments, String.format(java.util.Locale.ROOT, "%.2f", elapsedMicros / 1000.0));
        }
    }

    /** 对一盏灯做 N 条射线（N = 当前光束精度），返回每个扇区的裁剪结果。 */
    private static Sector[] cast(ClientLevel level, Display.BlockDisplay display,
                                 SearchlightCone.BeamState beam, BeamConfigStore.BeamConfig config,
                                 int segments) {
        Vector3f axis = new Vector3f(beam.direction()).normalize();
        Vector3f[] radials = SearchlightCone.radials(axis);
        float tanHalf = (float) Math.tan(Math.toRadians(config.angleDeg() * 0.5f));
        float range = config.range();
        // 灯罩实体在方块角，BeamState.origin 是实体局部坐标 → 加上实体位置才是世界坐标。
        Vec3 origin = new Vec3(
                display.getX() + beam.origin().x(),
                display.getY() + beam.origin().y(),
                display.getZ() + beam.origin().z());
        Sector[] sectors = new Sector[segments];
        for (int i = 0; i < sectors.length; i++) {
            sectors[i] = castRay(level, origin, axis, radials[i], tanHalf, range);
        }
        return sectors;
    }

    /**
     * 一条射线：沿锥面母线走，穿过可透光玻璃时记下交点/颜色并继续，直到第一个不透光方块。
     */
    private static Sector castRay(ClientLevel level, Vec3 origin, Vector3f axis, Vector3f radial,
                                  float tanHalf, float range) {
        // 锥面母线方向：从灯口出发的这条射线正好和渲染出来的锥面同向（见 SearchlightCone#radials）。
        Vector3f direction = new Vector3f(axis).fma(tanHalf, radial).normalize();
        double axisCos = direction.dot(axis);
        if (axisCos < MIN_AXIS_COS) {
            return fullSector(range);
        }
        // 轴向走满 range 需要多长的射线；未加载区块里的方块读作空气，所以这里不会加载区块。
        double maxDistance = range / axisCos;
        // 交点按轴向长度天然升序（射线只会往前走）。
        float[] crossings = new float[MAX_GLASS_LAYERS];
        int[] tints = new int[MAX_GLASS_LAYERS];
        int count = 0;
        double progress = 0.0;
        for (int guard = 0; guard <= MAX_GLASS_LAYERS; guard++) {
            if (maxDistance - progress <= GLASS_PROGRESS) {
                break;
            }
            Vec3 from = origin.add(direction.x() * progress, direction.y() * progress, direction.z() * progress);
            Vec3 to = origin.add(direction.x() * maxDistance, direction.y() * maxDistance,
                    direction.z() * maxDistance);
            BlockHitResult hit = level.clip(new ClipContext(from, to,
                    ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, CollisionContext.empty()));
            if (hit.getType() != HitResult.Type.BLOCK) {
                return sector(range, crossings, tints, count);
            }
            double distance = hit.getLocation().distanceTo(origin);
            BlockPos pos = hit.getBlockPos();
            BlockState state = level.getBlockState(pos);
            if (!isTransmissiveGlass(state)) {
                return sector((float) Math.max(0.0, Math.min(range, distance * axisCos)), crossings, tints, count);
            }
            float axial = (float) Math.max(0.0, Math.min(range, distance * axisCos));
            if (count == 0 || axial > crossings[count - 1] + 1.0E-3f) {
                if (count < MAX_GLASS_LAYERS) {
                    crossings[count] = axial;
                    tints[count] = tintOf(state);
                    count++;
                }
            }
            // 从玻璃方块外继续：玻璃可能只有 1/16 厚（玻璃板），按方块立方体的出射点推进最稳。
            double exit = exitDistance(from, direction, pos);
            progress += (exit > GLASS_PROGRESS ? exit : 0.5) + GLASS_PROGRESS;
        }
        // 玻璃层数超限：在最后一层交界面截止。
        return sector(count > 0 ? crossings[count - 1] : range, crossings, tints, count);
    }

    /** 射线从 {@code from} 出发、离开方块 {@code pos} 的立方体所需的距离。 */
    private static double exitDistance(Vec3 from, Vector3f direction, BlockPos pos) {
        double x = axisExit(from.x, direction.x(), pos.getX());
        double y = axisExit(from.y, direction.y(), pos.getY());
        double z = axisExit(from.z, direction.z(), pos.getZ());
        double exit = Math.min(x, Math.min(y, z));
        return Double.isFinite(exit) && exit > 0.0 ? exit : 0.0;
    }

    private static double axisExit(double start, double direction, int blockMin) {
        if (Math.abs(direction) < 1.0E-7) {
            return Double.POSITIVE_INFINITY;
        }
        return direction > 0.0 ? (blockMin + 1.0 - start) / direction : (blockMin - start) / direction;
    }

    /** 没被打到：满射程、白色、没有玻璃交界面。 */
    private static Sector fullSector(float range) {
        return new Sector(range, new float[0], new int[]{WHITE});
    }

    /** 把交点/颜色整理成渲染用的分段数据：颜色按顺序相乘（多层染色玻璃叠加）。 */
    private static Sector sector(float length, float[] crossings, int[] tints, int count) {
        float[] bounds = new float[count];
        int[] colors = new int[count + 1];
        colors[0] = WHITE;
        for (int i = 0; i < count; i++) {
            bounds[i] = Math.max(0.0f, Math.min(length, crossings[i]));
            colors[i + 1] = multiplyTint(colors[i], tints[i]);
        }
        return new Sector(length, bounds, colors);
    }

    /**
     * 可透光玻璃：玻璃 / 染色玻璃 / 玻璃板 / 染色玻璃板（命名空间 {@code minecraft}）。
     * <p><b>遮光玻璃 {@code minecraft:tinted_glass} 不算</b>——它照常挡住光柱。</p>
     */
    private static boolean isTransmissiveGlass(BlockState state) {
        String path = blockPath(state);
        if (path == null || path.equals("tinted_glass")) {
            return false;
        }
        return path.equals("glass")
                || path.endsWith("_stained_glass")
                || path.equals("glass_pane")
                || path.endsWith("_stained_glass_pane");
    }

    /** 玻璃的染色（0xRRGGBB，已拉满亮度）；普通玻璃返回白色。 */
    private static int tintOf(BlockState state) {
        String path = blockPath(state);
        if (path == null) {
            return WHITE;
        }
        int stained = path.indexOf("_stained_");
        if (stained < 0) {
            return WHITE;
        }
        DyeColor dye = DyeColor.byName(path.substring(0, stained), DyeColor.WHITE);
        return normalizeTint(dye.getTextureDiffuseColor());
    }

    private static String blockPath(BlockState state) {
        Identifier id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (id == null || !Identifier.DEFAULT_NAMESPACE.equals(id.getNamespace())) {
            return null;
        }
        return id.getPath();
    }

    /** 把染色拉满亮度（最大通道 = 255），避免深色玻璃把光柱压暗。 */
    private static int normalizeTint(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        int max = Math.max(r, Math.max(g, b));
        if (max <= 0) {
            return WHITE;
        }
        return ((r * 255 / max) << 16) | ((g * 255 / max) << 8) | (b * 255 / max);
    }

    /** 两层玻璃的颜色相乘（RGB 各通道相乘后重新拉满亮度）。 */
    private static int multiplyTint(int a, int b) {
        int r = ((a >> 16) & 0xFF) * ((b >> 16) & 0xFF) / 255;
        int g = ((a >> 8) & 0xFF) * ((b >> 8) & 0xFF) / 255;
        int bl = (a & 0xFF) * (b & 0xFF) / 255;
        int max = Math.max(r, Math.max(g, bl));
        if (max <= 0) {
            return WHITE;
        }
        return ((r * 255 / max) << 16) | ((g * 255 / max) << 8) | (bl * 255 / max);
    }

    /**
     * 一个扇区的裁剪结果。
     *
     * @param length   轴向可画长度（格）；玻璃不算遮挡，只有不透光方块/射程才会截断
     * @param crossings 玻璃交界面的轴向位置（升序、都 &lt; {@code length}）
     * @param colors   每段颜色 {@code 0xRRGGBB}；长度 = {@code crossings.length + 1}
     *                 （第 i 段是 {@code crossings[i-1]} 到 {@code crossings[i]}）
     */
    public record Sector(float length, float[] crossings, int[] colors) {
    }

    /** 某盏灯一次采样的结果：N 个扇区 + 生成时的射程/张角/段数（任一变了就作废）。 */
    private record Entry(Sector[] sectors, float range, float angleDeg, int segments) {
    }
}
