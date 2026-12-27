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
        if (w <= 0 || h <= 0) return;
        g.pushTransform(x, y, 1f / UNITS);
        try {
            g.submitSdfRect(new Rect2f(0, 0, w * UNITS, h * UNITS), tint,
                    Math.min(radius, Math.min(w, h) / 2) * UNITS, 0);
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

    static final class Surface extends OreWidget {
        private final ColorRole background;
        Surface(ComponentContext context, ColorRole background) {
            super(context);
            this.background = background;
        }
        @Override public void renderBackground(IRenderContext g) {
            rounded(g, bounds(), background == ColorRole.SURFACE_BASE ? PANEL_RADIUS : CARD_RADIUS, color(background));
            super.renderBackground(g);
        }
    }

    static final class Link extends PanelControl {
        private final LiteralText label;
        private final IconKey glyph;
        private final Runnable action;
        private final BooleanSupplier selected;

        Link(ComponentContext context, String label, IconKey glyph, BooleanSupplier selected, Runnable action) {
            super(context);
            this.label = new LiteralText(label);
            this.glyph = glyph;
            this.selected = selected;
            this.action = action;
        }

        @Override protected void activate() { action.run(); }

        @Override public void renderBackground(IRenderContext g) {
            boolean active = selected.getAsBoolean();
            if (active || hot() || keyboardFocus()) {
                face(g, CONTROL_RADIUS, color(active ? ColorRole.SURFACE_RAISED_PRESSED
                        : ColorRole.SURFACE_RAISED_HOVER));
            }
        }

        @Override public void renderForeground(IRenderContext g) {
            Rect2f b = bounds();
            boolean active = selected.getAsBoolean();
            ColorRole ink = active ? ColorRole.ICON_PRIMARY : ColorRole.TEXT_SECONDARY;
            icon(g, glyph, b.x()+14, b.y()+(b.height()-12)/2, 12, ink);
            var metrics = context.textMeasurer().measure(label, TypeRole.BODY, b.width()-40);
            text(g, label, b.x()+34, textCenterY(b.y(), b.height(), metrics), TypeRole.BODY, ink);
            if (active) disc(g, b.right()-12, b.y()+b.height()/2, 1.5f, color(ink));
        }
    }
}
