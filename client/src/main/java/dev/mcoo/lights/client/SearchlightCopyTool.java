package dev.mcoo.lights.client;

import dev.mcoo.lights.McooLightsClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Interaction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 客户端「灯光参数复制器」——紫水晶碎片经铁砧改名为 {@value #TOOL_NAME} 后，
 * <b>潜行 + 左键</b>一盏光束灯 = 复制参数，<b>普通左键</b>另一盏 = 覆盖粘贴。
 *
 * <p>只做在客户端模组里（没装模组既看不到光柱也没有面板，这个工具对纯原版玩家没有意义）；
 * 服务端权威执行仍走数据包 trigger：</p>
 *
 * <ul>
 *   <li>张角/射程 → {@code /trigger airport.fov} + {@code airport.range}（<b>先 fov 后 range</b>，D61）；</li>
 *   <li>亮度 → {@code /trigger airport.beamlight}（D63）；</li>
 *   <li>俯仰 → {@code /trigger airport.ui set 10..16}（现有 7 档直设）；</li>
 *   <li>绝对朝向 → {@code /trigger airport.dir set 1..16}（D65 新增）；</li>
 *   <li>绝对电源 → {@code /trigger airport.power set 1/2}（D65 新增，1=开 / 2=关）。</li>
 * </ul>
 *
 * <p>复制范围是"整灯可见参数"：张角 / 射程 / 亮度 / 绝对朝向 / 俯仰 / 开关。红石锁定状态
 * 客户端读不到，不复制也不碰（服务端红石优先）。剪贴板只存内存，重启客户端丢失。</p>
 */
public final class SearchlightCopyTool {
    /** 工具名（铁砧改名的精确文本）。 */
    public static final String TOOL_NAME = "灯光参数复制器";
    /** 同格反查灯罩时的包围盒余量（灯罩 position 在方块角，blockPosition 与交互箱同格）。 */
    private static final double LAMP_SEARCH_INFLATE = 1.0;
    /** 俯仰 7 档：索引 0..6 = -45°..+45°。 */
    private static final int TILT_MIDDLE = 3;
    private static final int TILT_COUNT = 7;
    /** 与服务端 airport.dir 的 1..16 对应：档位 0..15。 */
    private static final int DIR_COUNT = 16;
    /** 每档 22.5°。 */
    private static final double DIR_STEP_DEGREES = 360.0 / DIR_COUNT;

    /** 内存剪贴板（一次一份，覆盖式）。 */
    private static Snapshot clipboard;
    /** 本次按住攻击是否已经处理过（按住左键会每 tick 调 attack，必须只处理一次）。 */
    private static boolean attackHandled;
    private static boolean failureLogged;
    private static boolean toolAnnounced;

    private SearchlightCopyTool() {
    }

    /** 命中的灯：方块坐标 + 灯罩实体 + 读到的光束状态。 */
    public record Lamp(BlockPos pos, Display.BlockDisplay lens, SearchlightCone.BeamState beam) {
    }

    /** 整灯快照：方向档 / 俯仰档 / 开关 / 射程 / 张角 / 亮度。 */
    public record Snapshot(int dir, int tilt, boolean on, int range, int angle, int brightness) {
        String summary() {
            int pitch = (this.tilt - TILT_MIDDLE) * 15;
            String pitchText = (pitch > 0 ? "+" : "") + pitch + "°";
            return this.angle + "°/" + this.range + "格/" + this.brightness + "%"
                    + " 朝向" + halfDegrees(this.dir * DIR_STEP_DEGREES) + "°"
                    + " 俯仰" + pitchText + " " + (this.on ? "开" : "关");
        }
    }

    /** 工具判定：紫水晶碎片 + `custom_name` 精确等于「灯光参数复制器」。
     *
     * <p>命令/存档可能把 `custom_name` 写成字符串形式的 JSON 文本组件
     * （`'{"text":"灯光参数复制器"}'`），此时 `getString()` 拿到的是整段 JSON；
     * 这里同时兼容两种存法（铁砧改名是普通文本）。</p>
     */
    public static boolean isTool(ItemStack stack) {
        if (stack == null || stack.isEmpty() || stack.getItem() != Items.AMETHYST_SHARD) {
            return false;
        }
        Component name = stack.get(DataComponents.CUSTOM_NAME);
        if (name == null) {
            return false;
        }
        String text = name.getString().trim();
        if (TOOL_NAME.equals(text)) {
            return true;
        }
        return text.startsWith("{") && text.endsWith("}") && text.contains(TOOL_NAME);
    }

    /** 主手优先、副手其次；都不是工具返回 null。 */
    public static ItemStack heldTool(LocalPlayer player) {
        ItemStack main = player.getMainHandItem();
        if (isTool(main)) {
            announceTool();
            return main;
        }
        ItemStack off = player.getOffhandItem();
        if (isTool(off)) {
            announceTool();
            return off;
        }
        return null;
    }

    private static void announceTool() {
        if (!toolAnnounced) {
            toolAnnounced = true;
            McooLightsClient.LOGGER.info("灯光参数复制器已识别（紫水晶碎片 + 自定义名）");
        }
    }

    /**
     * 从被左键的实体反查"这盏灯"：直接命中灯罩最好；否则按 `blockPosition` 找同格的灯罩
     * （瞄准底座交互箱、灯鼓、后盖都算）。只接受 Interaction / Display，避免误伤同格的其它实体。
     */
    public static Lamp findLamp(ClientLevel level, Entity hit) {
        if (!(hit instanceof Interaction) && !(hit instanceof Display)) {
            return null;
        }
        BlockPos pos = hit.blockPosition();
        if (hit instanceof Display.BlockDisplay display) {
            SearchlightCone.BeamState beam = SearchlightCone.extract(display);
            if (beam != null) {
                return new Lamp(display.blockPosition(), display, beam);
            }
        }
        Display.BlockDisplay best = null;
        SearchlightCone.BeamState bestBeam = null;
        double bestDistance = Double.MAX_VALUE;
        for (Display.BlockDisplay display : level.getEntitiesOfClass(
                Display.BlockDisplay.class, new AABB(pos).inflate(LAMP_SEARCH_INFLATE))) {
            if (!display.blockPosition().equals(pos)) {
                continue;
            }
            SearchlightCone.BeamState beam = SearchlightCone.extract(display);
            if (beam == null) {
                continue;
            }
            double distance = display.position().distanceToSqr(hit.position());
            if (distance < bestDistance) {
                bestDistance = distance;
                best = display;
                bestBeam = beam;
            }
        }
        return best == null ? null : new Lamp(pos, best, bestBeam);
    }

    /** 本次按住攻击是否已处理（由 {@link #markAttackHandled()} / {@link #tick} 维护）。 */
    public static boolean attackHandled() {
        return attackHandled;
    }

    public static void markAttackHandled() {
        attackHandled = true;
    }

    /** 客户端每 tick：松开攻击键后清掉"本次按住已处理"标记，下一次按下才能再复制/粘贴。 */
    public static void tick(Minecraft minecraft) {
        if (minecraft.options == null || !minecraft.options.keyAttack.isDown()) {
            attackHandled = false;
        }
    }

    /** 潜行左键：读整灯参数存进内存剪贴板。 */
    public static void copy(Lamp lamp) {
        try {
            ClientLevel level = Minecraft.getInstance().level;
            if (level == null) {
                return;
            }
            BeamConfigStore.refreshAt(level, lamp.pos());
            SearchlightCone.BeamState beam = SearchlightCone.extract(lamp.lens());
            if (beam == null) {
                actionBar("目标不是光束灯");
                return;
            }
            BeamConfigStore.BeamConfig config = SearchlightCone.configFor(lamp.pos());
            Snapshot snapshot = new Snapshot(
                    dirIndex(beam.direction()),
                    tiltIndex(beam.direction()),
                    beam.on(),
                    Math.round(config.range()),
                    Math.round(config.angleDeg()),
                    Math.round(config.brightness()));
            clipboard = snapshot;
            McooLightsClient.LOGGER.info("复制光束灯 {}：{}", lamp.pos(), snapshot.summary());
            actionBar("已复制 " + snapshot.summary());
        } catch (Throwable throwable) {
            fail("复制", throwable);
        }
    }

    /** 普通左键：把内存剪贴板覆盖到目标灯（只发与目标不同的字段，减少 /trigger 聊天反馈）。 */
    public static void paste(Lamp lamp) {
        if (clipboard == null) {
            actionBar("剪贴板为空：潜行 + 左键复制一盏光束灯");
            return;
        }
        try {
            Minecraft minecraft = Minecraft.getInstance();
            LocalPlayer player = minecraft.player;
            ClientLevel level = minecraft.level;
            if (player == null || level == null) {
                return;
            }
            BeamConfigStore.refreshAt(level, lamp.pos());
            SearchlightCone.BeamState beam = SearchlightCone.extract(lamp.lens());
            if (beam == null) {
                actionBar("目标不是光束灯");
                return;
            }
            BeamConfigStore.BeamConfig config = SearchlightCone.configFor(lamp.pos());
            int targetDir = dirIndex(beam.direction());
            int targetTilt = tiltIndex(beam.direction());
            int targetRange = Math.round(config.range());
            int targetAngle = Math.round(config.angleDeg());
            int targetBrightness = Math.round(config.brightness());

            List<String> commands = new ArrayList<>(6);
            if (clipboard.dir() != targetDir) {
                commands.add("trigger airport.dir set " + (clipboard.dir() + 1));
            }
            if (clipboard.tilt() != targetTilt) {
                commands.add("trigger airport.ui set " + (10 + clipboard.tilt()));
            }
            if (clipboard.on() != beam.on()) {
                commands.add("trigger airport.power set " + (clipboard.on() ? 1 : 2));
            }
            if (clipboard.range() != targetRange || clipboard.angle() != targetAngle) {
                // 顺序不能反：数据包只按 airport.range 触发，fov 单独到达时不会被消费（D61）。
                commands.add("trigger airport.fov set " + clipboard.angle());
                commands.add("trigger airport.range set " + clipboard.range());
            }
            if (clipboard.brightness() != targetBrightness) {
                commands.add("trigger airport.beamlight set " + clipboard.brightness());
            }
            for (String command : commands) {
                player.connection.sendCommand(command);
            }
            McooLightsClient.LOGGER.info("粘贴光束灯 {}：{}（发 {} 条 trigger）",
                    lamp.pos(), clipboard.summary(), commands.size());
            actionBar(commands.isEmpty() ? "已粘贴（数值相同）" : "已粘贴 " + clipboard.summary());
        } catch (Throwable throwable) {
            fail("粘贴", throwable);
        }
    }

    /** 水平方向向量 → 0..15 档（0 = 南 / yaw 0°，每档 22.5°，与 airport_dir_* 一致）。 */
    static int dirIndex(Vector3f direction) {
        double yaw = Math.toDegrees(Math.atan2(-direction.x(), direction.z()));
        if (yaw < 0) {
            yaw += 360.0;
        }
        return ((int) Math.round(yaw / DIR_STEP_DEGREES)) % DIR_COUNT;
    }

    /** 世界俯仰角 → 0..6 档（0 = -45°，3 = 0°，6 = +45°；地面/吊装同一标签同一世界角度）。 */
    static int tiltIndex(Vector3f direction) {
        double pitch = Math.toDegrees(Math.asin(Math.max(-1.0, Math.min(1.0, direction.y()))));
        int index = (int) Math.round(pitch / 15.0) + TILT_MIDDLE;
        return Math.max(0, Math.min(TILT_COUNT - 1, index));
    }

    private static String halfDegrees(double degrees) {
        if (Math.abs(degrees - Math.rint(degrees)) < 1.0e-6) {
            return Integer.toString((int) Math.rint(degrees));
        }
        return String.format(Locale.ROOT, "%.1f", degrees);
    }

    private static void actionBar(String text) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.gui != null && minecraft.gui.hud != null) {
            minecraft.gui.hud.setOverlayMessage(Component.literal(text), false);
        }
    }

    private static void fail(String action, Throwable throwable) {
        if (!failureLogged) {
            failureLogged = true;
            McooLightsClient.LOGGER.error("灯光参数复制器{}失败（后续相同错误不再记录）", action, throwable);
        }
        actionBar(action + "失败：看客户端日志");
    }
}
