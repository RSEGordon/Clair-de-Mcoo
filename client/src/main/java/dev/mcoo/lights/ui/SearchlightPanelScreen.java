package dev.mcoo.lights.ui;

import dev.hiore.adapter262.HiOreHost;
import dev.hiore.components.ComponentContext;
import dev.hiore.components.ControlSize;
import dev.hiore.components.LabelOverflow;
import dev.hiore.components.LiteralText;
import dev.hiore.components.OreBox;
import dev.hiore.components.OreButton;
import dev.hiore.components.OreLabel;
import dev.hiore.components.OreSegmentedControl;
import dev.hiore.components.OreSlider;
import dev.hiore.components.OreToggle;
import dev.hiore.components.OreWidget;
import dev.hiore.components.Orientation;
import dev.hiore.components.SliderMode;
import dev.hiore.components.IWidgetFactory;
import dev.hiore.components.platform.IText;
import dev.hiore.components.scene.SceneModel;
import dev.hiore.theme.ButtonVariant;
import dev.hiore.theme.OreTheme;
import dev.hiore.theme.SizeToken;
import dev.hiore.theme.Space;
import dev.hiore.theme.TypeRole;
import dev.mcoo.lights.McooLightsClient;
import dev.mcoo.lights.client.BeamConfigStore;
import dev.mcoo.lights.client.SearchlightCone;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;

/**
 * 25 号探照灯控制面板（HiOre）。
 *
 * <p><b>用的是低层 widget API</b>（{@link SceneModel} 公开构造器 + {@link OreBox}/{@link OreButton}），
 * 不是 SceneBuilder DSL：DSL 的 button 只能作为场景直接子项才撑满宽度，放进 row/group/box 都会塌成
 * ~0 宽（26.46.57 / 26.52.60 实测；作者的 demo 模组也是这样用低层 API 写"一行多个按钮"的）。</p>
 *
 * <p>按钮不直接改实体，而是发 {@code /trigger airport.ui set <id>}：数据包 {@code tick} 里轮询
 * 这个 trigger 计分板，按玩家身边最近的探照灯交互箱执行动作并清零。这样非 OP 玩家也能用，
 * 服务端不需要装模组。**张角/射程/亮度不同**：它们只影响客户端渲染，是全服共享的灯参数——面板分别发
 * {@code /trigger airport.range} + {@code airport.fov}（合成 {@code mcoo_beam} 总线）和
 * {@code airport.beamlight}（{@code mcoo_beam_light} 亮度总线，D63），所有客户端读同一份。</p>
 *
 * <p><b>布局</b>：左列标签固定 {@link #LABEL_W}，右侧控件（开关/按钮/滑条/分段选择）从同一 x 开始、到同一右边距结束；
 * 面板尺寸 {@code 320×180}（七行：电源 / 转向 / 俯仰 / 张角 / 射程 / 亮度 / 完成；HiOre 公开构造器只有 SizeToken
 * 高度，这里用包私有 float 构造器精确指定，失败时回退 320×200）。**26.12.19 起张角/射程不再有注释行**（全服共享后
 * 不需要解释）。<b>俯仰 7 档、张角 4 档、射程与亮度无极</b>：离散档位用 {@link OreSegmentedControl}
 * （无 onChanged 回调，屏幕 tick 轮询），射程/亮度用滑条。</p>
 */
public final class SearchlightPanelScreen extends Screen {
    private static final int ACTION_TOGGLE = 1;
    private static final int ACTION_ROTATE_CW = 2;
    private static final int ACTION_ROTATE_CCW = 3;
    /** 俯仰直接设档：10..16 = -45° / -30° / -15° / 0° / +15° / +30° / +45°。 */
    private static final int ACTION_TILT_BASE = 10;
    /** 俯仰档位（-45° .. +45°，每 15° 一档），与数据包 airport_ptilt_* 一一对应。 */
    private static final float[] TILT_DEGREES = {-45f, -30f, -15f, 0f, 15f, 30f, 45f};

    /** 张角四档（外锥全角，度）。 */
    private static final float[] CONE_ANGLES = {15f, 30f, 45f, 60f};
    private static final float RANGE_MIN = 10f;
    private static final float RANGE_MAX = 200f;
    /** 光束亮度百分比（100 = 原效果），全服共享（D63）。 */
    private static final float BRIGHTNESS_MIN = 10f;
    private static final float BRIGHTNESS_MAX = 150f;

    /** 面板尺寸：左右/上下留白 SM(8)，行距 XS(4)。 */
    private static final float PANEL_W = 320f;
    private static final float PANEL_H = 180f;
    /** 内容宽 = 320 - 左右 padding(SM=8) × 2。 */
    private static final float CONTENT_W = PANEL_W - 2 * 8f;
    /** 左列标签宽（三行滑条共用，保证右侧控件起点一致）。 */
    private static final float LABEL_W = 88f;
    /** 右列控件宽：滑条占满，两个转向按钮各一半。 */
    private static final float CONTROL_W = CONTENT_W - LABEL_W - 4f;
    private static final float ROW_H = 20f;
    /** 两个转向按钮并排：控件列宽减去中间 4px 间距后对半。 */
    private static final float ROTATE_BTN_W = (CONTROL_W - 4f) / 2f;
    /**
     * 开关宽度：HiOre 的 {@code OreToggle} 绘制时按 {@code TAB_HEIGHT_LG}(28) 居中
     * （{@code x = bounds.x + (width - 28) / 2}），控件本身比 28 宽会让开关整体内缩、
     * 右边缘对不齐滑条；显式设成 28 才能让它的右边缘落在行右边缘。
     */
    private static final float TOGGLE_W = SizeToken.TAB_HEIGHT_LG.value();

    private final int boxEntityId;
    private net.minecraft.core.BlockPos lampPos;
    private boolean lampOn = true;
    private int tiltIndex = 3;
    private int coneIndex = 0;
    private int rangeBlocks = 100;
    private int brightnessPercent = 100;
    private OreSegmentedControl tiltControl;
    private OreSegmentedControl coneControl;
    private OreLabel rangeLabel;
    private OreLabel brightnessLabel;

    /** 共享值的防抖：改完停手这么多 tick 才发 trigger（拖滑条时不刷命令反馈）。 */
    private static final int BEAM_DEBOUNCE_TICKS = 10;
    /** 射程/张角（mcoo_beam 总线）与亮度（mcoo_beam_light 总线）是两条独立通道，各自防抖。 */
    private boolean beamDirty;
    private int beamStableTicks;
    private boolean lightDirty;
    private int lightStableTicks;

    public SearchlightPanelScreen(int boxEntityId) {
        super(Component.literal("光束灯控制"));
        this.boxEntityId = boxEntityId;
    }

    @Override
    protected void init() {
        resolveLampPos();
        // 面板打开时立刻读一次"这一格"的交互箱：拿到的是数据包写进去的全服共享值（D61）。
        if (this.lampPos != null && this.minecraft != null && this.minecraft.level != null) {
            BeamConfigStore.refreshAt(this.minecraft.level, this.lampPos);
        }
        readLampState();
        // 射程/张角都从该灯的共享配置读一次；行顺序 = 俯仰 → 张角 → 射程（26.12.16 对调张角/射程）。
        BeamConfigStore.BeamConfig beamConfig = SearchlightCone.configFor(this.lampPos);
        this.rangeBlocks = Math.round(beamConfig.range());
        this.coneIndex = nearestConeIndex(beamConfig.angleDeg());
        this.brightnessPercent = Math.round(beamConfig.brightness());
        List<IWidgetFactory<? extends OreWidget>> widgets = new ArrayList<>();
        widgets.add(this::powerRow);
        widgets.add(this::rotateRow);
        widgets.add(this::tiltRow);
        widgets.add(this::coneRow);
        widgets.add(this::rangeRow);
        widgets.add(this::brightnessRow);
        widgets.add(context -> button(context, "完成", ButtonVariant.PRIMARY, CONTENT_W, this::onClose));
        HiOreHost.mount(this, sceneModel(widgets));
    }

    /**
     * `OreSegmentedControl` 没有 onChanged 回调：每 tick 轮询选中项，变化才处理。
     * 俯仰走 {@code /trigger airport.ui set 10..16}；张角/射程走共享通道
     * （{@link #applyBeamConfig()} 先乐观写本机，停手后 {@code /trigger airport.range|airport.fov}）。
     */
    @Override
    public void tick() {
        super.tick();
        if (this.tiltControl != null) {
            int index = this.tiltControl.selected();
            if (index != this.tiltIndex) {
                this.tiltIndex = index;
                trigger(ACTION_TILT_BASE + index);
            }
        }
        if (this.coneControl != null) {
            int index = this.coneControl.selected();
            if (index != this.coneIndex) {
                this.coneIndex = index;
                applyBeamConfig();
            }
        }
        flushBeamIfIdle();
        flushLightIfIdle();
    }

    /** 关面板（完成 / Esc）时把还没发出去的共享值补发一次，避免"改完直接关"丢掉改动。 */
    @Override
    public void removed() {
        flushBeam();
        flushLight();
        super.removed();
    }

    /**
     * HiOre 公开构造器只接受 {@link SizeToken}（高度没有 156 这种值），所以用包私有 float 构造器
     * 精确给出面板尺寸；失败时回退到公开 token（320×200，内容不会被裁掉）。
     */
    private static SceneModel sceneModel(List<IWidgetFactory<? extends OreWidget>> widgets) {
        try {
            Constructor<SceneModel> constructor = SceneModel.class.getDeclaredConstructor(
                    float.class, float.class, OreTheme.class, Space.class, Space.class, List.class);
            constructor.setAccessible(true);
            return constructor.newInstance(PANEL_W, PANEL_H, PanelTheme.DARK_GLOW, Space.SM, Space.XS, widgets);
        } catch (Throwable throwable) {
            McooLightsClient.LOGGER.warn("探照灯面板自定义尺寸不可用，回退 320×200", throwable);
            return new SceneModel(SizeToken.MODAL_W_MD, SizeToken.TOOLTIP_MAX_WIDTH, PanelTheme.DARK_GLOW,
                    Space.SM, Space.XS, widgets);
        }
    }

    /** 交互箱在灯的方块内，`blockPosition()` 与同格灯罩一致，所以用它当"这盏灯"的坐标。 */
    private void resolveLampPos() {
        if (this.minecraft == null || this.minecraft.level == null) {
            return;
        }
        Entity box = this.minecraft.level.getEntity(this.boxEntityId);
        if (box != null) {
            this.lampPos = box.blockPosition();
        }
    }

    /** 「电源」标签 + 右侧拨动开关（开关右边缘与滑条右边缘对齐）。 */
    private OreBox powerRow(ComponentContext context) {
        OreBox row = row(context);
        row.style().justifyContent(dev.hiore.layout.LayoutStyle.Justify.SPACE_BETWEEN);
        OreToggle toggle = new OreToggle(context);
        toggle.setOn(this.lampOn);
        toggle.setOnChanged(on -> trigger(ACTION_TOGGLE));
        toggle.style().width(TOGGLE_W);
        row.addChild(label(context, "电源", LABEL_W));
        row.addChild(toggle);
        return row;
    }

    /** 「转向」标签 + 两个并排按钮：左「逆时针旋转」、右「顺时针旋转」。 */
    private OreBox rotateRow(ComponentContext context) {
        OreBox row = row(context);
        row.addChild(label(context, "转向", LABEL_W));
        row.addChild(button(context, "逆时针旋转", ButtonVariant.SECONDARY, ROTATE_BTN_W,
                () -> trigger(ACTION_ROTATE_CCW)));
        row.addChild(button(context, "顺时针旋转", ButtonVariant.SECONDARY, ROTATE_BTN_W,
                () -> trigger(ACTION_ROTATE_CW)));
        return row;
    }

    /** 「俯仰」标签 + 7 档分段按钮（-45°..+45°，每 15° 一档），选中即发 trigger。 */
    private OreBox tiltRow(ComponentContext context) {
        OreBox row = row(context);
        row.addChild(label(context, "俯仰", LABEL_W));
        List<IText> labels = new ArrayList<>();
        for (float degree : TILT_DEGREES) {
            labels.add(new LiteralText(degreeLabel(degree)));
        }
        OreSegmentedControl control = new OreSegmentedControl(context, Orientation.HORIZONTAL, labels);
        control.style().width(CONTROL_W).height(ROW_H);
        this.tiltIndex = Math.max(0, Math.min(TILT_DEGREES.length - 1, this.tiltIndex));
        control.select(this.tiltIndex);
        this.tiltControl = control;
        row.addChild(control);
        return row;
    }

    /** 「射程：100 格」标签 + 滑条（10..200 格，无极）。 */
    private OreBox rangeRow(ComponentContext context) {
        OreBox row = row(context);
        OreLabel value = label(context, rangeLabel(), LABEL_W);
        this.rangeLabel = value;
        OreSlider slider = new OreSlider(context, SliderMode.CONTINUOUS);
        slider.setValue((this.rangeBlocks - RANGE_MIN) / (RANGE_MAX - RANGE_MIN));
        slider.setOnChanged(v -> {
            int blocks = Math.round(RANGE_MIN + v * (RANGE_MAX - RANGE_MIN));
            blocks = Math.max((int) RANGE_MIN, Math.min((int) RANGE_MAX, blocks));
            if (blocks == this.rangeBlocks) {
                return;
            }
            this.rangeBlocks = blocks;
            slider.setValue((blocks - RANGE_MIN) / (RANGE_MAX - RANGE_MIN));
            if (this.rangeLabel != null) {
                this.rangeLabel.setText(new LiteralText(rangeLabel()));
            }
            applyBeamConfig();
        });
        slider.style().width(CONTROL_W);
        row.addChild(value);
        row.addChild(slider);
        return row;
    }

    /** 「亮度：100%」标签 + 滑条（10..150%，无极；100 = 原效果，全服共享）。 */
    private OreBox brightnessRow(ComponentContext context) {
        OreBox row = row(context);
        OreLabel value = label(context, brightnessLabel(), LABEL_W);
        this.brightnessLabel = value;
        OreSlider slider = new OreSlider(context, SliderMode.CONTINUOUS);
        slider.setValue((this.brightnessPercent - BRIGHTNESS_MIN) / (BRIGHTNESS_MAX - BRIGHTNESS_MIN));
        slider.setOnChanged(v -> {
            int percent = Math.round(BRIGHTNESS_MIN + v * (BRIGHTNESS_MAX - BRIGHTNESS_MIN));
            percent = Math.max((int) BRIGHTNESS_MIN, Math.min((int) BRIGHTNESS_MAX, percent));
            if (percent == this.brightnessPercent) {
                return;
            }
            this.brightnessPercent = percent;
            slider.setValue((percent - BRIGHTNESS_MIN) / (BRIGHTNESS_MAX - BRIGHTNESS_MIN));
            if (this.brightnessLabel != null) {
                this.brightnessLabel.setText(new LiteralText(brightnessLabel()));
            }
            applyLightConfig();
        });
        slider.style().width(CONTROL_W);
        row.addChild(value);
        row.addChild(slider);
        return row;
    }

    /** 「张角」标签 + 4 档分段按钮（15/30/45/60°，外锥全角），选中即写全服共享值。 */
    private OreBox coneRow(ComponentContext context) {
        OreBox row = row(context);
        row.addChild(label(context, "张角", LABEL_W));
        List<IText> labels = new ArrayList<>();
        for (float degree : CONE_ANGLES) {
            labels.add(new LiteralText((int) degree + "°"));
        }
        OreSegmentedControl control = new OreSegmentedControl(context, Orientation.HORIZONTAL, labels);
        control.style().width(CONTROL_W).height(ROW_H);
        control.select(this.coneIndex);
        this.coneControl = control;
        row.addChild(control);
        return row;
    }

    private String rangeLabel() {
        return "射程：" + this.rangeBlocks + " 格";
    }

    private String brightnessLabel() {
        return "亮度：" + this.brightnessPercent + "%";
    }

    /** 分段按钮的显示文本：整数 + 度符号，正数带 +（0° 不带）。 */
    private static String degreeLabel(float degree) {
        int value = (int) degree;
        return (value > 0 ? "+" : "") + value + "°";
    }

    private static int nearestConeIndex(float angle) {
        int best = 0;
        float bestDiff = Float.MAX_VALUE;
        for (int i = 0; i < CONE_ANGLES.length; i++) {
            float diff = Math.abs(CONE_ANGLES[i] - angle);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = i;
            }
        }
        return best;
    }

    private static OreBox row(ComponentContext context) {
        OreBox row = new OreBox(context);
        row.style().width(CONTENT_W).height(ROW_H)
                .direction(dev.hiore.layout.LayoutStyle.Direction.ROW)
                .alignItems(dev.hiore.layout.LayoutStyle.Align.CENTER)
                .gap(4f);
        return row;
    }

    private static OreLabel label(ComponentContext context, String text, float width) {
        OreLabel label = new OreLabel(context, new LiteralText(text), TypeRole.BODY,
                LabelOverflow.CLIP, (int) width);
        label.style().width(width);
        return label;
    }

    private static OreButton button(ComponentContext context, String text, ButtonVariant variant,
                                    float width, Runnable action) {
        OreButton button = new OreButton(context, variant, ControlSize.MD, new LiteralText(text), action);
        button.style().width(width);
        return button;
    }

    /** 从被点的交互箱找**同一格**的灯罩，读亮度/俯仰，给拨动开关和分段按钮用。
     *
     * <p>箱子召在灯的方块角（~0.5 + 高度偏移），灯罩 display 的位置也在同一个方块角，
     * 所以用 blockPosition 相等来认本灯的灯罩；不能只按包围盒半径找——相邻灯只隔 1 格，
     * 半径 2.5 会把邻居的灯罩也圈进来，取到谁取决于实体列表顺序（多灯时状态会串）。</p>
     */
    private void readLampState() {
        try {
            if (this.minecraft == null || this.minecraft.level == null) {
                return;
            }
            Entity box = this.minecraft.level.getEntity(this.boxEntityId);
            if (box == null) {
                return;
            }
            BlockPos lampPos = box.blockPosition();
            Display.BlockDisplay best = null;
            Display.BlockDisplay nearest = null;
            double bestDist = Double.MAX_VALUE;
            double nearestDist = Double.MAX_VALUE;
            for (Display.BlockDisplay display : this.minecraft.level.getEntitiesOfClass(
                    Display.BlockDisplay.class, new AABB(lampPos).inflate(2.5))) {
                if (SearchlightCone.extract(display) == null) {
                    continue;
                }
                double dist = display.position().distanceToSqr(box.position());
                if (dist < nearestDist) {
                    nearestDist = dist;
                    nearest = display;
                }
                if (display.blockPosition().equals(lampPos) && dist < bestDist) {
                    bestDist = dist;
                    best = display;
                }
            }
            // 同格优先；万一灯的方块角对不上（旧存档/手工摆的），退回最近的灯罩
            if (best == null) {
                best = nearest;
            }
            if (best == null) {
                return;
            }
            SearchlightCone.BeamState beam = SearchlightCone.extract(best);
            if (beam == null) {
                return;
            }
            double pitch = Math.toDegrees(Math.asin(Math.max(-1.0, Math.min(1.0, beam.direction().y))));
            this.lampOn = beam.on();
            int index = (int) Math.round(pitch / 15.0) + 3;
            this.tiltIndex = Math.max(0, Math.min(TILT_DEGREES.length - 1, index));
        } catch (Throwable throwable) {
            // 面板显示不能因为读状态失败而崩
        }
    }

    /**
     * 面板内部改张角/射程：先乐观写本机缓存（光柱立刻按新参数画），再排队把共享值发给服务端。
     * 真正的权威值是数据包写进交互箱 {@code CustomName} 的那份，所有客户端都读它（D61）。
     */
    private void applyBeamConfig() {
        SearchlightCone.setConfig(this.lampPos, this.rangeBlocks, CONE_ANGLES[this.coneIndex],
                this.brightnessPercent);
        this.beamDirty = true;
        this.beamStableTicks = 0;
    }

    /** 面板内部改亮度：乐观写本机 + 排队发给服务端（走独立的 {@code airport.beamlight} 通道，D63）。 */
    private void applyLightConfig() {
        SearchlightCone.setConfig(this.lampPos, this.rangeBlocks, CONE_ANGLES[this.coneIndex],
                this.brightnessPercent);
        this.lightDirty = true;
        this.lightStableTicks = 0;
    }

    /** 改完停手 {@value #BEAM_DEBOUNCE_TICKS} tick 才发：滑条拖动期间只写本机，不发命令。 */
    private void flushBeamIfIdle() {
        if (!this.beamDirty) {
            return;
        }
        if (++this.beamStableTicks < BEAM_DEBOUNCE_TICKS) {
            return;
        }
        flushBeam();
    }

    /** 亮度也是拖完停手才发（同一条 10 tick 防抖，独立计数）。 */
    private void flushLightIfIdle() {
        if (!this.lightDirty) {
            return;
        }
        if (++this.lightStableTicks < BEAM_DEBOUNCE_TICKS) {
            return;
        }
        flushLight();
    }

    /** 把当前张角/射程发给服务端（两个分数一起发，数据包合成一条 {@code mcoo_beam} 共享值）。
     *
     * <p><b>顺序不能反</b>：先 fov 再 range。数据包只按 {@code airport.range} 触发，fov 单独到达时
     * 不会被消费；两条命令万一跨 tick（极少数情况）也只会晚一拍，不会把张角丢掉。</p>
     */
    private void flushBeam() {
        if (!this.beamDirty) {
            return;
        }
        this.beamDirty = false;
        this.beamStableTicks = 0;
        if (this.minecraft == null || this.minecraft.player == null) {
            return;
        }
        int angle = (int) CONE_ANGLES[this.coneIndex];
        this.minecraft.player.connection.sendCommand("trigger airport.fov set " + angle);
        this.minecraft.player.connection.sendCommand("trigger airport.range set " + this.rangeBlocks);
    }

    /** 把当前亮度百分比发给服务端（数据包写进 {@code mcoo_beam_light} 亮度总线）。 */
    private void flushLight() {
        if (!this.lightDirty) {
            return;
        }
        this.lightDirty = false;
        this.lightStableTicks = 0;
        if (this.minecraft == null || this.minecraft.player == null) {
            return;
        }
        this.minecraft.player.connection.sendCommand("trigger airport.beamlight set " + this.brightnessPercent);
    }

    private void trigger(int action) {
        if (this.minecraft == null || this.minecraft.player == null) {
            return;
        }
        this.minecraft.player.connection.sendCommand("trigger airport.ui set " + action);
    }
}
