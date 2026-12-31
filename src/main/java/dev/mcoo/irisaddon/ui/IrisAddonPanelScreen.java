package dev.mcoo.irisaddon.ui;

import dev.hiore.adapter262.HiOreHost;
import dev.hiore.api.FitPolicy;
import dev.hiore.components.ComponentContext;
import dev.hiore.components.LabelOverflow;
import dev.hiore.components.LiteralText;
import dev.hiore.components.OreBox;
import dev.hiore.components.OreLabel;
import dev.hiore.components.OreIcon;
import dev.hiore.components.IconKey;
import dev.hiore.components.OreScrollPane;
import dev.hiore.components.ScrollBarPolicy;
import dev.hiore.core.geom.Insets;
import dev.hiore.theme.ColorRole;
import dev.hiore.layout.LayoutStyle;
import dev.hiore.components.OreWidget;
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
import dev.mcoo.irisaddon.ui.IrisAddonModSwitcher.Brand;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.entrypoint.EntrypointContainer;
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

/** Settings shell with a fixed navigation rail and independent scrolling pages. */
public final class IrisAddonPanelScreen extends Screen {
    private static final float NAV_W = 126f;
    private static final float CONTENT_W = 414f;
    private static final float MAIN_W = CONTENT_W + 36f;
    private static final float PADDING = PanelElements.PANEL_INSET;
    private static final float COLUMN_GAP = 14f;
    private static final float PANEL_W = NAV_W + MAIN_W + COLUMN_GAP + 2 * PADDING;
    private static final int PANEL_H = 446;
    private static final int COMPACT_H = 334;
    private static final float TITLE_H = 38f;
    private static final float PRESET_H = 22f;
    private static final float ROW_H = 22f;
    private static final float COMPACT_ROW_H = 21f;
    private static final float SECTION_H = 19f;
    private static final float NOTE_H = 16f;
    private int guiScale;
    private float panelHeight, pageHeight, bodyHeight;
    private final float rowGap = 5f;
    private OreLabel heading, intro;
    private static final float NOTE_W = CONTENT_W;
    private static final float TOGGLE_W = 30f;
    private static final float HALF_W = (CONTENT_W - 16f) / 2f;
    private static final float SEG_LABEL_W = 128f;
    private static final float SEG_CONTROL_W = CONTENT_W - SEG_LABEL_W - 4f;

    private static final float[] RESOLUTION_VALUES = {0.25f, 0.50f, 0.75f, 1.00f};

    private final List<Runnable> refreshers = new ArrayList<>();

    private HiOreHost host;
    private OreBox root;

    private OreBox currentPage;
    private OreLabel statusLabel;
    private PanelControl.Action themeButton;

    private void cycleTheme() {
        if (host != null && host.isMounted() && theme.cycle(host)) {
            themeButton.setText(new LiteralText(theme.label()));
            flash("临时预览，重开跟随 HiOre");
        }
    }

    private PanelControl.Choice presetControl;
    private PanelControl.Choice beamOcclusionControl;
    private PanelControl.Choice beamGridControl;
    private PanelControl.Choice beamOpticalRaysControl;
    private PanelControl.Choice bloomResolutionControl;
    private PanelControl.Choice starburstBladesControl;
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

    private record Page(String group, String title, String intro, IconKey icon, OreBox body, Brand brand) {
        Page(String group, String title, String intro, IconKey icon, OreBox body) {
            this(group, title, intro, icon, body, IrisAddonModSwitcher.CLAIR);
        }
    }
    private final List<Page> pages = new ArrayList<>();
    private final List<EntrypointContainer<ClairPanelExtension>> extensions =
            FabricLoader.getInstance().getEntrypointContainers("clair:panel", ClairPanelExtension.class);
    private String initialScreen;
    private Consumer<Brand> showBrand;
    private int page;
    private int pendingPage = -1;
    private boolean saved;
    private final IrisAddonTheme theme = new IrisAddonTheme();

    public IrisAddonPanelScreen() {
        this(IrisAddonModSwitcher.SCREEN_ID);
    }

    public IrisAddonPanelScreen(String screenId) {
        super(Component.literal("Clair de Mcoo"));
        initialScreen = screenId;
    }

    @Override
    protected void init() {
        IrisAddonPanelIcons.ensureRegistered();
        saved = false;
        theme.mountFont();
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
        int desired = Math.max(2, Math.round(height * .84f / 400f));
        guiScale = Math.max(2, Math.min(desired, (int) (window.getWidth() / (PANEL_W + 8f))));
        panelHeight = Math.clamp(Math.round(height * .86f / guiScale), COMPACT_H, PANEL_H);
        pageHeight = panelHeight - 2 * PADDING - TITLE_H - PRESET_H - 24f;
        bodyHeight = pageHeight - 36f;

        try {
            this.host = HiOreHost.mount(this, sceneModel(List.of(this::buildRoot)));
        } catch (RuntimeException | LinkageError failure) {
            theme.releaseFont();
            throw failure;
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private void openModSwitcher() {
        if (this.host != null) {
            this.host.openModSwitcher(pages.get(page).brand().id());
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
        try {
            saveConfig();
        } finally {
            theme.releaseFont();
            super.removed();
        }
    }

    private void saveConfig() {
        if (this.saved) {
            return;
        }
        this.saved = true;
        pollSegments();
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

    private OreWidget buildRoot(ComponentContext context) {
        pages.clear();
        pages.add(new Page("灯光与材质", "体积光束", "调整光柱的轮廓、遮挡和落在表面的光斑",
                IrisAddonPanelIcons.BEAM, beamPage(context)));
        pages.add(new Page(null, "光线追踪", "控制光线在玻璃、水面和不同材质之间的传播",
                IrisAddonPanelIcons.ADVANCED, advancedPage(context)));
        pages.add(new Page(null, "激光光路", "调整激光亮芯、光晕与多次反射",
                IrisAddonPanelIcons.LASER, laserPage(context)));
        pages.add(new Page("镜头", "镜头光晕", "让明亮的光源向周围柔和扩散",
                IrisAddonPanelIcons.BLOOM, bloomPage(context)));
        pages.add(new Page(null, "镜头星芒", "用光圈叶片和亮度阈值调整高光的形状",
                IrisAddonPanelIcons.STARBURST, starburstPage(context)));
        for (var extension : extensions) {
            Brand brand = IrisAddonModSwitcher.brand(extension.getProvider().getMetadata().getId());
            for (var item : extension.getEntrypoint().pages()) {
                pages.add(new Page(item.group(), item.title(), item.description(),
                        IrisAddonPanelIcons.extensionIcon(item.icon()), extensionPage(context, item), brand));
            }
        }
        pages.add(new Page(null, "关于模组", "查看当前版本和已加载的联动模组",
                IrisAddonPanelIcons.INFO, aboutPage(context)));
        // Resolve by owner once so resizing preserves the user's last page.
        if (initialScreen != null) {
            for (int i = 0; i < pages.size(); i++) {
                if (initialScreen.equals(pages.get(i).brand().id())) {
                    page = i;
                    break;
                }
            }
            initialScreen = null;
        }
        if (page >= pages.size()) page = 0;
        float innerHeight = panelHeight - 2 * PADDING;
        OreWidget frame = theme.switchable()
                ? new PanelElements.Surface(context, ColorRole.SURFACE_BASE) : new OreBox(context);
        frame.style().width(PANEL_W).height(panelHeight).padding(Insets.uniform(PADDING))
                .direction(LayoutStyle.Direction.ROW).gap(COLUMN_GAP);
        frame.addChild(navigation(context, innerHeight));
        this.root = column(context, MAIN_W, innerHeight, 12f);
        frame.addChild(root);
        root.addChild(titleRow(context));
        root.addChild(presetBar(context));
        this.currentPage = pages.get(page).body();
        this.root.addChild(this.currentPage);
        return frame;
    }

    private OreWidget navigation(ComponentContext c, float height) {
        var nav = new PanelElements.Surface(c, ColorRole.SURFACE_CARD);
        float inset = PanelElements.NAV_INSET;
        float gap = 3f, brandHeight = 34f, groupHeight = 13f, actionHeight = 23f, spacerHeight = 1f;
        nav.style().width(NAV_W).height(height).padding(new Insets(PADDING, inset, inset, inset))
                .direction(LayoutStyle.Direction.COLUMN).gap(gap);
        float w = NAV_W - 2 * inset;
        OreBox brand = row(c, w, brandHeight);
        brand.style().padding(new Insets(0, 0, 0, PADDING - inset));
        OreBox mark = row(c, 28, 28);
        OreLabel name = label(c, "", TypeRole.HEADING, w - 32 - (PADDING - inset));
        brand.addChild(mark);
        brand.addChild(name);
        showBrand = owner -> {
            if (!mark.children().isEmpty()) mark.removeChild(mark.children().get(0));
            // Clair's artwork includes a margin. Extension marks already fill their viewBox.
            int size = owner == IrisAddonModSwitcher.CLAIR ? 28 : 19;
            mark.style().padding(Insets.uniform((28 - size) / 2f));
            mark.addChild(new OreIcon(c, owner.icon(), size, ColorRole.TEXT_PRIMARY));
            name.setText(new LiteralText(owner.name()));
        };
        showBrand.accept(pages.get(page).brand());
        nav.addChild(brand);
        int groups = (int) pages.stream().filter(p -> p.group() != null).count();
        Runnable openHub = IrisAddonModSwitcher.hubAction();
        int actions = openHub == null ? 1 : 2;
        // Keep both actions visible even at compact height with extension pages.
        int gaps = 1 + groups + pages.size() + actions; // brand + spacer + rows, minus one
        float fixedHeight = PADDING + inset + brandHeight + spacerHeight
                + groupHeight * groups + actionHeight * actions + gap * gaps;
        float itemHeight = Math.min(31f, (height - fixedHeight) / pages.size());
        for (int index = 0; index < pages.size(); index++) {
            int i = index;
            Page item = pages.get(i);
            String group = item.group();
            if (group != null) {
                OreBox header = row(c, w, groupHeight);
                header.addChild(row(c, 10f, 1f));
                header.addChild(PanelElements.tint(label(c, group, TypeRole.CAPTION, w-14), ColorRole.TEXT_MUTED));
                nav.addChild(header);
            }
            var link = new PanelElements.Link(c, item.title(), item.icon(), () -> page == i, () -> requestPage(i));
            link.style().width(w).height(itemHeight);
            nav.addChild(link);
        }
        OreBox spacer = row(c, w, spacerHeight);
        spacer.style().flexGrow(1);
        nav.addChild(spacer);
        var menu = new PanelElements.Link(c, "切换模组", IrisAddonPanelIcons.SWITCH, () -> false, this::openModSwitcher);
        menu.style().width(w).height(actionHeight);
        nav.addChild(menu);
        if (openHub != null) {
            var hub = new PanelElements.Link(c, "模组中心", IrisAddonPanelIcons.HUB, () -> false, openHub);
            hub.style().width(w).height(actionHeight);
            nav.addChild(hub);
        }
        return nav;
    }

    private OreBox titleRow(ComponentContext c) {
        OreBox row = row(c, MAIN_W, TITLE_H);
        OreBox copy = column(c, 216, TITLE_H, 3);
        heading = label(c, pages.get(page).title(), TypeRole.TITLE, 216);
        intro = PanelElements.tint(label(c, pages.get(page).intro(), TypeRole.LABEL, 216), ColorRole.TEXT_MUTED);
        copy.addChild(heading);
        copy.addChild(intro);
        row.addChild(copy);
        statusLabel = alignedLabel(c, statusText(), TypeRole.LABEL,
                MAIN_W - 220 - (theme.switchable() ? 90 : 0), TextAlign.END);
        PanelElements.tint(statusLabel, ColorRole.TEXT_SECONDARY);
        row.addChild(statusLabel);
        if (theme.switchable()) {
            themeButton = smallButton(c, theme.label(), ButtonVariant.SECONDARY, 86f, this::cycleTheme);
            row.addChild(themeButton);
        }
        return row;
    }

    /** 顶部常驻性能档位条：Potato / Low / Med / High / Ultra / 自定义 + 存为自定义按钮。 */
    private OreBox presetBar(ComponentContext context) {
        OreBox row = row(context, MAIN_W, PRESET_H);
        float saveBtnW = 86f;
        float labelW = 54f;
        float segW = MAIN_W - labelW - saveBtnW - 8f;
        row.addChild(label(context, "性能档位", TypeRole.LABEL, labelW));

        List<IText> labels = new ArrayList<>();
        for (IrisAddonConfig.Preset p : IrisAddonConfig.Preset.values()) {
            labels.add(new LiteralText(p.label));
        }
        this.presetIndex = IrisAddonConfig.activePreset().ordinal();
        PanelControl.Choice control = new PanelControl.Choice(context, labels);
        control.style().width(segW).height(PRESET_H);
        control.select(this.presetIndex);
        this.presetControl = control;
        this.refreshers.add(() -> {
            this.presetIndex = IrisAddonConfig.activePreset().ordinal();
            control.select(this.presetIndex);
        });
        row.addChild(control);

        PanelControl.Action saveCustom = new PanelControl.Action(context, ButtonVariant.SECONDARY,
                new LiteralText("存为自定义"), () -> {
            IrisAddonConfig.saveCustomPreset();
            refreshAllControls();
            flash("已保存为自定义档位");
        });
        saveCustom.style().width(saveBtnW).height(PRESET_H);
        row.addChild(saveCustom);
        return row;
    }

    private void requestPage(int index) {
        if (index >= 0 && index < pages.size()) {
            this.pendingPage = index;
        }
    }

    private void applyPage(int next) {
        if (this.root == null) {
            return;
        }
        if (next < 0 || next >= pages.size() || next == page) return;
        OreBox nextPage = pages.get(next).body();
        if (this.currentPage != null && this.currentPage != nextPage) {
            this.root.removeChild(this.currentPage);
        }
        this.root.addChild(nextPage);
        this.currentPage = nextPage;
        if (pages.get(page).brand() != pages.get(next).brand()) showBrand.accept(pages.get(next).brand());
        this.page = next;
        heading.setText(new LiteralText(pages.get(next).title()));
        intro.setText(new LiteralText(pages.get(next).intro()));
        this.root.markDirty();
    }

    private OreBox beamPage(ComponentContext context) {
        OreBox body = column(context, CONTENT_W, bodyHeight, rowGap);

        body.addChild(sectionHeader(context, "光束与遮挡"));
        body.addChild(togglePair(context, "Iris 体积光束", IrisAddonConfig::beamEnabled,
                IrisAddonConfig::setBeamEnabled, "实体 3D 模型遮挡",
                IrisAddonConfig::beamEntityOcclusionEnabled, IrisAddonConfig::setBeamEntityOcclusionEnabled));
        body.addChild(occlusionRow(context));
        body.addChild(gridRow(context));
        body.addChild(sectionHeader(context, "光束与光斑亮度"));
        body.addChild(sliderRow(context, "光束亮度：", 0.00f, 3.00f,
                IrisAddonConfig::beamIntensity, IrisAddonConfig::setBeamIntensity,
                IrisAddonPanelScreen::percent));
        body.addChild(sliderRow(context, "光斑亮度：", 0.00f, 3.00f,
                IrisAddonConfig::beamSurfaceLightIntensity, IrisAddonConfig::setBeamSurfaceLightIntensity,
                IrisAddonPanelScreen::percent));
        body.addChild(toggleRow(context, "表面光斑",
                IrisAddonConfig::beamSurfaceLightEnabled, IrisAddonConfig::setBeamSurfaceLightEnabled));
        body.addChild(sectionHeader(context, "光柱轮廓与介质"));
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

        body.addChild(sliderRow(context, "水下散射增强：", 1.00f, 3.50f,
                IrisAddonConfig::beamWaterScatterBoost, IrisAddonConfig::setBeamWaterScatterBoost,
                IrisAddonPanelScreen::decimal));
        return pageWithFooter(context, body);
    }

    // ------------------------------------------------------------------
    // 光线追踪
    // ------------------------------------------------------------------

    private OreBox advancedPage(ComponentContext context) {
        OreBox body = column(context, CONTENT_W, bodyHeight, rowGap);

        // 分类 1：光学折射与追踪（含一键快捷模式）
        body.addChild(sectionHeader(context, "光学快捷模式"));
        OreBox quickBar = row(context, CONTENT_W, COMPACT_ROW_H);
        float qBtnW = (CONTENT_W - 8f) / 3f;
        PanelControl.Action btnAllOn = smallButton(context, "光学全开", ButtonVariant.SECONDARY, qBtnW, () -> {
            IrisAddonConfig.setBeamRefractionEnabled(true);
            IrisAddonConfig.setReflection(true);
            IrisAddonConfig.setPbr(true);
            IrisAddonConfig.setBeamMirror(true);
            IrisAddonConfig.setMetalTint(true);
            IrisAddonConfig.setFresnel(true);
            refreshAllControls();
            flash("已开启全部高级光学");
        });
        PanelControl.Action btnRefractOnly = smallButton(context, "仅水/玻璃折射", ButtonVariant.SECONDARY, qBtnW, () -> {
            IrisAddonConfig.setBeamRefractionEnabled(true);
            IrisAddonConfig.setReflection(false);
            IrisAddonConfig.setPbr(false);
            refreshAllControls();
            flash("已切换：仅保留水与玻璃折射");
        });
        PanelControl.Action btnAllOff = smallButton(context, "高级光学全关", ButtonVariant.SECONDARY, qBtnW, () -> {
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
    // 光晕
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
        body.addChild(toggleRow(context, "展示实体光晕",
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
        body.addChild(sliderRow(context, "亮度曲线：", 0.50f, 3.00f,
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
    // 星芒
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

    private OreBox extensionPage(ComponentContext c, ClairPanelExtension.Page item) {
        if (item.right() == null) {
            return pageWithFooter(c, extensionColumn(c, CONTENT_W, item.left()));
        }
        float width = (CONTENT_W - 12f) / 2;
        OreBox body = row(c, CONTENT_W, bodyHeight);
        body.style().gap(12f).alignItems(LayoutStyle.Align.START);
        body.addChild(extensionColumn(c, width, item.left()));
        body.addChild(extensionColumn(c, width, item.right()));
        return pageWithFooter(c, body);
    }

    private OreBox extensionColumn(ComponentContext c, float width, Consumer<ClairPanelExtension.Column> build) {
        OreBox body = column(c, width, bodyHeight, rowGap);
        build.accept(new ClairPanelExtension.Column() {
            @Override public void section(String title) {
                body.addChild(sectionHeaderSized(c, title, width));
            }

            @Override public void toggle(String title, BooleanSupplier read, Consumer<Boolean> write) {
                body.addChild(toggleCell(c, title, width, ROW_H, read, write));
            }

            @Override public void toggles(String a, BooleanSupplier getA, Consumer<Boolean> setA,
                                          String b, BooleanSupplier getB, Consumer<Boolean> setB) {
                if (width == CONTENT_W) {
                    body.addChild(togglePair(c, a, getA, setA, b, getB, setB));
                    return;
                }
                OreBox pair = row(c, width, ROW_H);
                float cell = (width - 8f) / 2;
                pair.addChild(toggleCell(c, a, cell, ROW_H, getA, setA));
                pair.addChild(toggleCell(c, b, cell, ROW_H, getB, setB));
                body.addChild(pair);
            }

            @Override public void slider(String title, float min, float max, Supplier<Float> read,
                                         Consumer<Float> write, Function<Float, String> format) {
                body.addChild(width == CONTENT_W ? sliderRow(c, title, min, max, read, write, format)
                        : sliderRowSizedWidth(c, title, ROW_H, width, min, max, read, write, format));
            }
        });
        return body;
    }

    private OreBox aboutPage(ComponentContext context) {
        OreBox body = column(context, CONTENT_W, bodyHeight, rowGap);
        body.style().alignItems(dev.hiore.layout.LayoutStyle.Align.CENTER);
        body.addChild(centerLabel(context, "Clair de Mcoo", TypeRole.TITLE));
        body.addChild(centerLabel(context, "v" + addonVersion(), TypeRole.BODY));
        this.aboutPresetLabel = centerLabel(context,
                "当前性能档位：" + IrisAddonConfig.activePreset().label
                        + (IrisAddonConfig.hasCustomPreset() ? "（已存有自定义配置）" : ""),
                TypeRole.LABEL);
        body.addChild(this.aboutPresetLabel);
        body.addChild(centerLabel(context, irisStatusLine(), TypeRole.LABEL));
        body.addChild(centerLabel(context, "Mcoo Lights " + modLabel("mcoo_lights"), TypeRole.LABEL));
        for (var extension : extensions) {
            for (var mod : extension.getEntrypoint().relatedMods()) {
                body.addChild(centerLabel(context, mod.name() + " " + modLabel(mod.id()), TypeRole.LABEL));
            }
        }
        body.addChild(centerLabel(context, "HiOre " + hioreStatusLine(), TypeRole.LABEL));
        body.addChild(centerLabel(context, "GPL-3.0-only · 纯客户端 · 不修改服务端", TypeRole.LABEL));

        return pageWithFooter(context, body);
    }

    // ------------------------------------------------------------------
    // 分段控件行
    // ------------------------------------------------------------------

    private OreBox occlusionRow(ComponentContext context) {
        OreBox row = row(context, CONTENT_W, ROW_H);
        row.addChild(label(context, "遮挡模式", TypeRole.BODY, SEG_LABEL_W));
        this.beamOcclusionIndex = IrisAddonConfig.beamOcclusionGpu() ? 0 : 1;
        PanelControl.Choice control = segmented(context, List.of("GPU DDA", "CPU 2D"),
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
        PanelControl.Choice control = new PanelControl.Choice(context, labels);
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
        PanelControl.Choice control = new PanelControl.Choice(context, labels);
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
        PanelControl.Choice control = segmented(context, List.of("0.25", "0.50", "0.75", "1.00"),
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
        PanelControl.Choice control = new PanelControl.Choice(context, labels);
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
        return version == null ? "开发版" : version;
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
        OreBox page = column(context, MAIN_W, pageHeight, 12f);
        var surface = new PanelElements.Surface(context, ColorRole.SURFACE_CARD);
        surface.style().width(MAIN_W).height(bodyHeight).padding(new Insets(8f, 6f, 8f, 14f));
        float natural = naturalHeight(body);
        body.style().height(natural).flexShrink(0);
        var scroll = new OreScrollPane(context, body, ScrollBarPolicy.AUTO);
        PanelElements.clearScrollBackground(scroll);
        scroll.style().width(MAIN_W - 20f).height(bodyHeight - 16f);
        surface.addChild(scroll);
        page.addChild(surface);
        page.addChild(footer(context));
        return page;
    }

    private static float naturalHeight(OreWidget box) {
        float total = 0;
        boolean horizontal = box.style().direction() == LayoutStyle.Direction.ROW;
        for (OreWidget child : box.children()) {
            float h = child.style().height();
            if (horizontal) {
                h = naturalHeight(child);
                child.style().height(h);
                total = Math.max(total, h);
            } else {
                total += (Float.isFinite(h) && h > 0 ? h : 22f) + box.style().rowGap();
            }
        }
        return total + 3f;
    }

    private OreBox footer(ComponentContext context) {
        OreBox row = row(context, MAIN_W, 24f);
        row.addChild(button(context, "恢复默认", ButtonVariant.GHOST, 76f, this::resetDefaults));
        row.addChild(PanelElements.tint(alignedLabel(context, "更改即时生效", TypeRole.LABEL, MAIN_W-186f, TextAlign.END), ColorRole.TEXT_MUTED));
        row.addChild(row(context, 6, 1));
        row.addChild(button(context, "完成", ButtonVariant.PRIMARY, 92f, this::onClose));
        return row;
    }

    private static OreBox sectionHeader(ComponentContext context, String title) {
        OreBox row = new OreBox(context);
        row.style().width(CONTENT_W).height(SECTION_H)
                .direction(dev.hiore.layout.LayoutStyle.Direction.ROW)
                .alignItems(dev.hiore.layout.LayoutStyle.Align.CENTER);
        row.addChild(PanelElements.tint(label(context, title, TypeRole.HEADING, CONTENT_W), ColorRole.ICON_PRIMARY));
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
        PanelControl.Switch toggle = new PanelControl.Switch(context);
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
        row.addChild(label(context, title.replace("：", ""), TypeRole.BODY, SEG_LABEL_W));
        OreLabel valueLabel = alignedLabel(context, formatter.apply(initial), TypeRole.BODY, 48f, TextAlign.END);
        PanelControl.Range slider = new PanelControl.Range(context);
        slider.setValue(normalize(initial, min, max));
        slider.setOnChanged(value -> {
            float actual = min + Math.max(0f, Math.min(1f, value)) * (max - min);
            setter.accept(actual);
            valueLabel.setText(new LiteralText(formatter.apply(actual)));
        });
        slider.style().width(SEG_CONTROL_W - 52f).height(height);
        this.refreshers.add(() -> {
            float current = getter.get();
            slider.setValue(normalize(current, min, max));
            valueLabel.setText(new LiteralText(formatter.apply(current)));
        });
        row.addChild(slider);
        row.addChild(valueLabel);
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
        PanelControl.Range slider = new PanelControl.Range(context);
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
        row.addChild(PanelElements.tint(label(context, title, TypeRole.HEADING, width), ColorRole.ICON_PRIMARY));
        return row;
    }

    private static PanelControl.Choice segmented(ComponentContext context, List<String> labels,
                                                 int selected, float width, float height) {
        List<IText> texts = new ArrayList<>();
        for (String label : labels) {
            texts.add(new LiteralText(label));
        }
        PanelControl.Choice control = new PanelControl.Choice(context, texts);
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

    private static PanelControl.Action button(ComponentContext context, String text, ButtonVariant variant,
                                    float width, Runnable action) {
        PanelControl.Action button = new PanelControl.Action(context, variant, new LiteralText(text), action);
        button.style().width(width);
        return button;
    }

    private static PanelControl.Action smallButton(ComponentContext context, String text, ButtonVariant variant,
                                         float width, Runnable action) {
        PanelControl.Action button = new PanelControl.Action(context, variant, new LiteralText(text), action);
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
            SceneModel scene = constructor.newInstance(PANEL_W, panelHeight, theme.current(),
                    Space.NONE, Space.XS, widgets, FitPolicy.CONTAIN, 0.1f, 1f, 4f, guiScale);
            if (theme.switchable()) {
                try {
                    return (SceneModel) SceneModel.class.getMethod("withTransparentRoot").invoke(scene);
                } catch (ReflectiveOperationException ignored) { /* Keep the theme's rounded backdrop. */ }
            }
            return scene;
        } catch (Throwable throwable) {
            McooLightIrisAddon.LOGGER.warn("Iris 配置面板自定义尺寸不可用，回退 320×200", throwable);
            return new SceneModel(SizeToken.MODAL_W_MD, SizeToken.TOOLTIP_MAX_WIDTH,
                    theme.current(), Space.NONE, Space.XS, widgets);
        }
    }
}
