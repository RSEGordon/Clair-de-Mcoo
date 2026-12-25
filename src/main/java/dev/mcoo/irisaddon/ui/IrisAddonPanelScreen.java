package dev.mcoo.irisaddon.ui;

import dev.hiore.adapter262.HiOreHost;
import dev.hiore.api.FitPolicy;
import dev.hiore.components.ComponentContext;
import dev.hiore.components.ControlSize;
import dev.hiore.components.LabelOverflow;
import dev.hiore.components.LiteralText;
import dev.hiore.components.OreBox;
import dev.hiore.components.OreButton;
import dev.hiore.components.OreIconButton;
import dev.hiore.components.OreIcons;
import dev.hiore.components.OreLabel;
import dev.hiore.components.OreSegmentedControl;
import dev.hiore.components.OreSlider;
import dev.hiore.components.OreTabs;
import dev.hiore.components.OreToggle;
import dev.hiore.components.OreWidget;
import dev.hiore.components.Orientation;
import dev.hiore.components.SliderMode;
import dev.hiore.components.TextAlign;
import dev.hiore.components.platform.IText;
import dev.hiore.components.scene.SceneModel;
import dev.hiore.theme.ButtonVariant;
import dev.hiore.theme.OreTheme;
import dev.hiore.theme.SizeToken;
import dev.hiore.theme.Space;
import dev.hiore.theme.TypeRole;
import dev.mcoo.irisaddon.IrisAddonConfig;
import dev.mcoo.irisaddon.IrisCompat;
import dev.mcoo.irisaddon.McooLightIrisAddon;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Clair de Mcoo 的 HiOre 实时可视化配置面板（v2.2.0 重构版）。
 *
 * <p><b>架构</b>：顶部常驻「性能档位条（Potato / Low / Med / High / Ultra / 自定义 + 存为自定义）」，
 * 下方 7 个清晰分页（光束 / 高级 / 光晕 / 星芒 / 飞机 / 地面 / 关于），高级光效按类别分组并提供
 * 一键整类开关与快捷模式按钮。</p>
 */
public final class IrisAddonPanelScreen extends Screen {
    private static final float PANEL_W = 472f;
    private static final int PANEL_H = 374;
    private static final int COMPACT_H = 326;
    private static final float PADDING = Space.SM.value();
    private static final float CONTENT_W = PANEL_W - 2 * PADDING;
    private static final float TITLE_H = 20f;
    private static final float PRESET_H = 18f;
    private static final float TAB_H = SizeToken.TAB_HEIGHT.value();
    private static final float ROW_H = 16f;
    private static final float COMPACT_ROW_H = 16f;
    private int guiScale;
    private float panelHeight, pageHeight, bodyHeight, rowGap;
    private static final float SECTION_H = 12f;
    private static final float NOTE_H = 12f;
    private static final float MENU_ICON = 18f;
    private static final float TITLE_W = 165f;
    private static final float LABEL_W = 148f;
    private static final float CONTROL_W = CONTENT_W - LABEL_W - 4f;
    private static final float NOTE_W = CONTENT_W;
    private static final float TOGGLE_W = SizeToken.TAB_HEIGHT_LG.value();
    private static final float HALF_W = (CONTENT_W - 16f) / 2f;
    private static final float SEG_LABEL_W = 128f;
    private static final float SEG_CONTROL_W = CONTENT_W - SEG_LABEL_W - 4f;

    private static final int PAGE_BEAM = 0;
    private static final int PAGE_ADVANCED = 1;
    private static final int PAGE_BLOOM = 2;
    private static final int PAGE_STARBURST = 3;
    private static final int PAGE_FLYME = 4;
    private static final int PAGE_GROUND = 5;
    private static final int PAGE_LASER = 6;
    private static final int PAGE_ABOUT = 7;

    private static final float[] RESOLUTION_VALUES = {0.25f, 0.50f, 0.75f, 1.00f};

    private final List<Runnable> refreshers = new ArrayList<>();

    private HiOreHost host;
    private OreBox root;
    private OreTabs tabs;
    private OreBox beamPage;
    private OreBox advancedPage;
    private OreBox bloomPage;
    private OreBox starburstPage;
    private OreBox flymePage;
    private OreBox groundPage;
    private OreBox laserPage;
    private OreBox aboutPage;
    private OreBox currentPage;
    private OreLabel statusLabel;

    private OreSegmentedControl presetControl;
    private OreSegmentedControl beamOcclusionControl;
    private OreSegmentedControl beamGridControl;
    private OreSegmentedControl beamOpticalRaysControl;
    private OreSegmentedControl bloomResolutionControl;
    private OreSegmentedControl starburstBladesControl;
    private OreLabel starburstNoteLabel;
    private OreLabel aboutPresetLabel;

    private int presetIndex;
    private int beamOcclusionIndex;
    private int beamGridIndex;
    private int beamOpticalRaysIndex;
    private int bloomResolutionIndex;
    private int starburstBladesIndex;

    private String flashNotice;
    private long flashUntilNanos;

    private int page = PAGE_BEAM;
    private int pendingPage = -1;
    private boolean saved;

    public IrisAddonPanelScreen() {
        super(Component.literal("Clair de Mcoo"));
    }

    @Override
    protected void init() {
        IrisAddonPanelIcons.ensureRegistered();
        // HiOre otherwise reuses the previous scene's fit scale after a resize.
        if (this.host != null && this.host.isMounted()) {
            pollSegments();
            this.host.unmount();
        }
        this.refreshers.clear();
        // The Minecraft CJK bitmap has two texels per GUI pixel. A fractional
        // downscale below 2x drops entire strokes. Fit the layout around the font.
        var window = net.minecraft.client.Minecraft.getInstance().getWindow();
        int height = window.getHeight();
        int desired = Math.max(2, Math.round(height * .70f / 350f));
        guiScale = Math.max(2, Math.min(desired, (int) (window.getWidth() / (PANEL_W + 8f))));
        panelHeight = Math.clamp(Math.round(height * .70f / guiScale), COMPACT_H, PANEL_H);
        pageHeight = panelHeight - 2 * PADDING - TITLE_H - PRESET_H - TAB_H - 12f;
        bodyHeight = pageHeight - 28f;
        rowGap = panelHeight < 350 ? 2f : 4f;
        this.host = HiOreHost.mount(this, sceneModel(List.of(this::buildRoot)));
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private void openModSwitcher() {
        if (this.host != null) {
            this.host.openModSwitcher(IrisAddonModSwitcher.SCREEN_ID);
        }
    }

    @Override
    public void tick() {
        super.tick();
        if (this.pendingPage >= 0) {
            int next = this.pendingPage;
            this.pendingPage = -1;
            if (next != this.page) {
                applyPage(next);
            }
        }
        updateStatus();
        pollSegments();
    }

    @Override
    public void onClose() {
        saveConfig();
        super.onClose();
    }

    @Override
    public void removed() {
        saveConfig();
        super.removed();
    }

    private void saveConfig() {
        if (this.saved) {
            return;
        }
        this.saved = true;
        IrisAddonConfig.save();
    }

    /** 分段控件没有 onChanged 回调，每 tick 轮询选中项。 */
    private void pollSegments() {
        if (this.presetControl != null) {
            int selected = this.presetControl.selected();
            if (selected != this.presetIndex && selected >= 0 && selected < IrisAddonConfig.Preset.values().length) {
                this.presetIndex = selected;
                IrisAddonConfig.Preset chosen = IrisAddonConfig.Preset.values()[selected];
                IrisAddonConfig.applyPreset(chosen);
                refreshAllControls();
                if (chosen == IrisAddonConfig.Preset.CUSTOM && !IrisAddonConfig.hasCustomPreset()) {
                    flash("尚未保存自定义档位，请点右侧「存为自定义」");
                } else {
                    flash("已切换至 " + chosen.label + " 档位");
                }
            }
        }
        if (this.beamOcclusionControl != null) {
            int selected = this.beamOcclusionControl.selected();
            if (selected != this.beamOcclusionIndex) {
                this.beamOcclusionIndex = selected;
                IrisAddonConfig.setBeamOcclusionMode(selected == 0 ? "gpu" : "cpu");
            }
        }
        if (this.beamGridControl != null) {
            int selected = this.beamGridControl.selected();
            if (selected != this.beamGridIndex) {
                this.beamGridIndex = selected;
                IrisAddonConfig.setBeamGridSize(IrisAddonConfig.GRID_OPTIONS[selected]);
            }
        }
        if (this.beamOpticalRaysControl != null) {
            int selected = this.beamOpticalRaysControl.selected();
            if (selected != this.beamOpticalRaysIndex) {
                this.beamOpticalRaysIndex = selected;
                IrisAddonConfig.setBeamOpticalRays(IrisAddonConfig.OPTICAL_RAY_OPTIONS[selected]);
            }
        }
        if (this.bloomResolutionControl != null) {
            int selected = this.bloomResolutionControl.selected();
            if (selected != this.bloomResolutionIndex) {
                this.bloomResolutionIndex = selected;
                IrisAddonConfig.setBloomResolutionScale(RESOLUTION_VALUES[selected]);
            }
        }
        if (this.starburstBladesControl != null) {
            int selected = this.starburstBladesControl.selected();
            if (selected != this.starburstBladesIndex) {
                this.starburstBladesIndex = selected;
                IrisAddonConfig.setStarburstApertureBlades(IrisAddonConfig.APERTURE_BLADES[selected]);
            }
            updateStarburstNote();
        }
    }

    private void flash(String text) {
        this.flashNotice = text;
        this.flashUntilNanos = System.nanoTime() + 2_600_000_000L;
        updateStatus();
    }

    private void refreshAllControls() {
        for (Runnable refresh : this.refreshers) {
            refresh.run();
        }
        updateStatus();
    }

    private void updateStarburstNote() {
        if (this.starburstNoteLabel == null) {
            return;
        }
        this.starburstNoteLabel.setText(new LiteralText(
                bladeNote(IrisAddonConfig.starburstApertureBlades())));
    }

    private static String bladeNote(int blades) {
        int spikes = (blades & 1) == 0 ? blades : blades * 2;
        return "当前：" + blades + " 片光圈 → " + spikes + " 道星芒（"
                + ((blades & 1) == 0 ? "偶数重合" : "奇数翻倍") + "）";
    }

    private void updateStatus() {
        if (this.statusLabel != null) {
            if (this.flashNotice != null && System.nanoTime() < this.flashUntilNanos) {
                this.statusLabel.setText(new LiteralText(this.flashNotice));
            } else {
                this.flashNotice = null;
                this.statusLabel.setText(new LiteralText(statusText()));
            }
        }
        if (this.aboutPresetLabel != null) {
            this.aboutPresetLabel.setText(new LiteralText("当前性能档位：" + IrisAddonConfig.activePreset().label
                    + (IrisAddonConfig.hasCustomPreset() ? "（已存有自定义配置）" : "")));
        }
    }

    private String statusText() {
        if (!IrisCompat.available()) {
            return "Iris 未安装";
        }
        return IrisCompat.shadersActive() ? "Iris 光影运行中" : "光影未开启";
    }

    /** 场景根：标题行 + 常驻性能档位条 + 7 页签 + 当前页。 */
    private OreWidget buildRoot(ComponentContext context) {
        this.root = column(context, CONTENT_W, panelHeight - 2 * PADDING, 4f);
        this.root.addChild(titleRow(context));
        this.root.addChild(presetBar(context));
        this.root.addChild(tabRow(context));
        this.beamPage = beamPage(context);
        this.advancedPage = advancedPage(context);
        this.bloomPage = bloomPage(context);
        this.starburstPage = starburstPage(context);
        this.flymePage = flymePage(context);
        this.groundPage = groundPage(context);
        this.laserPage = laserPage(context);
        this.aboutPage = aboutPage(context);
        this.currentPage = pageFor(this.page);
        this.root.addChild(this.currentPage);
        return this.root;
    }

    /** 标题行：汉堡菜单 + Clair de Mcoo + 实时状态/提示。 */
    private OreBox titleRow(ComponentContext context) {
        OreBox row = row(context, CONTENT_W, TITLE_H);
        OreIconButton menu = new OreIconButton(context, OreIcons.MENU, (int) MENU_ICON, this::openModSwitcher);
        menu.setHitPadding(3f);
        menu.style().width(20f).height(TITLE_H);
        row.addChild(menu);
        row.addChild(label(context, "Clair de Mcoo", TypeRole.HEADING, TITLE_W));
        float statusWidth = CONTENT_W - 20f - TITLE_W - 8f;
        this.statusLabel = alignedLabel(context, statusText(), TypeRole.LABEL, statusWidth, TextAlign.END);
        row.addChild(this.statusLabel);
        return row;
    }

    /** 顶部常驻性能档位条：Potato / Low / Med / High / Ultra / 自定义 + 存为自定义按钮。 */
    private OreBox presetBar(ComponentContext context) {
        OreBox row = row(context, CONTENT_W, PRESET_H);
        float saveBtnW = 86f;
        float labelW = 54f;
        float segW = CONTENT_W - labelW - saveBtnW - 8f;
        row.addChild(label(context, "性能档位", TypeRole.LABEL, labelW));

        List<IText> labels = new ArrayList<>();
        for (IrisAddonConfig.Preset p : IrisAddonConfig.Preset.values()) {
            labels.add(new LiteralText(p.label));
        }
        this.presetIndex = IrisAddonConfig.activePreset().ordinal();
        OreSegmentedControl control = new OreSegmentedControl(context, Orientation.HORIZONTAL, labels);
        control.style().width(segW).height(PRESET_H);
        control.select(this.presetIndex);
        this.presetControl = control;
        this.refreshers.add(() -> {
            this.presetIndex = IrisAddonConfig.activePreset().ordinal();
            control.select(this.presetIndex);
        });
        row.addChild(control);

        OreButton saveCustom = new OreButton(context, ButtonVariant.SECONDARY, ControlSize.SM,
                new LiteralText("存为自定义"), () -> {
            IrisAddonConfig.saveCustomPreset();
            refreshAllControls();
            flash("已保存为自定义档位");
        });
        saveCustom.style().width(saveBtnW).height(PRESET_H);
        row.addChild(saveCustom);
        return row;
    }

    /** 7 等分页签行：光束 / 高级 / 光晕 / 星芒 / 飞机 / 地面 / 关于。 */
    private OreBox tabRow(ComponentContext context) {
        OreBox row = row(context, CONTENT_W, TAB_H);
        List<OreTabs.Tab> items = List.of(
                OreTabs.Tab.of(new LiteralText("光束"), IrisAddonPanelIcons.BEAM),
                OreTabs.Tab.of(new LiteralText("高级"), IrisAddonPanelIcons.ADVANCED),
                OreTabs.Tab.of(new LiteralText("光晕"), IrisAddonPanelIcons.BLOOM),
                OreTabs.Tab.of(new LiteralText("星芒"), IrisAddonPanelIcons.STARBURST),
                OreTabs.Tab.of(new LiteralText("飞机"), IrisAddonPanelIcons.PLANE),
                OreTabs.Tab.of(new LiteralText("地面"), IrisAddonPanelIcons.GROUND),
                OreTabs.Tab.of(new LiteralText("激光"), IrisAddonPanelIcons.LASER),
                OreTabs.Tab.of(new LiteralText("关于"), IrisAddonPanelIcons.INFO));
        this.tabs = new OreTabs(context, OreTabs.TabPlacement.TOP, items);
        this.tabs.setSizing(OreTabs.TabSizing.EQUAL);
        this.tabs.style().width(CONTENT_W).height(TAB_H);
        this.tabs.select(this.page);
        this.tabs.setOnSelect(this::requestPage);
        row.addChild(this.tabs);
        return row;
    }

    private void requestPage(int index) {
        if (index >= PAGE_BEAM && index <= PAGE_ABOUT) {
            this.pendingPage = index;
        }
    }

    private void applyPage(int next) {
        if (this.root == null) {
            return;
        }
        OreBox nextPage = pageFor(next);
        if (nextPage == null) {
            return;
        }
        if (this.currentPage != null && this.currentPage != nextPage) {
            this.root.removeChild(this.currentPage);
        }
        this.root.addChild(nextPage);
        this.currentPage = nextPage;
        this.page = next;
        if (this.tabs != null) {
            this.tabs.select(next);
        }
        this.root.markDirty();
    }

    private OreBox pageFor(int index) {
        return switch (index) {
            case PAGE_ADVANCED -> this.advancedPage;
            case PAGE_BLOOM -> this.bloomPage;
            case PAGE_STARBURST -> this.starburstPage;
            case PAGE_FLYME -> this.flymePage;
            case PAGE_GROUND -> this.groundPage;
            case PAGE_LASER -> this.laserPage;
            case PAGE_ABOUT -> this.aboutPage;
            default -> this.beamPage;
        };
    }

    // ------------------------------------------------------------------
    // 0. 光束
    // ------------------------------------------------------------------

    private OreBox beamPage(ComponentContext context) {
        OreBox body = column(context, CONTENT_W, bodyHeight, rowGap);

        body.addChild(togglePair(context, "Iris 体积光束", IrisAddonConfig::beamEnabled,
                IrisAddonConfig::setBeamEnabled, "实体 3D 模型遮挡",
                IrisAddonConfig::beamEntityOcclusionEnabled, IrisAddonConfig::setBeamEntityOcclusionEnabled));
        body.addChild(occlusionRow(context));
        body.addChild(gridRow(context));
        body.addChild(sliderRow(context, "光束强度：", 0.10f, 3.00f,
                IrisAddonConfig::beamIntensity, IrisAddonConfig::setBeamIntensity,
                IrisAddonPanelScreen::percent));
        body.addChild(sliderRow(context, "光锥边缘锐度：", 0.30f, 0.92f,
                IrisAddonConfig::beamEdgeSharpness, IrisAddonConfig::setBeamEdgeSharpness,
                IrisAddonPanelScreen::percent));
        body.addChild(sliderRow(context, "边缘柔化：", 0f, 1f,
                IrisAddonConfig::beamSoftness, IrisAddonConfig::setBeamSoftness, IrisAddonPanelScreen::percent));
        body.addChild(sliderRow(context, "中心聚光：", 0f, 2f,
                IrisAddonConfig::beamFocus, IrisAddonConfig::setBeamFocus, IrisAddonPanelScreen::percent));
        body.addChild(sliderRow(context, "最大透光上限：", 0.20f, 0.90f,
                IrisAddonConfig::beamMaxOpacity, IrisAddonConfig::setBeamMaxOpacity,
                IrisAddonPanelScreen::percent));

        body.addChild(toggleRow(context, "延迟光斑伪照亮",
                IrisAddonConfig::beamSurfaceLightEnabled, IrisAddonConfig::setBeamSurfaceLightEnabled));
        body.addChild(sliderRow(context, "光斑照亮强度：", 0.00f, 3.00f,
                IrisAddonConfig::beamSurfaceLightIntensity, IrisAddonConfig::setBeamSurfaceLightIntensity,
                IrisAddonPanelScreen::percent));
        body.addChild(sliderRow(context, "水下散射增强：", 1.00f, 3.50f,
                IrisAddonConfig::beamWaterScatterBoost, IrisAddonConfig::setBeamWaterScatterBoost,
                IrisAddonPanelScreen::decimal));
        return pageWithFooter(context, body);
    }

    // ------------------------------------------------------------------
    // 1. 高级光效（三大分类 + 快捷一键总开关）
    // ------------------------------------------------------------------

    private OreBox advancedPage(ComponentContext context) {
        OreBox body = column(context, CONTENT_W, bodyHeight, rowGap);

        // 分类 1：光学折射与追踪（含一键快捷模式）
        body.addChild(sectionHeader(context, "光学追踪与折射（快捷模式）"));
        OreBox quickBar = row(context, CONTENT_W, COMPACT_ROW_H);
        float qBtnW = (CONTENT_W - 8f) / 3f;
        OreButton btnAllOn = smallButton(context, "光学全开", ButtonVariant.SECONDARY, qBtnW, () -> {
            IrisAddonConfig.setBeamRefractionEnabled(true);
            IrisAddonConfig.setReflection(true);
            IrisAddonConfig.setPbr(true);
            IrisAddonConfig.setBeamMirror(true);
            IrisAddonConfig.setMetalTint(true);
            IrisAddonConfig.setFresnel(true);
            refreshAllControls();
            flash("已开启全部高级光学");
        });
        OreButton btnRefractOnly = smallButton(context, "仅水/玻璃折射", ButtonVariant.SECONDARY, qBtnW, () -> {
            IrisAddonConfig.setBeamRefractionEnabled(true);
            IrisAddonConfig.setReflection(false);
            IrisAddonConfig.setPbr(false);
            refreshAllControls();
            flash("已切换：仅保留水与玻璃折射");
        });
        OreButton btnAllOff = smallButton(context, "高级光学全关", ButtonVariant.SECONDARY, qBtnW, () -> {
            IrisAddonConfig.setBeamRefractionEnabled(false);
            IrisAddonConfig.setReflection(false);
            IrisAddonConfig.setPbr(false);
            IrisAddonConfig.setBeamMirror(false);
            IrisAddonConfig.setMetalTint(false);
            IrisAddonConfig.setFresnel(false);
            refreshAllControls();
            flash("已一键关闭全部高级光学");
        });
        quickBar.addChild(btnAllOn);
        quickBar.addChild(btnRefractOnly);
        quickBar.addChild(btnAllOff);
        body.addChild(quickBar);

        body.addChild(compactToggleRow(context, "水与玻璃折射（含色散/光纤）",
                IrisAddonConfig::beamRefractionEnabled, IrisAddonConfig::setBeamRefractionEnabled));
        body.addChild(opticalRaysRow(context));

        // 分类 2：表面反射与 PBR 倒影（整类总开关）
        body.addChild(sectionHeader(context, "表面反射与 PBR 倒影"));
        body.addChild(togglePair(context, "方块表面反射总开关",
                IrisAddonConfig::reflection, v -> {
                    IrisAddonConfig.setReflection(v);
                    IrisAddonConfig.setBeamMirror(v);
                    IrisAddonConfig.setMetalTint(v);
                    IrisAddonConfig.setFresnel(v);
                    refreshAllControls();
                }, "PBR 光束倒影",
                IrisAddonConfig::beamMirror, IrisAddonConfig::setBeamMirror));
        body.addChild(togglePair(context, "金属反射染色",
                IrisAddonConfig::metalTint, IrisAddonConfig::setMetalTint, "表面菲涅尔反射",
                IrisAddonConfig::fresnel, IrisAddonConfig::setFresnel));

        // 分类 3：LabPBR 资源包材质（整类总开关）
        body.addChild(sectionHeader(context, "LabPBR 资源包材质"));
        body.addChild(togglePair(context, "LabPBR 材质解码总开关",
                IrisAddonConfig::pbr, v -> {
                    IrisAddonConfig.setPbr(v);
                    if (!v) {
                        IrisAddonConfig.setNormals(false);
                        IrisAddonConfig.setRoughness(false);
                        IrisAddonConfig.setHeight(false);
                    } else {
                        IrisAddonConfig.setNormals(true);
                        IrisAddonConfig.setRoughness(true);
                    }
                    refreshAllControls();
                }, "法线贴图",
                IrisAddonConfig::normals, IrisAddonConfig::setNormals));
        body.addChild(compactSliderRow(context, "法线强度：", 0f, 2f,
                IrisAddonConfig::normalStrength, IrisAddonConfig::setNormalStrength,
                IrisAddonPanelScreen::percent));
        body.addChild(togglePair(context, "粗糙度衰减 · GGX",
                IrisAddonConfig::roughness, IrisAddonConfig::setRoughness, "高度贴图微遮挡",
                IrisAddonConfig::height, IrisAddonConfig::setHeight));
        body.addChild(compactToggleRow(context, "未声明格式按 LabPBR 读取，缺少贴图时使用内置材质",
                IrisAddonConfig::fallback, v -> {
                    IrisAddonConfig.setFallback(v);
                    IrisAddonConfig.setForceLab(v && IrisAddonConfig.pbr());
                }));

        return pageWithFooter(context, body);
    }

    // ------------------------------------------------------------------
    // 2. 光晕
    // ------------------------------------------------------------------

    private OreBox laserPage(ComponentContext context) {
        OreBox body = column(context, CONTENT_W, bodyHeight, rowGap);
        body.addChild(sectionHeader(context, "激光亮芯与光晕"));
        body.addChild(sliderRow(context, "光芯亮度：", .1f, 3f,
                IrisAddonConfig::laserCoreIntensity, IrisAddonConfig::setLaserCoreIntensity, IrisAddonPanelScreen::percent));
        body.addChild(toggleRow(context, "激光光晕",
                IrisAddonConfig::bloomLaserHaloEnabled, IrisAddonConfig::setBloomLaserHaloEnabled));
        body.addChild(sliderRow(context, "光晕强度倍率：", .1f, 3f,
                IrisAddonConfig::laserHaloStrength, IrisAddonConfig::setLaserHaloStrength, IrisAddonPanelScreen::percent));
        body.addChild(sectionHeader(context, "激光光路"));
        body.addChild(togglePair(context, "镜面反射", IrisAddonConfig::laserReflection, IrisAddonConfig::setLaserReflection,
                "折射与全反射", IrisAddonConfig::laserRefraction, IrisAddonConfig::setLaserRefraction));
        body.addChild(sliderRow(context, "最大反射次数：", 0f, 64f,
                () -> (float) IrisAddonConfig.laserMaxReflections(),
                value -> IrisAddonConfig.setLaserMaxReflections(Math.round(value)), IrisAddonPanelScreen::integer));
        body.addChild(sliderRow(context, "镜面反射展宽：", 0f, 3f,
                IrisAddonConfig::laserSpread, IrisAddonConfig::setLaserSpread, IrisAddonPanelScreen::percent));
        body.addChild(noteRow(context, "每条光路单独计次。全反射计入上限，透射不计次。"));
        body.addChild(noteRow(context, "射程由灯具控制。展宽设为 0% 时，反射光束保持等宽。"));
        return pageWithFooter(context, body);
    }

    private OreBox bloomPage(ComponentContext context) {
        OreBox body = column(context, CONTENT_W, bodyHeight, rowGap);
        body.addChild(sectionHeader(context, "HDR 辉光"));
        body.addChild(toggleRow(context, "Block Display 光晕开关",
                IrisAddonConfig::bloomEnabled, IrisAddonConfig::setBloomEnabled));
        body.addChild(sliderRow(context, "最低触发亮度：", 0f, 15f,
                IrisAddonConfig::bloomMinBrightness, IrisAddonConfig::setBloomMinBrightness,
                IrisAddonPanelScreen::integer));
        body.addChild(sliderRow(context, "光晕强度：", 0.10f, 3.00f,
                IrisAddonConfig::bloomStrength, IrisAddonConfig::setBloomStrength,
                IrisAddonPanelScreen::percent));
        body.addChild(sliderRow(context, "模糊半径：", 0.25f, 2.50f,
                IrisAddonConfig::bloomRadius, IrisAddonConfig::setBloomRadius,
                IrisAddonPanelScreen::percent));
        body.addChild(sliderRow(context, "亮度曲线 Gamma：", 0.50f, 3.00f,
                IrisAddonConfig::bloomGamma, IrisAddonConfig::setBloomGamma,
                IrisAddonPanelScreen::decimal));
        body.addChild(resolutionRow(context));
        body.addChild(toggleRow(context, "烟花光晕",
                IrisAddonConfig::fireworkHaloEnabled, IrisAddonConfig::setFireworkHaloEnabled));
        body.addChild(toggleRow(context, "世界/Voxy 方块光晕",
                IrisAddonConfig::bloomWorldBlockHaloEnabled, IrisAddonConfig::setBloomWorldBlockHaloEnabled));
        body.addChild(noteRow(context, "分辨率比例越低越省 GPU；切换后自动重建 Bloom 目标"));
        return pageWithFooter(context, body);
    }

    // ------------------------------------------------------------------
    // 3. 星芒
    // ------------------------------------------------------------------

    private OreBox starburstPage(ComponentContext context) {
        OreBox body = column(context, CONTENT_W, bodyHeight, rowGap);
        body.addChild(sectionHeader(context, "镜头光圈星芒总控"));
        body.addChild(toggleRow(context, "镜头星芒总开关",
                IrisAddonConfig::starburstEnabled, IrisAddonConfig::setStarburstEnabled));
        body.addChild(toggleRow(context, "世界/Voxy 方块星芒",
                IrisAddonConfig::starburstWorldBlocksEnabled, IrisAddonConfig::setStarburstWorldBlocksEnabled));
        body.addChild(toggleRow(context, "烟花星芒",
                IrisAddonConfig::fireworkStarsEnabled, IrisAddonConfig::setFireworkStarsEnabled));
        body.addChild(starburstBladesRow(context));
        OreBox note = row(context, CONTENT_W, NOTE_H);
        this.starburstNoteLabel = label(context, bladeNote(IrisAddonConfig.starburstApertureBlades()),
                TypeRole.LABEL, NOTE_W);
        note.addChild(this.starburstNoteLabel);
        body.addChild(note);
        body.addChild(sectionHeader(context, "形状与触发阈值"));
        body.addChild(sliderRow(context, "星芒强度：", 0.10f, 2.50f,
                IrisAddonConfig::starburstIntensity, IrisAddonConfig::setStarburstIntensity,
                IrisAddonPanelScreen::percent));
        body.addChild(sliderRow(context, "星芒长度：", 0.40f, 2.00f,
                IrisAddonConfig::starburstLength, IrisAddonConfig::setStarburstLength,
                IrisAddonPanelScreen::percent));
        body.addChild(sliderRow(context, "最低星芒亮度：", 0.0f, 15.0f,
                IrisAddonConfig::starburstMinBrightness,
                v -> IrisAddonConfig.setStarburstMinBrightness(Math.round(v)),
                v -> Integer.toString(Math.round(v))));
        body.addChild(sliderRow(context, "最大方块半径：", 0.15f, 1.20f,
                IrisAddonConfig::starburstMaxWorldRadius, IrisAddonConfig::setStarburstMaxWorldRadius,
                v -> String.format(Locale.ROOT, "%.2f 格", v)));
        body.addChild(sliderRow(context, "最大屏幕尺寸：", 8.0f, 80.0f,
                IrisAddonConfig::starburstMaxScreenPx,
                v -> IrisAddonConfig.setStarburstMaxScreenPx(Math.round(v)),
                v -> Math.round(v) + " px"));
        return pageWithFooter(context, body);
    }

    // ------------------------------------------------------------------
    // 4. 飞机
    // ------------------------------------------------------------------

    private OreBox flymePage(ComponentContext context) {
        OreBox body = column(context, CONTENT_W, bodyHeight, rowGap);
        body.addChild(sectionHeader(context, "载具灯光光影适配（飞机与车辆共享）"));
        body.addChild(togglePair(context, "载具灯光光影适配",
                IrisAddonConfig::flymeEnabled, IrisAddonConfig::setFlymeEnabled, "加力 / 航天器尾焰",
                IrisAddonConfig::flymeJetFlameEnabled, IrisAddonConfig::setFlymeJetFlameEnabled));
        body.addChild(sliderRow(context, "着陆灯/车灯光束强度：", 0.10f, 3.00f,
                IrisAddonConfig::flymeBeamIntensity, IrisAddonConfig::setFlymeBeamIntensity,
                IrisAddonPanelScreen::percent));
        body.addChild(sliderRow(context, "点光源/车灯罩强度：", 0.10f, 3.00f,
                IrisAddonConfig::flymeFlareIntensity, IrisAddonConfig::setFlymeFlareIntensity,
                IrisAddonPanelScreen::percent));
        body.addChild(sliderRow(context, "点光源/车灯罩大小：", 0.40f, 2.00f,
                IrisAddonConfig::flymeFlareScale, IrisAddonConfig::setFlymeFlareScale,
                IrisAddonPanelScreen::percent));
        body.addChild(sectionHeader(context, "飞机尾迹云与喷口尾焰"));
        body.addChild(togglePair(context, "飞机凝结尾迹总开关",
                IrisAddonConfig::flymeTrailEnabled, IrisAddonConfig::setFlymeTrailEnabled, "翼尖短时凝结",
                IrisAddonConfig::wingVapor, IrisAddonConfig::setWingVapor));
        body.addChild(sliderRow(context, "喷口尾焰强度：", 0.20f, 2.50f,
                IrisAddonConfig::flymeJetFlameIntensity, IrisAddonConfig::setFlymeJetFlameIntensity,
                IrisAddonPanelScreen::percent));
        body.addChild(sliderRow(context, "尾迹浓度：", 0.20f, 2.50f,
                IrisAddonConfig::flymeTrailIntensity, IrisAddonConfig::setFlymeTrailIntensity,
                IrisAddonPanelScreen::percent));
        body.addChild(sliderRow(context, "尾迹宽度：", 0.40f, 2.50f,
                IrisAddonConfig::flymeTrailWidth, IrisAddonConfig::setFlymeTrailWidth,
                IrisAddonPanelScreen::percent));
        body.addChild(sliderRow(context, "拖尾时长：", 0.40f, 4.00f,
                IrisAddonConfig::flymeTrailLength, IrisAddonConfig::setFlymeTrailLength,
                IrisAddonPanelScreen::percent));
        body.addChild(sliderRow(context, "发动机尾迹云：", 0.0f, 2.00f,
                IrisAddonConfig::flymeContrailAmount, IrisAddonConfig::setFlymeContrailAmount,
                IrisAddonPanelScreen::percent));
        return pageWithFooter(context, body);
    }

    // ------------------------------------------------------------------
    // 5. 地面载具（刹车印 / 烧胎烟 / 彩色扬尘专项调节）
    // ------------------------------------------------------------------

    private OreBox groundPage(ComponentContext context) {
        float gap = rowGap;
        float columnGap = 12f;
        float columnWidth = (CONTENT_W - columnGap) * 0.5f;
        OreBox body = row(context, CONTENT_W, bodyHeight);
        body.style().gap(columnGap).alignItems(dev.hiore.layout.LayoutStyle.Align.START);

        OreBox lighting = column(context, columnWidth, bodyHeight, gap);
        OreBox switches = row(context, columnWidth, ROW_H);
        float cell = (columnWidth - 8f) / 2f;
        switches.addChild(toggleCell(context, "车轮特效", cell, ROW_H,
                IrisAddonConfig::flymeGroundEffectsEnabled, IrisAddonConfig::setFlymeGroundEffectsEnabled));
        switches.addChild(toggleCell(context, "大灯随动", cell, ROW_H,
                IrisAddonConfig::headlightSteering, IrisAddonConfig::setHeadlightSteering));
        lighting.addChild(switches);

        lighting.addChild(sectionHeaderSized(context, "大灯", columnWidth));
        lighting.addChild(sliderRowSizedWidth(context, "最大偏转角：", ROW_H, columnWidth,
                0f, IrisAddonConfig.MAX_HEADLIGHT_ANGLE,
                IrisAddonConfig::headlightSteeringAngle, IrisAddonConfig::setHeadlightSteeringAngle,
                v -> String.format(java.util.Locale.ROOT, "%.1f°", v)));
        lighting.addChild(sliderRowSizedWidth(context, "亮度：", ROW_H, columnWidth, 0f, 3.0f,
                IrisAddonConfig::headlightIntensity, IrisAddonConfig::setHeadlightIntensity,
                IrisAddonPanelScreen::percent));
        lighting.addChild(sliderRowSizedWidth(context, "张角：", ROW_H, columnWidth, .25f, 2.5f,
                IrisAddonConfig::headlightSpread, IrisAddonConfig::setHeadlightSpread,
                IrisAddonPanelScreen::percent));
        lighting.addChild(sectionHeaderSized(context, "车底灯与尾灯", columnWidth));
        lighting.addChild(sliderRowSizedWidth(context, "车底灯范围：", ROW_H, columnWidth, .30f, 1.50f,
                IrisAddonConfig::underglowSpread, IrisAddonConfig::setUnderglowSpread,
                IrisAddonPanelScreen::percent));
        lighting.addChild(sliderRowSizedWidth(context, "车底灯亮度：", ROW_H, columnWidth, 0f, IrisAddonConfig.MAX_UNDERGLOW_INTENSITY,
                IrisAddonConfig::underglowIntensity, IrisAddonConfig::setUnderglowIntensity,
                IrisAddonPanelScreen::percent));
        lighting.addChild(sliderRowSizedWidth(context, "尾灯亮度：", ROW_H, columnWidth, 0.20f, 2.50f,
                IrisAddonConfig::flymeTaillightTrailIntensity, IrisAddonConfig::setFlymeTaillightTrailIntensity,
                IrisAddonPanelScreen::percent));
        lighting.addChild(sliderRowSizedWidth(context, "尾灯长度：", ROW_H, columnWidth, 0.30f, 2.50f,
                IrisAddonConfig::flymeTaillightTrailLength, IrisAddonConfig::setFlymeTaillightTrailLength,
                IrisAddonPanelScreen::percent));

        OreBox road = column(context, columnWidth, bodyHeight, gap);
        OreBox roadSwitches = row(context, columnWidth, ROW_H);
        roadSwitches.addChild(toggleCell(context, "车辙印", cell, ROW_H,
                IrisAddonConfig::flymeTireTracksEnabled, IrisAddonConfig::setFlymeTireTracksEnabled));
        roadSwitches.addChild(toggleCell(context, "滑移印", cell, ROW_H,
                IrisAddonConfig::flymeSkidMarksEnabled, IrisAddonConfig::setFlymeSkidMarksEnabled));
        road.addChild(roadSwitches);
        road.addChild(sectionHeaderSized(context, "轮胎痕迹、烧胎烟与扬尘", columnWidth));
        road.addChild(sliderRowSizedWidth(context, "痕迹浓度：", ROW_H, columnWidth, 0.20f, 2.00f,
                IrisAddonConfig::flymeSkidIntensity, IrisAddonConfig::setFlymeSkidIntensity,
                IrisAddonPanelScreen::percent));
        road.addChild(sliderRowSizedWidth(context, "痕迹时长：", ROW_H, columnWidth, 10.0f, 60.0f,
                IrisAddonConfig::flymeSkidLifetimeSec, IrisAddonConfig::setFlymeSkidLifetimeSec,
                v -> Math.round(v) + " 秒"));

        road.addChild(sliderRowSizedWidth(context, "烧胎浓烟：", ROW_H, columnWidth, 0.00f, 2.00f,
                IrisAddonConfig::flymeTireSmokeIntensity, IrisAddonConfig::setFlymeTireSmokeIntensity,
                IrisAddonPanelScreen::percent));
        road.addChild(sliderRowSizedWidth(context, "烟尘范围：", ROW_H, columnWidth, 0.50f, 2.00f,
                IrisAddonConfig::flymeTireSmokeSpread, IrisAddonConfig::setFlymeTireSmokeSpread,
                IrisAddonPanelScreen::percent));
        road.addChild(sliderRowSizedWidth(context, "路面扬尘：", ROW_H, columnWidth, 0.00f, 2.00f,
                IrisAddonConfig::flymeRoadDustIntensity, IrisAddonConfig::setFlymeRoadDustIntensity,
                IrisAddonPanelScreen::percent));
        body.addChild(lighting);
        body.addChild(road);
        return pageWithFooter(context, body);
    }

    // ------------------------------------------------------------------
    // 6. 关于
    // ------------------------------------------------------------------

    private OreBox aboutPage(ComponentContext context) {
        OreBox body = column(context, CONTENT_W, bodyHeight, rowGap);
        body.style().alignItems(dev.hiore.layout.LayoutStyle.Align.CENTER);
        body.addChild(centerLabel(context, "MCOO RADIANCE", TypeRole.TITLE));
        body.addChild(centerLabel(context, "v" + addonVersion(), TypeRole.BODY));
        this.aboutPresetLabel = centerLabel(context,
                "当前性能档位：" + IrisAddonConfig.activePreset().label
                        + (IrisAddonConfig.hasCustomPreset() ? "（已存有自定义配置）" : ""),
                TypeRole.LABEL);
        body.addChild(this.aboutPresetLabel);
        body.addChild(centerLabel(context, irisStatusLine(), TypeRole.LABEL));
        body.addChild(centerLabel(context, "Mcoo Lights " + modLabel("mcoo_lights"), TypeRole.LABEL));
        body.addChild(centerLabel(context, "Fly Me to the Mcoo " + modLabel("flymetothemcoo"), TypeRole.LABEL));
        body.addChild(centerLabel(context, "HiOre " + hioreStatusLine(), TypeRole.LABEL));
        body.addChild(centerLabel(context, "GPL-3.0-only · 纯客户端 · 不修改服务端", TypeRole.LABEL));
        body.addChild(button(context, "恢复默认配置（High 档）", ButtonVariant.SECONDARY, 200f, this::resetDefaults));
        return pageWithFooter(context, body);
    }

    // ------------------------------------------------------------------
    // 分段控件行
    // ------------------------------------------------------------------

    private OreBox occlusionRow(ComponentContext context) {
        OreBox row = row(context, CONTENT_W, ROW_H);
        row.addChild(label(context, "遮挡模式", TypeRole.BODY, SEG_LABEL_W));
        this.beamOcclusionIndex = IrisAddonConfig.beamOcclusionGpu() ? 0 : 1;
        OreSegmentedControl control = segmented(context, List.of("GPU DDA", "CPU 2D"),
                this.beamOcclusionIndex, SEG_CONTROL_W, ROW_H);
        this.beamOcclusionControl = control;
        this.refreshers.add(() -> {
            this.beamOcclusionIndex = IrisAddonConfig.beamOcclusionGpu() ? 0 : 1;
            control.select(this.beamOcclusionIndex);
        });
        row.addChild(control);
        return row;
    }

    private OreBox gridRow(ComponentContext context) {
        OreBox row = row(context, CONTENT_W, ROW_H);
        row.addChild(label(context, "射线栅格精度", TypeRole.BODY, SEG_LABEL_W));
        this.beamGridIndex = gridIndex(IrisAddonConfig.beamGridSize());
        List<IText> labels = new ArrayList<>();
        for (int option : IrisAddonConfig.GRID_OPTIONS) {
            labels.add(new LiteralText(Integer.toString(option)));
        }
        OreSegmentedControl control = new OreSegmentedControl(context, Orientation.HORIZONTAL, labels);
        control.style().width(SEG_CONTROL_W).height(ROW_H);
        control.select(this.beamGridIndex);
        this.beamGridControl = control;
        this.refreshers.add(() -> {
            this.beamGridIndex = gridIndex(IrisAddonConfig.beamGridSize());
            control.select(this.beamGridIndex);
        });
        row.addChild(control);
        return row;
    }

    private OreBox opticalRaysRow(ComponentContext context) {
        OreBox row = row(context, CONTENT_W, COMPACT_ROW_H);
        row.addChild(label(context, "光学基础射线数", TypeRole.BODY, SEG_LABEL_W));
        this.beamOpticalRaysIndex = opticalRaysIndex(IrisAddonConfig.beamOpticalRays());
        List<IText> labels = new ArrayList<>();
        for (int option : IrisAddonConfig.OPTICAL_RAY_OPTIONS) {
            labels.add(new LiteralText(Integer.toString(option)));
        }
        OreSegmentedControl control = new OreSegmentedControl(context, Orientation.HORIZONTAL, labels);
        control.style().width(SEG_CONTROL_W).height(COMPACT_ROW_H);
        control.select(this.beamOpticalRaysIndex);
        this.beamOpticalRaysControl = control;
        this.refreshers.add(() -> {
            this.beamOpticalRaysIndex = opticalRaysIndex(IrisAddonConfig.beamOpticalRays());
            control.select(this.beamOpticalRaysIndex);
        });
        row.addChild(control);
        return row;
    }

    private OreBox resolutionRow(ComponentContext context) {
        OreBox row = row(context, CONTENT_W, ROW_H);
        row.addChild(label(context, "分辨率比例", TypeRole.BODY, SEG_LABEL_W));
        this.bloomResolutionIndex = resolutionIndex(IrisAddonConfig.bloomResolutionScale());
        OreSegmentedControl control = segmented(context, List.of("0.25", "0.50", "0.75", "1.00"),
                this.bloomResolutionIndex, SEG_CONTROL_W, ROW_H);
        this.bloomResolutionControl = control;
        this.refreshers.add(() -> {
            this.bloomResolutionIndex = resolutionIndex(IrisAddonConfig.bloomResolutionScale());
            control.select(this.bloomResolutionIndex);
        });
        row.addChild(control);
        return row;
    }

    private OreBox starburstBladesRow(ComponentContext context) {
        OreBox row = row(context, CONTENT_W, ROW_H);
        row.addChild(label(context, "光圈叶片数", TypeRole.BODY, SEG_LABEL_W));
        this.starburstBladesIndex = bladesIndex(IrisAddonConfig.starburstApertureBlades());
        List<IText> labels = new ArrayList<>();
        for (int option : IrisAddonConfig.APERTURE_BLADES) {
            labels.add(new LiteralText(Integer.toString(option)));
        }
        OreSegmentedControl control = new OreSegmentedControl(context, Orientation.HORIZONTAL, labels);
        control.style().width(SEG_CONTROL_W).height(ROW_H);
        control.select(this.starburstBladesIndex);
        this.starburstBladesControl = control;
        this.refreshers.add(() -> {
            this.starburstBladesIndex = bladesIndex(IrisAddonConfig.starburstApertureBlades());
            control.select(this.starburstBladesIndex);
            updateStarburstNote();
        });
        row.addChild(control);
        return row;
    }

    // ------------------------------------------------------------------
    // 辅助信息与恢复默认
    // ------------------------------------------------------------------

    private static String irisStatusLine() {
        if (!IrisCompat.available()) {
            return "Iris 未安装 · 渲染增强休眠";
        }
        return "Iris " + modLabel("iris") + (IrisCompat.shadersActive() ? " · 光影运行中" : " · 光影未开启");
    }

    private static String hioreStatusLine() {
        String version = HiOreBridge.versionText();
        if (version == null || version.isBlank()) {
            return "未安装 · 面板不可用";
        }
        return version + (HiOreBridge.available() ? " · 面板已启用" : " · 版本过低");
    }

    private static String modLabel(String modId) {
        String version = modVersion(modId);
        return version == null ? "未安装" : version;
    }

    private static String modVersion(String modId) {
        try {
            return FabricLoader.getInstance().getModContainer(modId)
                    .map(container -> container.getMetadata().getVersion().getFriendlyString())
                    .orElse(null);
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static String addonVersion() {
        String version = modVersion(McooLightIrisAddon.MOD_ID);
        return version == null ? "2.3.2+mc26.2" : version;
    }

    private void resetDefaults() {
        IrisAddonConfig.resetDefaults();
        IrisAddonConfig.save();
        refreshAllControls();
        flash("已恢复默认配置");
    }

    // ------------------------------------------------------------------
    // 通用控件工厂
    // ------------------------------------------------------------------

    private OreBox pageWithFooter(ComponentContext context, OreBox body) {
        OreBox page = column(context, CONTENT_W, pageHeight, 4f);
        body.style().flexGrow(1);
        page.addChild(body);
        page.addChild(footer(context));
        return page;
    }

    private OreBox footer(ComponentContext context) {
        OreBox row = row(context, CONTENT_W, 24f);
        row.addChild(button(context, "恢复默认", ButtonVariant.SECONDARY, 116f, this::resetDefaults));
        float doneWidth = CONTENT_W - 116f - 4f;
        row.addChild(button(context, "完成", ButtonVariant.PRIMARY, doneWidth, this::onClose));
        return row;
    }

    private static OreBox sectionHeader(ComponentContext context, String title) {
        OreBox row = new OreBox(context);
        row.style().width(CONTENT_W).height(SECTION_H)
                .direction(dev.hiore.layout.LayoutStyle.Direction.ROW)
                .alignItems(dev.hiore.layout.LayoutStyle.Align.CENTER);
        row.addChild(label(context, "── " + title + " ──", TypeRole.LABEL, CONTENT_W));
        return row;
    }

    private OreBox toggleRow(ComponentContext context, String text,
                             BooleanSupplier getter, Consumer<Boolean> setter) {
        return toggleRowSized(context, text, ROW_H, getter, setter);
    }

    private OreBox compactToggleRow(ComponentContext context, String text,
                                    BooleanSupplier getter, Consumer<Boolean> setter) {
        return toggleRowSized(context, text, COMPACT_ROW_H, getter, setter);
    }

    private OreBox toggleRowSized(ComponentContext context, String text, float height,
                                  BooleanSupplier getter, Consumer<Boolean> setter) {
        return toggleCell(context, text, CONTENT_W, height, getter, setter);
    }

    private OreBox togglePair(ComponentContext context, String left, BooleanSupplier getLeft, Consumer<Boolean> setLeft,
                              String right, BooleanSupplier getRight, Consumer<Boolean> setRight) {
        OreBox pair = row(context, CONTENT_W, ROW_H);
        pair.style().gap(16f);
        pair.addChild(toggleCell(context, left, HALF_W, ROW_H, getLeft, setLeft));
        pair.addChild(toggleCell(context, right, HALF_W, ROW_H, getRight, setRight));
        return pair;
    }

    private OreBox toggleCell(ComponentContext context, String text, float width, float height,
                              BooleanSupplier getter, Consumer<Boolean> setter) {
        OreBox row = row(context, width, height);
        row.addChild(label(context, text, TypeRole.BODY, width - TOGGLE_W - 4f));
        OreToggle toggle = new OreToggle(context);
        toggle.setOn(getter.getAsBoolean());
        toggle.setOnChanged(setter);
        toggle.style().width(TOGGLE_W);
        this.refreshers.add(() -> toggle.setOn(getter.getAsBoolean()));
        row.addChild(toggle);
        return row;
    }

    private OreBox sliderRow(ComponentContext context, String title, float min, float max,
                             Supplier<Float> getter, Consumer<Float> setter,
                             Function<Float, String> formatter) {
        return sliderRowSized(context, title, ROW_H, min, max, getter, setter, formatter);
    }

    private OreBox compactSliderRow(ComponentContext context, String title, float min, float max,
                                    Supplier<Float> getter, Consumer<Float> setter,
                                    Function<Float, String> formatter) {
        return sliderRowSized(context, title, COMPACT_ROW_H, min, max, getter, setter, formatter);
    }

    private OreBox sliderRowSized(ComponentContext context, String title, float height,
                                  float min, float max,
                                  Supplier<Float> getter, Consumer<Float> setter,
                                  Function<Float, String> formatter) {
        OreBox row = row(context, CONTENT_W, height);
        float initial = getter.get();
        OreLabel valueLabel = label(context, title + formatter.apply(initial), TypeRole.BODY, LABEL_W);
        OreSlider slider = new OreSlider(context, SliderMode.CONTINUOUS);
        slider.setValue(normalize(initial, min, max));
        slider.setOnChanged(value -> {
            float actual = min + Math.max(0f, Math.min(1f, value)) * (max - min);
            setter.accept(actual);
            valueLabel.setText(new LiteralText(title + formatter.apply(actual)));
        });
        slider.style().width(CONTROL_W).height(height);
        this.refreshers.add(() -> {
            float current = getter.get();
            slider.setValue(normalize(current, min, max));
            valueLabel.setText(new LiteralText(title + formatter.apply(current)));
        });
        row.addChild(valueLabel);
        row.addChild(slider);
        return row;
    }

    private OreBox sliderRowSizedWidth(ComponentContext context, String title, float height, float width,
                                       float min, float max, Supplier<Float> getter, Consumer<Float> setter,
                                       Function<Float, String> formatter) {
        OreBox row = row(context, width, height);
        float labelWidth = Math.min(88f, width * 0.46f);
        float controlWidth = width - labelWidth - 4f;
        float initial = getter.get();
        OreLabel valueLabel = label(context, title + formatter.apply(initial), TypeRole.BODY, labelWidth);
        OreSlider slider = new OreSlider(context, SliderMode.CONTINUOUS);
        slider.setValue(normalize(initial, min, max));
        slider.setOnChanged(value -> {
            float actual = min + Math.max(0f, Math.min(1f, value)) * (max - min);
            setter.accept(actual);
            valueLabel.setText(new LiteralText(title + formatter.apply(actual)));
        });
        slider.style().width(controlWidth).height(height);
        this.refreshers.add(() -> {
            float current = getter.get();
            slider.setValue(normalize(current, min, max));
            valueLabel.setText(new LiteralText(title + formatter.apply(current)));
        });
        row.addChild(valueLabel);
        row.addChild(slider);
        return row;
    }

    private static OreBox sectionHeaderSized(ComponentContext context, String title, float width) {
        OreBox row = new OreBox(context);
        row.style().width(width).height(SECTION_H)
                .direction(dev.hiore.layout.LayoutStyle.Direction.ROW)
                .alignItems(dev.hiore.layout.LayoutStyle.Align.CENTER);
        row.addChild(label(context, "── " + title + " ──", TypeRole.LABEL, width));
        return row;
    }

    private static OreSegmentedControl segmented(ComponentContext context, List<String> labels,
                                                 int selected, float width, float height) {
        List<IText> texts = new ArrayList<>();
        for (String label : labels) {
            texts.add(new LiteralText(label));
        }
        OreSegmentedControl control = new OreSegmentedControl(context, Orientation.HORIZONTAL, texts);
        control.style().width(width).height(height);
        control.select(selected);
        return control;
    }

    private static OreBox noteRow(ComponentContext context, String text) {
        OreBox row = new OreBox(context);
        row.style().width(CONTENT_W).height(NOTE_H)
                .direction(dev.hiore.layout.LayoutStyle.Direction.ROW)
                .alignItems(dev.hiore.layout.LayoutStyle.Align.CENTER);
        row.addChild(label(context, text, TypeRole.LABEL, NOTE_W));
        return row;
    }

    private static OreBox row(ComponentContext context, float width, float height) {
        OreBox row = new OreBox(context);
        row.style().width(width).height(height)
                .direction(dev.hiore.layout.LayoutStyle.Direction.ROW)
                .alignItems(dev.hiore.layout.LayoutStyle.Align.CENTER)
                .gap(4f);
        return row;
    }

    private static OreBox column(ComponentContext context, float width, float height, float gap) {
        OreBox column = new OreBox(context);
        column.style().width(width).height(height)
                .direction(dev.hiore.layout.LayoutStyle.Direction.COLUMN)
                .gap(gap);
        return column;
    }

    private static OreLabel label(ComponentContext context, String text, TypeRole role, float width) {
        OreLabel label = new OreLabel(context, new LiteralText(text), role,
                LabelOverflow.ELLIPSIS, (int) width);
        label.style().width(width);
        return label;
    }

    private static OreLabel alignedLabel(ComponentContext context, String text, TypeRole role,
                                         float width, TextAlign align) {
        OreLabel label = new OreLabel(context, new LiteralText(text), role,
                LabelOverflow.ELLIPSIS, (int) width, 1, align);
        label.style().width(width);
        return label;
    }

    private static OreLabel centerLabel(ComponentContext context, String text, TypeRole role) {
        return alignedLabel(context, text, role, CONTENT_W, TextAlign.CENTER);
    }

    private static OreButton button(ComponentContext context, String text, ButtonVariant variant,
                                    float width, Runnable action) {
        OreButton button = new OreButton(context, variant, ControlSize.MD, new LiteralText(text), action);
        button.style().width(width);
        return button;
    }

    private static OreButton smallButton(ComponentContext context, String text, ButtonVariant variant,
                                         float width, Runnable action) {
        OreButton button = new OreButton(context, variant, ControlSize.SM, new LiteralText(text), action);
        button.style().width(width).height(COMPACT_ROW_H);
        return button;
    }

    private static float normalize(float value, float min, float max) {
        if (max <= min) {
            return 0f;
        }
        return Math.max(0f, Math.min(1f, (value - min) / (max - min)));
    }

    private static int gridIndex(int value) {
        for (int i = 0; i < IrisAddonConfig.GRID_OPTIONS.length; i++) {
            if (IrisAddonConfig.GRID_OPTIONS[i] == value) {
                return i;
            }
        }
        return 2;
    }

    private static int opticalRaysIndex(int value) {
        for (int i = 0; i < IrisAddonConfig.OPTICAL_RAY_OPTIONS.length; i++) {
            if (IrisAddonConfig.OPTICAL_RAY_OPTIONS[i] == value) {
                return i;
            }
        }
        return 1;
    }

    private static int bladesIndex(int value) {
        for (int i = 0; i < IrisAddonConfig.APERTURE_BLADES.length; i++) {
            if (IrisAddonConfig.APERTURE_BLADES[i] == value) {
                return i;
            }
        }
        return 2;
    }

    private static int resolutionIndex(float value) {
        int best = 0;
        float bestDiff = Float.MAX_VALUE;
        for (int i = 0; i < RESOLUTION_VALUES.length; i++) {
            float diff = Math.abs(RESOLUTION_VALUES[i] - value);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = i;
            }
        }
        return best;
    }

    private static String percent(float value) {
        return Math.round(value * 100f) + "%";
    }

    private static String integer(float value) {
        return Integer.toString(Math.round(value));
    }

    private static String decimal(float value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private SceneModel sceneModel(List<dev.hiore.components.IWidgetFactory<? extends OreWidget>> widgets) {
        try {
            Constructor<SceneModel> constructor = SceneModel.class.getDeclaredConstructor(
                    float.class, float.class, OreTheme.class, Space.class, Space.class, List.class,
                    FitPolicy.class, float.class, float.class, float.class, int.class);
            constructor.setAccessible(true);
            return constructor.newInstance(PANEL_W, panelHeight, IrisAddonTheme.DARK_GLOW,
                    Space.SM, Space.XS, widgets, FitPolicy.CONTAIN, 0.1f, 1f, 4f, guiScale);
        } catch (Throwable throwable) {
            McooLightIrisAddon.LOGGER.warn("Iris 配置面板自定义尺寸不可用，回退 320×200", throwable);
            return new SceneModel(SizeToken.MODAL_W_MD, SizeToken.TOOLTIP_MAX_WIDTH,
                    IrisAddonTheme.DARK_GLOW, Space.SM, Space.XS, widgets);
        }
    }
}
