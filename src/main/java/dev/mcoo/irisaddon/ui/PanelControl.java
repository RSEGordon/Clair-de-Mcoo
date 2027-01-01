package dev.mcoo.irisaddon.ui;

import dev.hiore.components.ComponentContext;
import dev.hiore.components.IconKey;
import dev.hiore.components.LiteralText;
import dev.hiore.components.OreInteractive;
import dev.hiore.components.OreWidget;
import dev.hiore.components.platform.IRenderContext;
import dev.hiore.components.platform.IText;
import dev.hiore.core.geom.Rect2f;
import dev.hiore.layout.LayoutStyle;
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
 * single set of geometry and hit targets across themes. */
abstract class PanelControl extends OreInteractive {
    private static final float PRESS_TIME = .045f, RELEASE_TIME = .225f;
    private float pressAge = PRESS_TIME + RELEASE_TIME;
    private float compression, pressFrom;

    PanelControl(ComponentContext c) { super(c); }

    final boolean vision() { return IrisAddonTheme.isVision(context.theme()); }

    final boolean animate() { return vision() && !context.theme().reducedMotion(); }

    final void press() {
        if (!animate()) return;
        pressFrom = compression;
        pressAge = 0;
    }

    @Override public boolean pointerDown(float x, float y) {
        if (!super.pointerDown(x, y)) return false;
        press();
        return true;
    }

    @Override public boolean keyPressed(int key, int mods) {
        if (!super.keyPressed(key, mods)) return false;
        press();
        return true;
    }

    @Override public void update(float seconds) {
        super.update(seconds);
        if (pressAge >= PRESS_TIME + RELEASE_TIME) return;
        // A short tap can start and end between two renders. Finish its compression,
        // and start a repeated tap at the visible shape instead of snapping back.
        float limit = state() == ControlState.PRESSED ? PRESS_TIME : PRESS_TIME + RELEASE_TIME;
        pressAge = animate() ? Math.min(limit, pressAge + seconds) : PRESS_TIME + RELEASE_TIME;
        if (pressAge >= PRESS_TIME + RELEASE_TIME) compression = 0;
        else if (pressAge < PRESS_TIME)
            compression = pressFrom + (1-pressFrom) * VisionDynamics.ease(pressAge / PRESS_TIME);
        else compression = 1 - VisionSpring.response((pressAge-PRESS_TIME) / RELEASE_TIME, .105f);
    }

    final float pressure() { return compression; }

    final float hover() {
        if (state() == ControlState.PRESSED) return 1;
        boolean wasHot = transitionFrom() == ControlState.HOVER || transitionFrom() == ControlState.PRESSED;
        if (hot() == wasHot) return hot() ? 1 : 0;
        return hot() ? transition() : 1 - transition();
    }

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

    static final class Shortcut extends PanelControl {
        private final LiteralText label;
        private final IconKey glyph;
        private final Runnable action;

        Shortcut(ComponentContext c, String label, IconKey glyph, Runnable action, float size) {
            super(c);
            this.label = new LiteralText(label);
            this.glyph = glyph;
            this.action = action;
            style().width(size).height(size).flexShrink(0);
        }

        @Override protected void activate() { action.run(); }

        @Override public void renderBackground(IRenderContext g) {
            if (vision()) VisionGlass.action(g, bounds(), ButtonVariant.SECONDARY, hover(), pressure(), keyboardFocus());
            else face(g, 16, color(hot() ? SECONDARY_HOVER : SECONDARY_DEFAULT));
        }

        @Override public void renderForeground(IRenderContext g) {
            var b = bounds();
            int size = vision() ? 14 : 16;
            icon(g, glyph, b.x() + (b.width()-size)/2, b.y() + (b.height()-size)/2, size, TEXT_PRIMARY);
        }
    }

    static final class WindowActions extends OreWidget {
        private final Shortcut hub, exit;

        WindowActions(ComponentContext context, Runnable openHub, Runnable close, boolean spatial) {
            super(context);
            float size = spatial ? VisionLayout.BUTTON : 32;
            float gap = spatial ? 6 : 8;
            hub = openHub == null ? null : new Shortcut(context, "模组中心", IrisAddonPanelIcons.HUB, openHub, size);
            exit = new Shortcut(context, "退出设置", IrisAddonPanelIcons.WINDOW_CLOSE, close, size);
            style().direction(LayoutStyle.Direction.ROW).gap(gap).flexShrink(0).height(size)
                    .width(hub == null ? size : 2 * size + gap);
            if (hub != null) addChild(hub);
            addChild(exit);
        }

        LiteralText hint() {
            if (exit.hot()) return exit.label;
            if (hub != null && hub.hot()) return hub.label;
            if (exit.keyboardFocus()) return exit.label;
            return hub != null && hub.keyboardFocus() ? hub.label : null;
        }
    }

    static final class Action extends PanelControl {
        private IText label;
        private final Runnable action;
        private final ButtonVariant variant;
        private boolean themeIcon;
        Action(ComponentContext c, ButtonVariant variant, IText label, Runnable action) {
            super(c);
            this.label = label;
            this.action = action;
            this.variant = variant;
            style().height(24);
        }
        void setText(IText value) { label = value; }
        void showThemeIcon() { themeIcon = true; }
        @Override protected void activate() { action.run(); }
        @Override public void renderBackground(IRenderContext g) {
            if (vision()) {
                VisionGlass.action(g, bounds(), variant, hover(), pressure(), keyboardFocus());
                return;
            }
            if (variant == ButtonVariant.GHOST && !hot() && !keyboardFocus()) return;
            int tint = variant == ButtonVariant.PRIMARY ? color(ACCENT_DEFAULT) :
                    color(hot() ? SECONDARY_HOVER : SECONDARY_DEFAULT);
            int radius = variant == ButtonVariant.PRIMARY ? CARD_RADIUS : CONTROL_RADIUS;
            face(g, radius, tint);
            if (hot()) rounded(g, bounds(), radius, state() == ControlState.PRESSED ? 0x26000000 : 0x18ffffff);
        }
        @Override public void renderForeground(IRenderContext g) {
            float center = bounds().x()+bounds().width()/2;
            if (themeIcon && vision()) {
                VisionGlass.themeIcon(g, bounds());
                center += 8;
            }
            caption(g, label, center, bounds().width(),
                    vision() && variant == ButtonVariant.PRIMARY ? TEXT_ON_LIGHT : TEXT_PRIMARY);
        }
    }

    /** HiOre supplies local pointer events even inside scrolled and reparented forms.
     * Only the reflection follows with a delay. The value and hit target stay in sync. */
    abstract static class GlassControl extends PanelControl {
        private float light = .5f, aim = .5f;

        GlassControl(ComponentContext c) { super(c); }

        @Override public boolean pointerMove(float x, float y) {
            if (animate()) aim = Math.clamp((x-bounds().x()) / Math.max(1, bounds().width()), 0f, 1f);
            return super.pointerMove(x, y);
        }

        @Override public void update(float seconds) {
            super.update(seconds);
            if (!hot() || !animate()) aim = .5f;
            if (light == aim) return;
            light = Math.abs(aim-light) < .001f || !animate() ? aim
                    : light - (aim-light) * (float)Math.expm1(-32*seconds);
        }

        final float lightX() { return bounds().x()+bounds().width()*light; }
    }

    static final class Choice extends GlassControl {
        private final List<IText> options;
        private final Rect2f indicator = new Rect2f();
        private int index;
        private float origin, position, duration, progress = 1;
        private float stretch, initialStretch;
        Choice(ComponentContext c, List<IText> labels) {
            super(c);
            options = List.copyOf(labels);
        }
        int selected() { return index; }
        void select(int value) {
            int next = Math.clamp(value, 0, options.size()-1);
            if (next == index) return;
            // Commit at input time. When re-targeted, glide from the actual visible position.
            index = next;
            if (!animate() || !onStage()) {
                position = index;
                stretch = 0;
                progress = 1;
                return;
            }
            origin = position;
            initialStretch = stretch;
            duration = .218f + .025f * Math.min(4, Math.abs(index - origin));
            progress = 0;
        }

        private boolean onStage() {
            // Preset changes also update the controls of unmounted pages.
            if (indicator.isEmpty()) return false;
            for (var p = parent(); p != null; p = p.parent())
                if (p instanceof VisionMotion) return true;
            return false;
        }

        @Override public void update(float seconds) {
            super.update(seconds);
            if (progress >= 1) return;
            progress = animate() ? Math.min(1, progress + seconds / duration) : 1;
            if (progress == 1) {
                position = index;
                stretch = 0;
                return;
            }
            // Keep overtravel below 3% of one tab even for a jump across the whole bar.
            // At the end stops, absorb it by briefly shortening and thickening the pill.
            float distance = Math.abs(index-origin);
            float rebound = .03f / Math.max(1, distance);
            float slide = VisionSpring.response(progress, rebound);
            position = Math.clamp(origin + (index-origin)*slide, 0f, options.size()-1f);
            float t = Math.min(1, slide), glide = 4*t*(1-t);
            float settle = Math.max(0, slide-1)/rebound;
            stretch = initialStretch*(1-t)*(1-glide) + Math.min(1, distance)*(glide - .25f*settle);
        }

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
            press();
            return true;
        }
        @Override public void renderBackground(IRenderContext g) {
            var b = bounds();
            float w = b.width()/options.size();
            if (vision()) {
                float reach = stretch * Math.min(5, w*.095f);
                float dx = CHOICE_INSET + pressure()*.85f;
                float dy = CHOICE_INSET + pressure()*.65f + stretch*.65f;
                float left = Math.max(0, position*w-reach);
                float right = Math.min(b.width(), (position+1)*w+reach);
                indicator.set(b.x()+left+dx, b.y()+dy, right-left-2*dx, b.height()-2*dy);
                VisionGlass.choice(g, b, indicator, hover(), keyboardFocus(), lightX());
                return;
            }
            face(g, CONTROL_RADIUS, 0xff0c111b);
            float left = Math.round(index*w), right = Math.round((index+1)*w);
            int inset = CHOICE_INSET;
            rounded(g, b.x()+left+inset, b.y()+inset, right-left-2*inset, b.height()-2*inset,
                    CONTROL_RADIUS-inset, color(SURFACE_RAISED_PRESSED));
        }
        @Override public void renderForeground(IRenderContext g) {
            var b = bounds();
            float w = b.width()/options.size();
            boolean gliding = vision() && progress < 1;
            ColorRole selectedInk = vision() ? TEXT_ON_LIGHT : ICON_PRIMARY;
            for (int i=0;i<options.size();i++)
                caption(g,options.get(i),b.x()+(i+.5f)*w,w,!gliding && i==index ? selectedInk : TEXT_SECONDARY);
            if (!gliding) return;
            // Only the part swept by the white pill uses dark ink, even on long jumps.
            g.pushClip(indicator);
            try {
                for (int i=0;i<options.size();i++) {
                    float left = b.x()+i*w;
                    if (left+w > indicator.x() && left < indicator.right())
                        caption(g, options.get(i), left+w*.5f, w, TEXT_ON_LIGHT);
                }
            } finally {
                g.popClip();
            }
        }
    }

    static final class Switch extends GlassControl {
        private boolean on;
        private float position, origin, progress = 1;
        private Consumer<Boolean> change;
        Switch(ComponentContext c) { super(c); style().height(20f); }
        void setOn(boolean enabled) {
            if (on == enabled) return;
            on = enabled;
            position = enabled ? 1 : 0;
            progress = 1;
        }
        @Override public void update(float seconds) {
            super.update(seconds);
            if (progress == 1) return;
            float end = on ? 1 : 0;
            progress = animate() ? Math.min(1, progress + seconds / .22f) : 1;
            position = progress == 1 ? end : Math.clamp(
                    origin + (end-origin)*VisionSpring.response(progress, .017f), -.017f, 1.017f);
        }
        void setOnChanged(Consumer<Boolean> action) { change = action; }
        @Override protected void activate() {
            origin = position;
            progress = 0;
            on = !on;
            change.accept(on);
        }
        @Override public void renderBackground(IRenderContext g) {
            var b = bounds();
            float x = b.right()-26, y = b.y()+b.height()/2-7;
            if (vision()) {
                VisionGlass.toggle(g, x, y, position, hover(), pressure(), keyboardFocus(), lightX());
                return;
            }
            if (keyboardFocus()) capsule(g, x-1, y-1, 28, 16, color(ICON_PRIMARY));
            capsule(g, x, y, 26, 14, on ? color(ACCENT_DEFAULT) : 0xff49556b);
            if (hot()) capsule(g, x, y, 26, 14, 0x22ffffff);
            disc(g, x+(on ? 19 : 7), y+7, 5, 0xfffafcff);
        }
    }

    static final class Range extends GlassControl {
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
            super.pointerMove(x, y);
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
            if (vision()) {
                VisionGlass.slider(g, x, y, w, thumb, hover(), pressure(), keyboardFocus(), lightX());
                return;
            }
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
