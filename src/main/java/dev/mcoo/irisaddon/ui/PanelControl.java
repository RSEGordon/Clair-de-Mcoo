package dev.mcoo.irisaddon.ui;

import dev.hiore.components.ComponentContext;
import dev.hiore.components.OreInteractive;
import dev.hiore.components.platform.IRenderContext;
import dev.hiore.components.platform.IText;
import dev.hiore.core.geom.Rect2f;
import dev.hiore.theme.ButtonVariant;
import dev.hiore.theme.ColorRole;
import dev.hiore.theme.ControlState;
import dev.hiore.theme.TypeRole;
import net.minecraft.client.Minecraft;

import java.util.List;
import java.util.function.Consumer;
import static dev.hiore.theme.ColorRole.*;
import static dev.mcoo.irisaddon.ui.PanelElements.*;
import static org.lwjgl.glfw.GLFW.*;

/** HiOre owns layout, capture, keyboard focus and scrolling. The form uses a
 * single set of geometry and hit targets across all three color schemes. */
abstract class PanelControl extends OreInteractive {
    PanelControl(ComponentContext c) { super(c); }

    final boolean hot() {
        return state() == ControlState.HOVER || state() == ControlState.PRESSED;
    }

    final boolean keyboardFocus() {
        // HiOre 2.0 moves focus on Tab without enabling the optional ring flag.
        return isFocused() && isEnabled()
                && (isFocusRingVisible() || Minecraft.getInstance().getLastInputType().isKeyboard());
    }

    final void face(IRenderContext g, int radius, int tint) {
        Rect2f b = bounds();
        if (keyboardFocus()) {
            rounded(g, b.x()-1, b.y()-1, b.width()+2, b.height()+2, radius+1, color(ICON_PRIMARY));
        }
        rounded(g, b, radius, tint);
    }

    private static void capsule(IRenderContext g, float x, float y, float w, float h, int argb) {
        rounded(g, x, y, w, h, h / 2, argb);
    }

    static void disc(IRenderContext g, float x, float y, float r, int argb) {
        capsule(g, x-r, y-r, 2*r, 2*r, argb);
    }

    final void caption(IRenderContext g, IText title, float center, float width, ColorRole role) {
        var metrics = context.textMeasurer().measure(title, TypeRole.LABEL, width);
        var b = bounds();
        text(g, title, center - metrics.width()*.5f, textCenterY(b.y(), b.height(), metrics),
                TypeRole.LABEL, role);
    }

    static final class Action extends PanelControl {
        private IText label;
        private final Runnable action;
        private final ButtonVariant variant;
        Action(ComponentContext c, ButtonVariant variant, IText label, Runnable action) {
            super(c);
            this.label = label;
            this.action = action;
            this.variant = variant;
            style().height(24);
        }
        void setText(IText value) { label = value; }
        @Override protected void activate() { action.run(); }
        @Override public void renderBackground(IRenderContext g) {
            if (variant == ButtonVariant.GHOST && !hot() && !keyboardFocus()) return;
            int tint = variant == ButtonVariant.PRIMARY ? color(ACCENT_DEFAULT) :
                    color(hot() ? SECONDARY_HOVER : SECONDARY_DEFAULT);
            int radius = variant == ButtonVariant.PRIMARY ? CARD_RADIUS : CONTROL_RADIUS;
            face(g, radius, tint);
            if (hot()) rounded(g, bounds(), radius, state() == ControlState.PRESSED ? 0x26000000 : 0x18ffffff);
        }
        @Override public void renderForeground(IRenderContext g) {
            caption(g,label,bounds().x()+bounds().width()/2,bounds().width(),TEXT_PRIMARY);
        }
    }

    static final class Choice extends PanelControl {
        private final List<IText> options;
        private int index;
        Choice(ComponentContext c, List<IText> labels) {
            super(c);
            options = List.copyOf(labels);
        }
        int selected() { return index; }
        void select(int value) { index = Math.clamp(value,0,options.size()-1); }

        @Override public boolean pointerDown(float x, float y) {
            if (!super.pointerDown(x,y)) return false;
            select((int)((x-bounds().x())*options.size()/bounds().width()));
            return true;
        }
        @Override public boolean keyPressed(int key, int mods) {
            if (!isEnabled()) return false;
            switch (key) {
                case GLFW_KEY_LEFT -> select(index-1);
                case GLFW_KEY_RIGHT -> select(index+1);
                case GLFW_KEY_HOME -> select(0);
                case GLFW_KEY_END -> select(options.size()-1);
                case GLFW_KEY_SPACE, GLFW_KEY_ENTER -> select((index+1)%options.size());
                default -> { return false; }
            }
            return true;
        }
        @Override public void renderBackground(IRenderContext g) {
            var b = bounds();
            float w = b.width()/options.size();
            face(g, CONTROL_RADIUS, 0xff0c111b);
            float left = Math.round(index*w), right = Math.round((index+1)*w);
            int inset = CHOICE_INSET;
            rounded(g, b.x()+left+inset, b.y()+inset, right-left-2*inset, b.height()-2*inset,
                    CONTROL_RADIUS-inset, color(SURFACE_RAISED_PRESSED));
        }
        @Override public void renderForeground(IRenderContext g) {
            var b = bounds();
            float w = b.width()/options.size();
            for (int i=0;i<options.size();i++)
                caption(g,options.get(i),b.x()+(i+.5f)*w,w,i==index ? ICON_PRIMARY : TEXT_SECONDARY);
        }
    }

    static final class Switch extends PanelControl {
        private boolean on;
        private Consumer<Boolean> change;
        Switch(ComponentContext c) { super(c); style().height(20f); }
        void setOn(boolean enabled) { on = enabled; }
        void setOnChanged(Consumer<Boolean> action) { change = action; }
        @Override protected void activate() {
            on = !on;
            change.accept(on);
        }
        @Override public void renderBackground(IRenderContext g) {
            var b = bounds();
            float x = b.right()-26, y = b.y()+b.height()/2-7;
            if (keyboardFocus()) capsule(g, x-1, y-1, 28, 16, color(ICON_PRIMARY));
            capsule(g, x, y, 26, 14, on ? color(ACCENT_DEFAULT) : 0xff49556b);
            if (hot()) capsule(g, x, y, 26, 14, 0x22ffffff);
            disc(g, x+(on ? 19 : 7), y+7, 5, 0xfffafcff);
        }
    }

    static final class Range extends PanelControl {
        private float value;
        private Consumer<Float> change;
        Range(ComponentContext c) { super(c); }
        void setValue(float normalized) { value = Math.clamp(normalized,0f,1f); }
        void setOnChanged(Consumer<Float> action) { change = action; }
        private void commit(float v) {
            float previous = value;
            setValue(v);
            if (previous != value) change.accept(value);
        }
        private void drag(float x) {
            commit((x-bounds().x()-6)/Math.max(1,bounds().width()-12));
        }
        @Override public boolean pointerDown(float x, float y) {
            if (!super.pointerDown(x,y)) return false;
            drag(x);
            return true;
        }
        @Override public boolean pointerMove(float x, float y) {
            if (state()!=ControlState.PRESSED) return false;
            drag(x);
            return true;
        }
        @Override public boolean keyPressed(int key, int mods) {
            if (!isEnabled()) return false;
            float step = (mods & GLFW_MOD_SHIFT) != 0 ? .001f : .01f;
            switch (key) {
                case GLFW_KEY_LEFT, GLFW_KEY_DOWN -> commit(value-step);
                case GLFW_KEY_RIGHT, GLFW_KEY_UP -> commit(value+step);
                case GLFW_KEY_HOME -> commit(0);
                case GLFW_KEY_END -> commit(1);
                default -> { return false; }
            }
            return true;
        }
        @Override public void renderBackground(IRenderContext g) {
            var b = bounds();
            float x=b.x()+6, y=b.y()+b.height()/2, w=b.width()-12, thumb=x+value*w;
            int accent = color(ICON_PRIMARY);
            capsule(g, x, y-1.5f, w, 3, 0xff38465d);
            if (value*w > 3) capsule(g, x, y-1.5f, value*w, 3, accent);
            if (keyboardFocus()) {
                disc(g, thumb, y, 8, accent);
                disc(g, thumb, y, 7, color(SURFACE_CARD));
            } else if (hot()) {
                disc(g, thumb, y, 9, (accent & 0xffffff)|0x38000000);
            }
            disc(g, thumb, y, 5.5f, accent);
            disc(g, thumb, y, 3.5f, 0xffffffff);
        }
    }
}
