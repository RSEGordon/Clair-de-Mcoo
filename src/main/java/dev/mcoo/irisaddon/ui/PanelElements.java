package dev.mcoo.irisaddon.ui;

import dev.hiore.components.*;
import dev.hiore.components.platform.IRenderContext;
import dev.hiore.core.geom.Rect2f;
import dev.hiore.theme.ColorRole;
import dev.hiore.theme.ControlState;
import dev.hiore.theme.TypeRole;
import java.util.function.BooleanSupplier;

/** Small visual primitives shared by the navigation rail and settings groups. */
final class PanelElements {
    private PanelElements() {}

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
            Rect2f b = bounds();
            g.submitSdfRect(b, color(background), 7, 0);
            super.renderBackground(g);
        }
    }

    static final class Link extends OreInteractive {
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
            Rect2f b = bounds();
            if (selected.getAsBoolean() || state() != ControlState.DEFAULT) {
                g.submitSdfRect(b, color(selected.getAsBoolean() ? ColorRole.SURFACE_RAISED_PRESSED
                        : ColorRole.SURFACE_RAISED_HOVER), 5, 0);
            }
        }

        @Override public void renderForeground(IRenderContext g) {
            Rect2f b = bounds();
            boolean active = selected.getAsBoolean();
            ColorRole ink = active ? ColorRole.ICON_PRIMARY : ColorRole.TEXT_SECONDARY;
            icon(g, glyph, b.x()+10, b.y()+(b.height()-12)/2, 12, ink);
            var metrics = context.textMeasurer().measure(label, TypeRole.BODY, b.width()-32);
            text(g, label, b.x()+30, textCenterY(b.y(), b.height(), metrics), TypeRole.BODY, ink);
            if (active) g.submitSdfRect(new Rect2f(b.right()-9, b.y()+b.height()/2-1.5f, 3, 3),
                    color(ink), 1.5f, 0);
            drawFocus(g);
        }
    }
}
