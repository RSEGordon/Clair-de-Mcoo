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

import java.util.List;
import java.util.function.Consumer;
import static dev.hiore.theme.ColorRole.*;
import static org.lwjgl.glfw.GLFW.*;

/** HiOre owns layout, capture, keyboard focus and scrolling. The form uses a
 * single set of geometry and hit targets across all three color schemes. */
abstract class PanelControl extends OreInteractive {
    PanelControl(ComponentContext c) { super(c); }

    final boolean hot() {
        return state() == ControlState.HOVER || state() == ControlState.PRESSED;
    }

    final void shape(IRenderContext g, float x, float y, float w, float h, float r, int argb) {
        if (w > 0 && h > 0)
            g.submitSdfRect(new Rect2f(x,y,w,h), argb, Math.min(r, Math.min(w,h)*.5f), 0);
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
            var b = bounds();
            if (variant == ButtonVariant.GHOST && !hot()) return;
            int tint = variant == ButtonVariant.PRIMARY ? color(ACCENT_DEFAULT) :
                    color(hot() ? SECONDARY_HOVER : SECONDARY_DEFAULT);
            shape(g,b.x(),b.y(),b.width(),b.height(),6,tint);
            if (hot()) shape(g,b.x(),b.y(),b.width(),b.height(),6,
                    state() == ControlState.PRESSED ? 0x26000000 : 0x18ffffff);
        }
        @Override public void renderForeground(IRenderContext g) {
            caption(g,label,bounds().x()+bounds().width()/2,bounds().width(),TEXT_PRIMARY);
            drawFocus(g);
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
            shape(g,b.x(),b.y(),b.width(),b.height(),6,0xff0c111b);
            shape(g,b.x()+index*w+1.5f,b.y()+1.5f,w-3,b.height()-3,5,color(SURFACE_RAISED_PRESSED));
        }
        @Override public void renderForeground(IRenderContext g) {
            var b = bounds();
            float w = b.width()/options.size();
            for (int i=0;i<options.size();i++)
                caption(g,options.get(i),b.x()+(i+.5f)*w,w,i==index ? ICON_PRIMARY : TEXT_SECONDARY);
            drawFocus(g);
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
            shape(g,x,y,26,14,7,on ? color(ACCENT_DEFAULT) : 0xff49556b);
            if (hot()) shape(g,x,y,26,14,7,0x22ffffff);
            shape(g,x+(on ? 14 : 2),y+2,10,10,5,0xfffafcff);
            drawFocus(g);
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
            shape(g,x,y-1.5f,w,3,1.5f,0xff38465d);
            shape(g,x,y-1.5f,value*w,3,1.5f,accent);
            if (hot()) shape(g,thumb-9,y-9,18,18,9,(accent & 0xffffff)|0x38000000);
            shape(g,thumb-5.5f,y-5.5f,11,11,6,accent);
            shape(g,thumb-3.5f,y-3.5f,7,7,4,0xffffffff);
            drawFocus(g);
        }
    }
}
