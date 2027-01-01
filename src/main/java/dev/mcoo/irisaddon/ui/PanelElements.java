package dev.mcoo.irisaddon.ui;

import dev.hiore.components.*;
import dev.hiore.components.platform.IRenderContext;
import dev.hiore.core.geom.Rect2f;
import dev.hiore.theme.ColorRole;
import dev.hiore.theme.Space;
import dev.hiore.theme.TypeRole;
import java.util.function.BooleanSupplier;

/** Small visual primitives shared by the navigation rail and settings groups. */
final class PanelElements {
    private PanelElements() {}

    // Adjacent curves share a centre. Moving an edge inward by d reduces its radius by d.
    static final int PANEL_INSET = Space.SM.value();
    static final int NAV_INSET = Space.XS.value();
    static final int CONTROL_RADIUS = 6;
    static final int CARD_RADIUS = CONTROL_RADIUS + NAV_INSET;
    static final int PANEL_RADIUS = CARD_RADIUS + PANEL_INSET;
    static final int CHOICE_INSET = Space.XXS.value();

    // HiOre packs the radius and size into integers and its SDF has a minimum
    // AA width of 0.75 local units. Quarter units keep half-unit caps circular
    // and let screen-space derivatives set the edge width up to 5x GUI scale.
    private static final float UNITS = 4f;

    static void rounded(IRenderContext g, float x, float y, float w, float h, float radius, int tint) {
        rounded(g, x, y, w, h, radius, tint, 0);
    }

    static void rounded(IRenderContext g, float x, float y, float w, float h, float radius, int tint, float bevel) {
        if (w <= 0 || h <= 0) return;
        g.pushTransform(x, y, 1f / UNITS);
        try {
            g.submitSdfRect(new Rect2f(0, 0, w * UNITS, h * UNITS), tint,
                    Math.min(radius, Math.min(w, h) / 2) * UNITS, bevel * UNITS);
        } finally {
            g.popTransform();
        }
    }

    static void rounded(IRenderContext g, Rect2f b, float radius, int tint) {
        rounded(g, b.x(), b.y(), b.width(), b.height(), radius, tint);
    }

    static OreLabel tint(OreLabel label, ColorRole color) {
        try {
            OreLabel.class.getMethod("setColorOverride", ColorRole.class).invoke(label, color);
        } catch (ReflectiveOperationException ignored) { /* HiOre 1.x */ }
        return label;
    }

    static void clearScrollBackground(OreScrollPane scroll) {
        try {
            OreScrollPane.class.getMethod("setBackgroundVisible", boolean.class).invoke(scroll, false);
        } catch (ReflectiveOperationException ignored) { /* HiOre 1.x */ }
    }

    enum Layer { FRAME, MAIN, RAIL, CONTENT, DOCK }

    static final class Surface extends OreWidget {
        private final Layer layer;
        private float reveal = 1;
        private OreScrollPane scroll;
        private java.util.function.Supplier<VisionMotion> stage;

        void scrolling(OreScrollPane scroll, java.util.function.Supplier<VisionMotion> stage) {
            this.scroll = scroll;
            this.stage = stage;
        }
        Surface(ComponentContext context, Layer layer) {
            super(context);
            this.layer = layer;
        }
        void reveal(float amount) { reveal = amount; }
        void renderGlass(IRenderContext g, Rect2f box) { VisionGlass.surface(g, box, layer); }
        void renderChildBackgrounds(IRenderContext g) {
            if (reveal < 1) g.pushOpacity(reveal);
            try { super.renderBackground(g); }
            finally { if (reveal < 1) g.popOpacity(); }
        }
        @Override public void renderForeground(IRenderContext g) {
            if (scroll != null) {
                stage.get().scroll(g, scroll);
                return;
            }
            if (reveal == 1) {
                super.renderForeground(g);
                return;
            }
            g.pushOpacity(reveal);
            try { super.renderForeground(g); }
            finally { g.popOpacity(); }
        }
        @Override public void renderBackground(IRenderContext g) {
            if (IrisAddonTheme.isVision(context.theme())) {
                if (reveal < 1) g.pushOpacity(reveal);
                try {
                    VisionGlass.surface(g, bounds(), layer);
                    // Scroll backgrounds and text share one fade boundary above this glass.
                    if (scroll == null) super.renderBackground(g);
                } finally {
                    if (reveal < 1) g.popOpacity();
                }
                return;
            } else if (layer == Layer.FRAME) {
                rounded(g, bounds(), PANEL_RADIUS, color(ColorRole.SURFACE_BASE));
            } else if (layer != Layer.MAIN) {
                rounded(g, bounds(), CARD_RADIUS, color(ColorRole.SURFACE_CARD));
            }
            super.renderBackground(g);
        }
    }

    static final class Link extends PanelControl {
        VisionMotion stage;
        private final LiteralText label;
        private final IconKey glyph;
        private final Runnable action;
        private final BooleanSupplier selected;
        private BooleanSupplier floating, minimized;
        private Runnable popOut, releaseAction;
        private boolean popDown, crossed;
        private boolean active;
        private float arrival = 1, warmth, emphasis;

        Link(ComponentContext context, String label, IconKey glyph, BooleanSupplier selected, Runnable action) {
            super(context);
            this.label = new LiteralText(label);
            this.glyph = glyph;
            this.selected = selected;
            active = selected.getAsBoolean();
            emphasis = active ? 1 : 0;
            this.action = action;
            releaseAction = action;
        }

        void windowState(BooleanSupplier floating, BooleanSupplier minimized, Runnable popOut) {
            this.floating = floating;
            this.minimized = minimized;
            this.popOut = popOut;
        }

        private boolean windowLink() { return popOut != null && vision(); }

        private boolean overPop(float x) { return windowLink() && x >= bounds().right()-VisionLayout.arrowWidth(bounds().height()); }

        @Override public boolean pointerDown(float x, float y) {
            if (!super.pointerDown(x, y)) return false;
            popDown = overPop(x);
            crossed = false;
            return true;
        }

        @Override public boolean pointerMove(float x, float y) {
            if (windowLink() && state() == dev.hiore.theme.ControlState.PRESSED && popDown != overPop(x))
                crossed = true;
            return super.pointerMove(x, y);
        }

        @Override public boolean pointerUp(float x, float y) {
            // Let HiOre release capture and reject clicks outside the row. A drag across
            // the divider cancels either action, even when the pointer comes back.
            boolean cancel = crossed || popDown != overPop(x);
            releaseAction = cancel ? null : popDown ? popOut : action;
            try {
                return super.pointerUp(x, y);
            } finally {
                releaseAction = action;
                crossed = popDown = false;
            }
        }

        @Override protected void activate() {
            if (releaseAction != null) releaseAction.run();
        }

        @Override public boolean keyPressed(int key, int mods) {
            if (key == org.lwjgl.glfw.GLFW.GLFW_KEY_ENTER && (mods & org.lwjgl.glfw.GLFW.GLFW_MOD_SHIFT) != 0
                    && isEnabled() && windowLink()) {
                press();
                popOut.run();
                return true;
            }
            return super.keyPressed(key, mods);
        }

        @Override public void update(float seconds) {
            super.update(seconds);
            boolean next = selected.getAsBoolean();
            if (next && !active) arrival = 0;
            active = next;
            boolean hot = hot() || keyboardFocus();
            warmth = animate() ? VisionDynamics.focus(warmth, hot, seconds) : hot ? 1 : 0;
            emphasis = animate() ? VisionDynamics.focus(emphasis, active, seconds) : active ? 1 : 0;
            arrival = next && animate() ? Math.min(1, arrival + seconds / .28f) : 1;
        }

        private float selection() { return arrival == 1 ? 1 : VisionSpring.response(arrival, .05f); }

        @Override public void renderBackground(IRenderContext g) {
            boolean active = selected.getAsBoolean();
            if (vision()) {
                VisionGlass.link(g, stage == null ? null : stage.highlight, bounds(), active,
                        VisionDynamics.ease(warmth), keyboardFocus(), pressure(), selection());
                return;
            }
            if (active || hot() || keyboardFocus()) {
                face(g, CONTROL_RADIUS, color(active ? ColorRole.SURFACE_RAISED_PRESSED
                        : ColorRole.SURFACE_RAISED_HOVER));
            }
        }

        @Override public void renderForeground(IRenderContext g) {
            Rect2f b = bounds();
            boolean active = selected.getAsBoolean();
            ColorRole ink = active ? (vision() ? ColorRole.TEXT_ON_LIGHT : ColorRole.ICON_PRIMARY)
                    : ColorRole.TEXT_SECONDARY;
            boolean compact = vision() && b.width() < 112;
            icon(g, glyph, b.x()+(compact ? 7 : 14), b.y()+(b.height()-12)/2, 12, ink);
            float start = compact ? 24 : 34;
            boolean windowLink = windowLink();
            float room = b.width()-start-(windowLink ? VisionLayout.arrowWidth(b.height())+2 : 6);
            var metrics = context.textMeasurer().measure(label, TypeRole.BODY, vision() ? b.width()*2 : room);
            float x = b.x()+start, y = textCenterY(b.y(), b.height(), metrics);
            if (vision() && metrics.width() > room) {
                textClipped(g, label, x, y, TypeRole.BODY, ink, new Rect2f(x, b.y(), room, b.height()));
            } else {
                boolean scale = stage != null && animate() && stage.beginLabel(x, b.y()+b.height()/2,
                        VisionDynamics.labelScale(warmth, emphasis, metrics.width(), room));
                try { text(g, label, x, y, TypeRole.BODY, ink); }
                finally { if (scale) stage.endLabel(); }
            }
            if (windowLink) renderStatus(g, b, active);
            if (active && !vision()) disc(g, b.right()-12, b.y()+b.height()/2, 1.5f, color(ink));
        }

        private void renderStatus(IRenderContext g, Rect2f b, boolean active) {
            float x = VisionLayout.arrowX(b.right(),b.height()), y = b.y()+b.height()/2;
            float opacity = keyboardFocus() ? 1 : VisionDynamics.ease(warmth);
            if (opacity <= 0) {
                if (minimized.getAsBoolean()) {
                    disc(g, x, y, 2.25f, active ? 0xff226597 : 0xc4c8e4ff);
                    disc(g, x, y, 1.25f, active ? 0xffe3ebf4 : 0xff394659);
                } else if (floating.getAsBoolean()) {
                    disc(g, x, y, 3.5f, 0x267aceff);
                    disc(g, x, y, 2f, active ? 0xff226597 : color(ColorRole.ACCENT_LIP));
                }
                return;
            }
            float radius = Math.min(8, b.height()/2-1);
            int size = Math.clamp(Math.round(2*radius - 4), 8, 12);
            g.pushOpacity(opacity);
            try {
                disc(g, x, y, radius, active ? 0x20182e48 : 0x24ffffff);
                icon(g, IrisAddonPanelIcons.WINDOW_OPEN, x-size/2f, y-size/2f, size,
                        active ? ColorRole.TEXT_ON_LIGHT : ColorRole.TEXT_PRIMARY);
            } finally {
                g.popOpacity();
            }
        }
    }
}
