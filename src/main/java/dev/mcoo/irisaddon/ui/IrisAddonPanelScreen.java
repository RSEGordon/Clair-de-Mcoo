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
import dev.hiore.components.platform.IInputEvent;
import dev.hiore.components.platform.IText;
import dev.hiore.components.platform.InputEvent;
import dev.hiore.components.scene.SceneModel;
import dev.hiore.theme.ButtonVariant;
import dev.hiore.theme.OreTheme;
import dev.hiore.theme.SizeToken;
import dev.hiore.theme.Space;
import dev.hiore.theme.TypeRole;
import dev.mcoo.irisaddon.IrisAddonConfig;
import dev.mcoo.irisaddon.IrisCompat;
import dev.mcoo.irisaddon.LightStudy;
import dev.mcoo.irisaddon.McooLightIrisAddon;
import dev.mcoo.irisaddon.ui.IrisAddonModSwitcher.Brand;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.entrypoint.EntrypointContainer;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.joml.Vector2f;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** Settings shell with a fixed navigation rail and independent scrolling pages. */
public final class IrisAddonPanelScreen extends Screen implements VisionSurface.Host {
    private static final float NAV_W = 126f;
    private static final float CLASSIC_MAIN_W = 450f;
    private static final float PADDING = PanelElements.PANEL_INSET;
    private static final float COLUMN_GAP = 14f;
    private static final float PANEL_W = NAV_W + CLASSIC_MAIN_W + COLUMN_GAP + 2 * PADDING;
    private static final int PANEL_H = 446;
    private static final int COMPACT_H = 334;
    private static final float TITLE_H = 38f;
    private static final float PRESET_H = 22f;
    private static final float HEADER_ACTION_W = 86f;
    private static final float PRESET_LABEL_W = 54f;
    private static final float ROW_H = 22f;
    private static final float COMPACT_ROW_H = 21f;
    private static final float SECTION_H = 19f;
    private static final float NOTE_H = 16f;
    private int guiScale;
    private float panelHeight, pageHeight, bodyHeight;
    private final float rowGap = 5f;
    private OreLabel heading, intro;
    private float mainWidth, contentWidth, segmentLabelWidth, segmentWidth;
    private VisionLayout layout;
    private OreBox canvas;
    private ComponentContext components;
    private boolean spatial, rebuild;
    private final VisionSurface surface = new VisionSurface();
    private VisionMotion stage;
    private LampPreview preview;
    private static final float TOGGLE_W = 30f;
    private static final float[] RESOLUTION_VALUES = {0.25f, 0.50f, 0.75f, 1.00f};

    private final List<Runnable> refreshers = new ArrayList<>();

    private HiOreHost host;
    private OreWidget root;

    private OreBox currentPage;
    private OreLabel statusLabel;
    private PanelControl.Action themeButton;

    private void cycleTheme() {
        if (host != null && host.isMounted() && theme.cycle(host)) {
            themeButton.setText(new LiteralText(theme.label()));
            rebuild = spatial != IrisAddonTheme.isVision(theme.current());
            flash(IrisAddonTheme.isVision(theme.current()) ? "下次仍使用 Vision" : "临时预览，重开跟随 HiOre");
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
    private final List<Integer> mainHistory = new ArrayList<>();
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
        releasePreview();
        // The Minecraft CJK bitmap has two texels per GUI pixel. A fractional
        // downscale below 2x drops entire strokes. Fit the layout around the font.
        var window = net.minecraft.client.Minecraft.getInstance().getWindow();
        int height = window.getHeight();
        int desired = Math.max(2, Math.round(height * .84f / 400f));
        guiScale = Math.max(2, Math.min(desired, (int) (window.getWidth() / (PANEL_W + 8f))));
        panelHeight = Math.clamp(Math.round(height * .86f / guiScale), COMPACT_H, PANEL_H);
        // Match HiOre's CONTAIN fit so the classic frame keeps its original position and scale.
        float vw = Math.round(window.getGuiScaledWidth() * window.getGuiScale() / (float)guiScale) - 8;
        float vh = Math.round(window.getGuiScaledHeight() * window.getGuiScale() / (float)guiScale) - 8;
        float fit = Math.clamp(Math.min(vw / PANEL_W, vh / panelHeight), .1f, 1f);
        layout = theme.switchable() ? VisionLayout.fit(Math.max(PANEL_W, (float)Math.floor(vw/fit)),
                Math.max(panelHeight, (float)Math.floor(vh/fit))) : VisionLayout.fit(PANEL_W, panelHeight);

        try {
            this.host = HiOreHost.mount(this, sceneModel(List.of(this::buildRoot)));
        } catch (RuntimeException | LinkageError failure) {
            theme.releaseFont();
            throw failure;
        }
    }

    boolean livePreview() {
        return spatial && minecraft.level != null;
    }

    @Override public boolean hasVisionSurface() {
        return surface.active();
    }

    /** Convert a flat framebuffer position into a position on the visible HUD. */
    public Vector2f projected(float x, float y) {
        return surface.projected(x, y);
    }

    public IInputEvent adjustPointer(IInputEvent event) {
        if (!spatial) return event;
        if (stage != null) stage.input(event.kind());
        return switch (event.kind()) {
            case POINTER_MOVE, POINTER_DOWN, POINTER_UP, WHEEL -> {
                var p = surface.pointer(event.x(), event.y(), guiScale);
                yield p == null ? event : new InputEvent(event.kind(), p.x, p.y, event.code(),
                        event.modifiers(), event.character());
            }
            default -> event;
        };
    }

    @Override
    protected void extractBlurredBackground(GuiGraphicsExtractor graphics) {
        if (!livePreview()) super.extractBlurredBackground(graphics);
    }

    @Override
    protected void extractMenuBackground(GuiGraphicsExtractor graphics) {
        // Screen has already blurred the world or panorama according to the user's menu setting.
        if (spatial) {
            if (!livePreview()) graphics.fillGradient(0, 0, width, height, 0x18091021, 0x52080d1c);
        } else {
            super.extractMenuBackground(graphics);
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
        if (exiting()) {
            if (stage.finished() && minecraft.gui.screen() == this) super.onClose();
            return;
        }
        if (stage != null) {
            var request = stage.takeRequest();
            if (request != null) {
                switch (request.action()) {
                    case SHOW -> showMain(request.page());
                    case FLOAT -> popOut(request.page());
                    case CLOSE -> closePage(request.page());
                }
                stage.arrive(request);
                host.scene().tree().invalidate();
            }
        } else if (pendingPage >= 0) {
            applyPage(pendingPage);
            pendingPage = -1;
        }
        pollSegments();
        if (rebuild) {
            host.scene().tree().clearFocus();
            releasePreview();
            canvas.removeChild(canvas.children().get(0));
            canvas.addChild(buildFrame(components));
            host.scene().tree().invalidate();
        }
        if (preview != null && preview.parent() != null) {
            LightStudy.Mode mode = sampleMode();
            preview.tick(mode == null ? LightStudy.Mode.BEAM : mode);
        }
        updateStatus();
    }

    private void releasePreview() {
        pendingPage = -1;
        mainHistory.clear();
        stage = null;
        surface.close();
        if (preview != null) preview.close();
        preview = null;
    }

    public boolean exiting() { return stage != null && stage.closing(); }

    @Override
    public void onClose() {
        if (exiting()) return;
        saveConfig();
        if (stage != null && stage.beginExit()) return;
        super.onClose();
    }

    @Override
    public void removed() {
        try {
            saveConfig();
        } finally {
            releasePreview();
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
                    flash(spatial ? "请先存为自定义" : "尚未保存自定义档位，请点右侧「存为自定义」");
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
        if (stage != null) stage.notice(text, flashUntilNanos);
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
            if (!spatial && this.flashNotice != null && System.nanoTime() < this.flashUntilNanos) {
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
        if (!theme.switchable()) return buildFrame(context);
        components = context;
        canvas = new OreBox(context);
        canvas.style().width(layout.width()).height(layout.height());
        canvas.addChild(buildFrame(context));
        return canvas;
    }

    private OreWidget buildFrame(ComponentContext context) {
        rebuild = false;
        spatial = IrisAddonTheme.isVision(theme.current());
        mainWidth = spatial ? layout.inspector() - 2 * PADDING : CLASSIC_MAIN_W;
        contentWidth = mainWidth - (spatial ? 28 : 36);
        segmentLabelWidth = spatial ? Math.min(96, Math.round(contentWidth * .37f)) : 128;
        segmentWidth = contentWidth - segmentLabelWidth - 4;
        pageHeight = spatial ? layout.sideHeight() - 2 * PADDING - 48 - 8
                             : panelHeight - 2 * PADDING - TITLE_H - PRESET_H - 24f;
        bodyHeight = spatial ? pageHeight : pageHeight - 36f;
        refreshers.clear();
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
        if (spatial) return visionFrame(context);
        float innerHeight = panelHeight - 2 * PADDING;
        OreWidget frame = theme.switchable()
                ? new PanelElements.Surface(context, PanelElements.Layer.FRAME) : new OreBox(context);
        frame.style().width(PANEL_W).height(panelHeight).padding(Insets.uniform(PADDING))
                .direction(LayoutStyle.Direction.ROW).gap(COLUMN_GAP);
        if (theme.switchable()) frame.style().position(LayoutStyle.Position.ABSOLUTE)
                .left(Math.round((layout.width() - PANEL_W) / 2)).top(Math.round((layout.height() - panelHeight) / 2));
        frame.addChild(navigation(context, innerHeight));
        this.root = new PanelElements.Surface(context, PanelElements.Layer.MAIN);
        root.style().width(mainWidth).height(innerHeight).direction(LayoutStyle.Direction.COLUMN).gap(12f);
        frame.addChild(root);
        root.addChild(titleRow(context));
        root.addChild(presetBar(context));
        this.currentPage = pages.get(page).body();
        this.root.addChild(this.currentPage);
        return frame;
    }

    private LightStudy.Mode sampleMode() {
        IconKey icon = pages.get(page).icon();
        if (icon.equals(IrisAddonPanelIcons.BEAM)) return LightStudy.Mode.BEAM;
        if (icon.equals(IrisAddonPanelIcons.ADVANCED)) return LightStudy.Mode.OPTICS;
        if (icon.equals(IrisAddonPanelIcons.LASER)) return LightStudy.Mode.LASER;
        if (icon.equals(IrisAddonPanelIcons.BLOOM)) return LightStudy.Mode.BLOOM;
        if (icon.equals(IrisAddonPanelIcons.STARBURST)) return LightStudy.Mode.STAR;
        return null;
    }

    private OreWidget visionFrame(ComponentContext c) {
        root = currentPage = null;
        statusLabel = heading = intro = null;
        stage = new VisionMotion(c, layout, guiScale, surface);
        float edge = layout.edge(), center = layout.centerX();
        // In a world leave the entire background to Minecraft. No lamp texture or sampling jobs.
        if (minecraft.level == null) {
            float size = (float)Math.floor(layout.sampleSize());
            preview = new LampPreview(c, Math.clamp((int)(size * guiScale), 256, 512));
            preview.style().width(size).height(size);
            stage.place(preview, Math.round(center-size/2), Math.round((layout.height()-size)/2), VisionDynamics.Role.LAMP);
        }
        stage.place(navigation(c, layout.sideHeight()), edge, edge, VisionDynamics.Role.RAIL);

        stage.docks = new VisionDocks(c, stage, layout);
        float presets = Math.min(416, layout.centerWidth());
        var top = dock(c, presets);
        top.style().justifyContent(LayoutStyle.Justify.CENTER);
        var title = dockCaption(c, centerLabelSized(c, "性能档位", PRESET_LABEL_W));
        var choices = presetChoices(c, presets, VisionLayout.BUTTON);
        top.addChild(title);
        top.addChild(choices);
        stage.docks.mount(top, VisionDynamics.Role.TOP, w -> {
            float label = presets >= 318 ? PRESET_LABEL_W : Math.min(PRESET_LABEL_W, Math.round((w-presets)*.4f));
            sizeCaption(title, label, PRESET_LABEL_W);
            choices.style().width(Math.min(648, w-2*PADDING-label));
        });

        // Global actions stay reachable even after the last settings window is closed.
        float width = Math.min(404, layout.centerWidth());
        var bottom = dock(c, width);
        bottom.style().gap(4);
        boolean compact = width < 300;
        float statusWidth = width >= 390 ? width - 314 : 0;
        float themeWidth = compact ? 35 : HEADER_ACTION_W;
        float saveWidth = compact ? 60 : 72;
        float remaining = width - 2*PADDING - themeWidth - saveWidth - 16 - statusWidth;
        float resetWidth = Math.round(remaining*.56f);
        themeButton = button(c, compact ? "主题" : theme.label(), ButtonVariant.SECONDARY, themeWidth, this::cycleTheme);
        if (!compact) themeButton.showThemeIcon();
        statusLabel = PanelElements.tint(centerLabelSized(c, statusText(), 76), ColorRole.TEXT_SECONDARY);
        var status = dockCaption(c, statusLabel);
        var reset = button(c, "恢复默认", ButtonVariant.GHOST, resetWidth, this::resetDefaults);
        var save = saveButton(c, saveWidth, VisionLayout.BUTTON);
        var done = button(c, "完成", ButtonVariant.PRIMARY, remaining-resetWidth, this::onClose);
        bottom.addChild(themeButton);
        bottom.addChild(status);
        bottom.addChild(reset);
        bottom.addChild(save);
        bottom.addChild(done);
        stage.docks.mount(bottom, VisionDynamics.Role.BOTTOM, w -> {
            float extra = w - width;
            // Cap button growth on wide monitors. The status area takes the remaining space.
            float themeGrow = Math.min(20, Math.round(extra*.1f));
            float resetGrow = Math.min(36, Math.round(extra*.16f));
            float saveGrow = Math.min(34, Math.round(extra*.14f));
            float doneGrow = Math.min(40, Math.round(extra*.18f));
            themeButton.style().width(themeWidth + themeGrow);
            reset.style().width(resetWidth + resetGrow);
            save.style().width(saveWidth + saveGrow);
            done.style().width(remaining - resetWidth + doneGrow);
            sizeCaption(status, statusWidth + extra - themeGrow - resetGrow - saveGrow - doneGrow, 76);
        });
        mountPage(page, 0);
        if (flashNotice != null) stage.notice(flashNotice, flashUntilNanos);
        return stage;
    }

    private static OreLabel centerLabelSized(ComponentContext c, String text, float width) {
        return alignedLabel(c, text, TypeRole.LABEL, width, TextAlign.CENTER);
    }

    private static PanelElements.Surface dockCaption(ComponentContext c, OreLabel label) {
        var holder = new PanelElements.Surface(c, PanelElements.Layer.FRAME);
        holder.style().height(VisionLayout.BUTTON).justifyContent(LayoutStyle.Justify.CENTER)
                .alignItems(LayoutStyle.Align.CENTER);
        label.style().flexShrink(0);
        holder.addChild(label);
        return holder;
    }

    private static void sizeCaption(PanelElements.Surface holder, float width, float full) {
        holder.style().width(width);
        holder.reveal(VisionDynamics.ease((width-full+12)/12));
    }

    private static OreWidget dock(ComponentContext c, float width) {
        var dock = new PanelElements.Surface(c, PanelElements.Layer.DOCK);
        dock.style().width(width).height(VisionLayout.DOCK).direction(LayoutStyle.Direction.ROW)
                .padding(Insets.uniform(PADDING)).alignItems(LayoutStyle.Align.CENTER);
        return dock;
    }

    private OreWidget navigation(ComponentContext c, float height) {
        var nav = new PanelElements.Surface(c, PanelElements.Layer.RAIL);
        float inset = spatial ? VisionLayout.INSET : PanelElements.NAV_INSET;
        float top = spatial ? VisionLayout.INSET : PADDING;
        float width = spatial ? layout.rail() : NAV_W;
        float gap = 3f, brandHeight = 34f, groupHeight = 13f, actionHeight = spatial ? VisionLayout.BUTTON : 23f, spacerHeight = 1f;
        nav.style().width(width).height(height).padding(new Insets(top, inset, inset, inset))
                .direction(LayoutStyle.Direction.COLUMN).gap(gap);
        float w = width - 2 * inset;
        float brandInset = spatial ? 0 : PADDING - inset;
        OreBox brand = row(c, w, brandHeight);
        brand.style().padding(new Insets(0, 0, 0, brandInset));
        OreBox mark = row(c, 28, 28);
        OreLabel name = label(c, "", TypeRole.HEADING, w - 32 - brandInset);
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
        float fixedHeight = top + inset + brandHeight + spacerHeight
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
            var link = new PanelElements.Link(c, item.title(), item.icon(),
                    () -> stage == null ? page == i : stage.mainPage() == i, () -> requestPage(i));
            if (spatial) stage.category(link);
            if (spatial) link.windowState(() -> stage.floating(i), () -> stage.folded(i),
                    () -> stage.request(i, VisionMotion.Action.FLOAT));
            link.style().width(w).height(itemHeight);
            nav.addChild(link);
        }
        OreBox spacer = row(c, w, spacerHeight);
        spacer.style().flexGrow(1);
        nav.addChild(spacer);
        var menu = new PanelElements.Link(c, "切换模组", IrisAddonPanelIcons.SWITCH, () -> false, this::openModSwitcher);
        menu.style().width(w).height(actionHeight);
        if (spatial) menu.stage = stage;
        nav.addChild(menu);
        if (openHub != null) {
            var hub = new PanelElements.Link(c, "模组中心", IrisAddonPanelIcons.HUB, () -> false, openHub);
            hub.style().width(w).height(actionHeight);
            if (spatial) hub.stage = stage;
            nav.addChild(hub);
        }
        return nav;
    }

    private OreBox titleRow(ComponentContext c) {
        OreBox row = row(c, mainWidth, TITLE_H);
        OreBox copy = column(c, 216, TITLE_H, 3);
        heading = label(c, pages.get(page).title(), TypeRole.TITLE, 216);
        intro = PanelElements.tint(label(c, pages.get(page).intro(), TypeRole.LABEL, 216), ColorRole.TEXT_MUTED);
        copy.addChild(heading);
        copy.addChild(intro);
        row.addChild(copy);
        statusLabel = alignedLabel(c, statusText(), TypeRole.LABEL,
                mainWidth - 220 - (theme.switchable() ? 90 : 0), TextAlign.END);
        PanelElements.tint(statusLabel, ColorRole.TEXT_SECONDARY);
        row.addChild(statusLabel);
        if (theme.switchable()) {
            themeButton = smallButton(c, theme.label(), ButtonVariant.SECONDARY, HEADER_ACTION_W, this::cycleTheme);
            themeButton.showThemeIcon();
            row.addChild(themeButton);
        }
        return row;
    }

    /** 顶部常驻性能档位条：Potato / Low / Med / High / Ultra / 自定义 + 存为自定义按钮。 */
    private OreBox presetBar(ComponentContext context) {
        OreBox row = row(context, mainWidth, PRESET_H);
        float segW = mainWidth - PRESET_LABEL_W - HEADER_ACTION_W - 8f;
        row.addChild(label(context, "性能档位", TypeRole.LABEL, PRESET_LABEL_W));
        row.addChild(presetChoices(context, segW, PRESET_H));
        row.addChild(saveButton(context, HEADER_ACTION_W, PRESET_H));
        return row;
    }

    private PanelControl.Choice presetChoices(ComponentContext context, float segW, float height) {
        List<IText> labels = new ArrayList<>();
        for (IrisAddonConfig.Preset p : IrisAddonConfig.Preset.values()) {
            labels.add(new LiteralText(p.label));
        }
        this.presetIndex = IrisAddonConfig.activePreset().ordinal();
        PanelControl.Choice control = new PanelControl.Choice(context, labels);
        control.style().width(segW).height(height);
        control.select(this.presetIndex);
        this.presetControl = control;
        this.refreshers.add(() -> {
            this.presetIndex = IrisAddonConfig.activePreset().ordinal();
            control.select(this.presetIndex);
        });
        return control;
    }

    private PanelControl.Action saveButton(ComponentContext context, float width, float height) {
        PanelControl.Action saveCustom = new PanelControl.Action(context, ButtonVariant.SECONDARY,
                new LiteralText("存为自定义"), () -> {
            IrisAddonConfig.saveCustomPreset();
            refreshAllControls();
            flash("已保存为自定义档位");
        });
        saveCustom.style().width(width).height(height);
        return saveCustom;
    }

    private void requestPage(int index) {
        if (index < 0 || index >= pages.size()) return;
        if (stage != null) stage.request(index, VisionMotion.Action.SHOW);
        else pendingPage = index;
    }

    // Move the existing scroll pane between hosts. Its controls, scroll and refresh
    // callbacks belong to the page, even when the window is closed or minimized.
    private void detachBody(int index) {
        var body = pages.get(index).body();
        var tree = host.scene().tree();
        for (var w = tree.focused(); w != null; w = w.parent()) {
            if (w == body) { tree.clearFocus(); break; }
        }
        body.parent().removeChild(body);
    }

    private void closePage(int index) {
        if (!stage.opened(index)) return;
        detachBody(index);
        stage.removePage(index);
    }

    private void showMain(int index) {
        int previous = stage.mainPage();
        if (previous == index) {
            stage.focusPage(index);
            return;
        }
        if (stage.floating(index)) closePage(index);
        mainHistory.remove(Integer.valueOf(index));
        if (previous >= 0) {
            mainHistory.add(previous);
            detachBody(previous);
        }
        if (pages.get(page).brand() != pages.get(index).brand()) showBrand.accept(pages.get(index).brand());
        page = index;
        mountPage(index, 0);
    }

    private void popOut(int index) {
        if (stage.floating(index)) {
            stage.focusPage(index);
            return;
        }
        mainHistory.remove(Integer.valueOf(index));
        if (stage.mainPage() == index) {
            // As with tearing off a tab, prefer the last page seen in the inspector.
            if (!mainHistory.isEmpty()) {
                int previous = mainHistory.removeLast();
                showMain(previous);
                mainHistory.remove(Integer.valueOf(index));
            } else {
                closePage(index);
            }
        }
        mountPage(index, stage.freeSlot());
    }

    private void mountPage(int index, int slot) {
        Page item = pages.get(index);
        float height = layout.windowHeight(slot);
        var main = slot == 0 ? stage.mainWindow() : null;
        // Keep the inspector's frame, position and spring when only its contents change.
        var panel = main == null ? new PanelElements.Surface(components, PanelElements.Layer.MAIN)
                : main.widget;
        if (main != null) {
            panel.removeChild(panel.children().get(0));
            main.describe(index, item.title(), item.icon());
        }
        panel.style().width(layout.inspector()).height(height).padding(Insets.uniform(PADDING))
                .direction(LayoutStyle.Direction.COLUMN).gap(8);
        var title = column(components, mainWidth, 48, 0);
        var bar = row(components, mainWidth, 32);
        bar.style().padding(new Insets(0, 0, 0, 10)).gap(7);
        bar.addChild(new OreIcon(components, item.icon(), 14, ColorRole.ICON_PRIMARY));
        bar.addChild(label(components, item.title(), TypeRole.TITLE, mainWidth - (slot == 0 ? 92 : 116)));
        title.addChild(bar);
        var description = row(components, mainWidth, 16);
        description.style().padding(new Insets(0, 10, 0, 10));
        description.addChild(PanelElements.tint(label(components, item.intro(), TypeRole.LABEL,
                mainWidth-20), ColorRole.TEXT_MUTED));
        title.addChild(description);
        panel.addChild(title);

        var body = item.body();
        float available = height - 2*PADDING - 48 - 8;
        body.style().height(available);
        var content = body.children().get(0);
        content.style().height(available);
        content.children().get(0).style().height(available - 22);
        panel.addChild(body);
        if (main == null) stage.openPage(index, slot, item.title(), item.icon(), panel);
        else stage.focusPage(index);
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
        OreBox body = column(context, contentWidth, bodyHeight, rowGap);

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
        OreBox body = column(context, contentWidth, bodyHeight, rowGap);

        // 分类 1：光学折射与追踪（含一键快捷模式）
        body.addChild(sectionHeader(context, "光学快捷模式"));
        OreBox quickBar = row(context, contentWidth, COMPACT_ROW_H);
        float qBtnW = (contentWidth - 8f) / 3f;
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
        body.addChild(compactToggleRow(context, spatial ? "默认 LabPBR，缺图用内置材质" : "未声明格式按 LabPBR 读取，缺少贴图时使用内置材质",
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
        OreBox body = column(context, contentWidth, bodyHeight, rowGap);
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
        body.addChild(noteRow(context, spatial ? "各光路单独计次，含全反射，不含透射。" : "每条光路单独计次。全反射计入上限，透射不计次。"));
        body.addChild(noteRow(context, spatial ? "射程由灯具控制，展宽为 0% 时保持等宽。" : "射程由灯具控制。展宽设为 0% 时，反射光束保持等宽。"));
        return pageWithFooter(context, body);
    }

    private OreBox bloomPage(ComponentContext context) {
        OreBox body = column(context, contentWidth, bodyHeight, rowGap);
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
        body.addChild(noteRow(context, spatial ? "降低光晕分辨率可减轻 GPU 负担。" : "分辨率比例越低越省 GPU；切换后自动重建 Bloom 目标"));
        return pageWithFooter(context, body);
    }

    // ------------------------------------------------------------------
    // 星芒
    // ------------------------------------------------------------------

    private OreBox starburstPage(ComponentContext context) {
        OreBox body = column(context, contentWidth, bodyHeight, rowGap);
        body.addChild(sectionHeader(context, "镜头光圈星芒总控"));
        body.addChild(toggleRow(context, "镜头星芒总开关",
                IrisAddonConfig::starburstEnabled, IrisAddonConfig::setStarburstEnabled));
        body.addChild(toggleRow(context, "世界/Voxy 方块星芒",
                IrisAddonConfig::starburstWorldBlocksEnabled, IrisAddonConfig::setStarburstWorldBlocksEnabled));
        body.addChild(toggleRow(context, "烟花星芒",
                IrisAddonConfig::fireworkStarsEnabled, IrisAddonConfig::setFireworkStarsEnabled));
        body.addChild(starburstBladesRow(context));
        OreBox note = row(context, contentWidth, NOTE_H);
        this.starburstNoteLabel = label(context, bladeNote(IrisAddonConfig.starburstApertureBlades()),
                TypeRole.LABEL, contentWidth);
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
        if (spatial && item.right() != null) {
            return pageWithFooter(c, extensionColumn(c, contentWidth, item.left().andThen(item.right())));
        }
        if (item.right() == null) {
            return pageWithFooter(c, extensionColumn(c, contentWidth, item.left()));
        }
        float width = (contentWidth - 12f) / 2;
        OreBox body = row(c, contentWidth, bodyHeight);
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
                if (width == contentWidth) {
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
                body.addChild(width == contentWidth ? sliderRow(c, title, min, max, read, write, format)
                        : sliderRowSizedWidth(c, title, ROW_H, width, min, max, read, write, format));
            }
        });
        return body;
    }

    private OreBox aboutPage(ComponentContext context) {
        OreBox body = column(context, contentWidth, bodyHeight, rowGap);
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
        OreBox row = row(context, contentWidth, ROW_H);
        row.addChild(label(context, "遮挡模式", TypeRole.BODY, segmentLabelWidth));
        this.beamOcclusionIndex = IrisAddonConfig.beamOcclusionGpu() ? 0 : 1;
        PanelControl.Choice control = segmented(context, List.of("GPU DDA", "CPU 2D"),
                this.beamOcclusionIndex, segmentWidth, ROW_H);
        this.beamOcclusionControl = control;
        this.refreshers.add(() -> {
            this.beamOcclusionIndex = IrisAddonConfig.beamOcclusionGpu() ? 0 : 1;
            control.select(this.beamOcclusionIndex);
        });
        row.addChild(control);
        return row;
    }

    private OreBox gridRow(ComponentContext context) {
        OreBox row = row(context, contentWidth, ROW_H);
        row.addChild(label(context, "射线栅格精度", TypeRole.BODY, segmentLabelWidth));
        this.beamGridIndex = gridIndex(IrisAddonConfig.beamGridSize());
        List<IText> labels = new ArrayList<>();
        for (int option : IrisAddonConfig.GRID_OPTIONS) {
            labels.add(new LiteralText(Integer.toString(option)));
        }
        PanelControl.Choice control = new PanelControl.Choice(context, labels);
        control.style().width(segmentWidth).height(ROW_H);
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
        OreBox row = row(context, contentWidth, COMPACT_ROW_H);
        row.addChild(label(context, "光学基础射线数", TypeRole.BODY, segmentLabelWidth));
        this.beamOpticalRaysIndex = opticalRaysIndex(IrisAddonConfig.beamOpticalRays());
        List<IText> labels = new ArrayList<>();
        for (int option : IrisAddonConfig.OPTICAL_RAY_OPTIONS) {
            labels.add(new LiteralText(Integer.toString(option)));
        }
        PanelControl.Choice control = new PanelControl.Choice(context, labels);
        control.style().width(segmentWidth).height(COMPACT_ROW_H);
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
        OreBox row = row(context, contentWidth, ROW_H);
        row.addChild(label(context, "分辨率比例", TypeRole.BODY, segmentLabelWidth));
        this.bloomResolutionIndex = resolutionIndex(IrisAddonConfig.bloomResolutionScale());
        PanelControl.Choice control = segmented(context, List.of("0.25", "0.50", "0.75", "1.00"),
                this.bloomResolutionIndex, segmentWidth, ROW_H);
        this.bloomResolutionControl = control;
        this.refreshers.add(() -> {
            this.bloomResolutionIndex = resolutionIndex(IrisAddonConfig.bloomResolutionScale());
            control.select(this.bloomResolutionIndex);
        });
        row.addChild(control);
        return row;
    }

    private OreBox starburstBladesRow(ComponentContext context) {
        OreBox row = row(context, contentWidth, ROW_H);
        row.addChild(label(context, "光圈叶片数", TypeRole.BODY, segmentLabelWidth));
        this.starburstBladesIndex = bladesIndex(IrisAddonConfig.starburstApertureBlades());
        List<IText> labels = new ArrayList<>();
        for (int option : IrisAddonConfig.APERTURE_BLADES) {
            labels.add(new LiteralText(Integer.toString(option)));
        }
        PanelControl.Choice control = new PanelControl.Choice(context, labels);
        control.style().width(segmentWidth).height(ROW_H);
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
        OreBox page = column(context, mainWidth, pageHeight, spatial ? 8f : 12f);
        var surface = new PanelElements.Surface(context, PanelElements.Layer.CONTENT);
        float left = spatial ? 10 : 14;
        float vertical = spatial ? 11 : 8;
        surface.style().width(mainWidth).height(bodyHeight).padding(new Insets(vertical, 6f, vertical, left));
        float natural = naturalHeight(body);
        body.style().height(natural).flexShrink(0);
        var scroll = new OreScrollPane(context, body, ScrollBarPolicy.AUTO);
        PanelElements.clearScrollBackground(scroll);
        scroll.style().width(mainWidth - left - 6f).height(bodyHeight - 2 * vertical);
        if (spatial) surface.scrolling(scroll, () -> stage);
        surface.addChild(scroll);
        page.addChild(surface);
        if (!spatial) page.addChild(footer(context));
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
        OreBox row = row(context, mainWidth, VisionLayout.BUTTON);
        row.addChild(button(context, "恢复默认", ButtonVariant.GHOST, 76f, this::resetDefaults));
        row.addChild(PanelElements.tint(alignedLabel(context, "更改即时生效", TypeRole.LABEL, mainWidth-186f, TextAlign.END), ColorRole.TEXT_MUTED));
        row.addChild(row(context, 6, 1));
        row.addChild(button(context, "完成", ButtonVariant.PRIMARY, 92f, this::onClose));
        return row;
    }

    private OreBox sectionHeader(ComponentContext context, String title) {
        OreBox row = new OreBox(context);
        row.style().width(contentWidth).height(SECTION_H)
                .direction(dev.hiore.layout.LayoutStyle.Direction.ROW)
                .alignItems(dev.hiore.layout.LayoutStyle.Align.CENTER);
        row.addChild(PanelElements.tint(label(context, title, TypeRole.HEADING, contentWidth), ColorRole.ICON_PRIMARY));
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
        return toggleCell(context, text, contentWidth, height, getter, setter);
    }

    private OreBox togglePair(ComponentContext context, String left, BooleanSupplier getLeft, Consumer<Boolean> setLeft,
                              String right, BooleanSupplier getRight, Consumer<Boolean> setRight) {
        if (spatial) {
            OreBox stack = column(context, contentWidth, 2 * ROW_H + rowGap, rowGap);
            stack.addChild(toggleRow(context, left, getLeft, setLeft));
            stack.addChild(toggleRow(context, right, getRight, setRight));
            return stack;
        }
        OreBox pair = row(context, contentWidth, ROW_H);
        pair.style().gap(16f);
        pair.addChild(toggleCell(context, left, (contentWidth - 16f) / 2f, ROW_H, getLeft, setLeft));
        pair.addChild(toggleCell(context, right, (contentWidth - 16f) / 2f, ROW_H, getRight, setRight));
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
        OreBox row = row(context, contentWidth, height);
        float initial = getter.get();
        row.addChild(label(context, title.replace("：", ""), TypeRole.BODY, segmentLabelWidth));
        OreLabel valueLabel = alignedLabel(context, formatter.apply(initial), TypeRole.BODY, 48f, TextAlign.END);
        PanelControl.Range slider = new PanelControl.Range(context);
        slider.setValue(normalize(initial, min, max));
        slider.setOnChanged(value -> {
            float actual = min + Math.max(0f, Math.min(1f, value)) * (max - min);
            setter.accept(actual);
            valueLabel.setText(new LiteralText(formatter.apply(actual)));
        });
        slider.style().width(segmentWidth - 52f).height(height);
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

    private OreBox noteRow(ComponentContext context, String text) {
        OreBox row = new OreBox(context);
        row.style().width(contentWidth).height(NOTE_H)
                .direction(dev.hiore.layout.LayoutStyle.Direction.ROW)
                .alignItems(dev.hiore.layout.LayoutStyle.Align.CENTER);
        row.addChild(label(context, text, TypeRole.LABEL, contentWidth));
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

    private OreLabel centerLabel(ComponentContext context, String text, TypeRole role) {
        return alignedLabel(context, text, role, contentWidth, TextAlign.CENTER);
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
            SceneModel scene = constructor.newInstance(layout.width(), layout.height(), theme.current(),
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
