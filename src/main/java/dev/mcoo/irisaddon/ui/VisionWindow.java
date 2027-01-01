package dev.mcoo.irisaddon.ui;

import dev.hiore.components.IconKey;
import dev.hiore.components.LiteralText;
import dev.hiore.components.OreWidget;
import dev.hiore.components.platform.IRenderContext;
import dev.hiore.core.geom.Rect2f;

import static dev.mcoo.irisaddon.ui.PanelElements.rounded;
import static dev.mcoo.irisaddon.ui.VisionDynamics.Role;
import static dev.mcoo.irisaddon.ui.IrisAddonPanelIcons.*;

/** One floating panel. Positions and input use the same pre-projection scene coordinates. */
final class VisionWindow {
    final OreWidget widget;
    final Role role;
    final VisionDynamics motion;
    LiteralText label;
    final int slot;
    int page;
    private IconKey glyph;
    final Rect2f chip = new Rect2f();
    boolean minimized, overButton, overClose, overDock;
    float offsetX, offsetY, lift, hover, fold, depthGain;
    private VisionFlight flight;
    float exit;
    private float pageTurn = 1;
    private final Rect2f viewport = new Rect2f(), projected = new Rect2f();

    void changePage() { pageTurn = 0; }
    private final Rect2f travelBox = new Rect2f();
    private float lightX, lightY;
    private boolean lit;

    void arrive(VisionFlight path) {
        motion.still();
        fold = 0;
        pageTurn = 1;
        flight = path;
    }

    boolean inTransit() { return flight != null && flight.moving(); }

    void followLight(float x, float y, float seconds, boolean reduced) {
        float rate = reduced || !lit ? 1 : -(float)Math.expm1(-22*Math.max(0, seconds));
        lightX += (x-lightX)*rate;
        lightY += (y-lightY)*rate;
        lit = true;
    }

    VisionWindow(OreWidget widget, Role role) {
        this(widget, role, -1, -1, switch (role) {
            case RAIL -> "分类";
            case TOP -> "档位";
            case LAMP -> "样灯";
            case BOTTOM -> "操作";
            case MAIN -> throw new IllegalArgumentException("Page required");
        }, null);
    }

    VisionWindow(OreWidget widget, Role role, int page, int slot, String title, IconKey glyph) {
        this.widget = widget;
        this.role = role;
        this.slot = slot;
        describe(page, title, glyph);
        motion = new VisionDynamics(role);
    }

    void describe(int page, String title, IconKey glyph) {
        this.page = page;
        this.glyph = glyph;
        label = new LiteralText(title);
    }

    boolean visible() {
        return !minimized && (!(widget instanceof LampPreview lamp) || lamp.visible());
    }

    Rect2f rect() { return minimized ? chip : widget.bounds(); }
    IconKey symbol() {
        return switch (role) {
            case RAIL -> WINDOW_RAIL;
            case TOP -> WINDOW_TOP;
            case MAIN -> glyph;
            case LAMP -> BEAM;
            case BOTTOM -> WINDOW_BOTTOM;
        };
    }
    boolean floating() { return slot > 0; }
    boolean dock() { return role == Role.TOP || role == Role.BOTTOM; }
    float gripX() { return rect().x()+rect().width()*(role == Role.MAIN ? .27f : .5f); }
    float gripY() { return rect().y()+(dock() ? 4 : 22); }
    float buttonX() {
        return rect().right()-switch (role) {
            case MAIN -> VisionLayout.RADIUS+24;
            case TOP, BOTTOM -> 14;
            default -> VisionLayout.RADIUS;
        };
    }
    float buttonY() { return rect().y()+(dock() ? 20 : VisionLayout.RADIUS); }
    float dockX() { return rect().right() - VisionLayout.RADIUS - (floating() ? 48 : 0); }
    float closeX() { return rect().right()-VisionLayout.RADIUS; }
    boolean grip(float x, float y) {
        var b = rect();
        if (button(x,y) || close(x,y) || transfer(x,y)) return true;
        if (dock()) return y < b.y()+8 || y >= b.bottom()-8 || x < b.x()+8;
        if (role == Role.LAMP) return true;
        return y < b.y()+(role == Role.MAIN ? 54 : 40);
    }
    boolean button(float x, float y) {
        return role.foldable() && Math.abs(x-buttonX()) <= 10 && Math.abs(y-buttonY()) <= 10;
    }
    boolean close(float x, float y) {
        return floating() && Math.abs(x-closeX()) <= 10 && Math.abs(y-buttonY()) <= 10;
    }
    boolean transfer(float x, float y) {
        return role == Role.MAIN && Math.abs(x-dockX()) <= 10 && Math.abs(y-buttonY()) <= 10;
    }

    void update(float seconds, boolean front, boolean over, boolean reduced) {
        if (flight != null && (reduced || minimized || flight.advance(seconds))) flight = null;
        float step = reduced ? 1 : Math.clamp(seconds, 0f, .1f);
        lift += Math.clamp((front ? 1 : 0)-lift, -step*6, step*7);
        hover += Math.clamp((over ? 1 : 0)-hover, -step*6, step*10);
        pageTurn = reduced ? 1 : Math.min(1, pageTurn + step/.27f);
        fold += Math.clamp((minimized ? 1 : 0)-fold, -step/.34f, step/.235f);
    }

    void follow(float tx, float ty, float seconds) {
        motion.update(tx, ty, seconds);
        // A selected pane comes slightly closer. Change its parallax only after release.
        depthGain = VisionDynamics.ease(lift) * .38f * (1-role.depth);
    }

    private static float travel(float distance, float remaining) {
        float delta = distance*remaining;
        // Compress large overshoots smoothly instead of holding at a hard stop.
        return remaining >= 0 ? delta : delta/(float)Math.sqrt(1 + delta*delta/64);
    }

    // The window hit shield and the rendered vertices share a rectangle. Layout,
    // scroll position and text shaping stay in native scene units throughout.
    Rect2f visualBounds() {
        var b = widget.bounds();
        float s = motion.entryScale();
        if (flight == null && fold == 0 && exit == 0 && pageTurn == 1 && s == 1) return b;
        float x = b.x()+b.width()/2, y = b.y()+b.height()/2;
        float h = b.height();
        if (flight != null) {
            float f = flight.remaining();
            x += travel(flight.originX-x, f);
            y += travel(flight.originY-y, f) + flight.arc();
            h = flight.panelHeight(h);
            s *= flight.scale();
        } else if (fold > 0) {
            float f = 1-VisionSpring.response(1-fold, .022f);
            x += travel(chip.x()+chip.width()/2-x, f);
            y += travel(chip.y()+chip.height()/2-y, f);
            s *= 1-.86f*f;
        } else if (pageTurn < 1) {
            float u = 1 - VisionSpring.response(pageTurn, .075f);
            s *= 1-.042f*u;
            y += 8*u;
        }
        if (exit > 0) {
            float u = exit*exit*(2-exit);
            s *= 1+.006f*VisionDynamics.ease(exit/.24f)-.16f*u;
            x -= 12*role.entryX*u;
            y -= 13*role.entryY*u;
        }
        float w = b.width()*s;
        h *= s;
        travelBox.set(x-w/2, y-h/2, w, h);
        return travelBox;
    }

    void render(IRenderContext g, VisionMotion owner, boolean dragging) {
        if (fold >= 1) return;
        var b = widget.bounds();
        if (b.isEmpty()) return;
        // Keep all native layout coordinates stationary during extraction. HiOre rounds
        // text and SVGs at different stages, so moving each widget separately makes
        // the labels drift against the glass. Move the finished vertices as one panel.
        projected.set(visualBounds());
        float backing = role == Role.LAMP ? 0 : owner.backing(this);
        float alpha = flight != null ? flight.alpha() : 1-VisionDynamics.ease((fold-.41f)/.59f);
        float content = flight != null ? flight.content() : 1-VisionDynamics.ease((fold-.35f)/.47f);
        if (pageTurn < 1) content *= .35f+.65f*VisionDynamics.ease(pageTurn/.45f);
        float reveal = widget instanceof LampPreview lamp ? lamp.reveal() : motion.reveal();
        if (alpha <= 0 || reveal <= 0) return;
        float z = role.depth*.6f + .4f*VisionDynamics.ease(lift);
        var base = widget.layoutNode().frame();
        float shiftX = b.x()-base.x(), shiftY = b.y()-base.y();
        boolean relocate = !base.isEmpty() && (shiftX != 0 || shiftY != 0);
        if (relocate) VisionMotion.projectTree(widget, 0, 0);
        try {
            Rect2f box = b;
            if (flight != null) {
                viewport.set(b.x(), b.y(), b.width(), flight.panelHeight(b.height()));
                box = viewport;
            }
            owner.transform(g, box, projected);
            try {
                paint(g, owner, dragging, box, backing, alpha, content, reveal, z,
                        lightX-shiftX, lightY-shiftY);
            } finally { owner.endTransform(g); }
        } finally {
            // Restore projected bounds for HiOre event dispatch, even if a child fails.
            if (relocate) VisionMotion.projectTree(widget, shiftX, shiftY);
        }
    }

    private void paint(IRenderContext g, VisionMotion owner, boolean dragging, Rect2f box,
                       float backing, float alpha, float content, float reveal, float z,
                       float lightX, float lightY) {
        var b = widget.bounds();
        float r = VisionGlass.radius(box, dock());
        if (alpha < 1) g.pushOpacity(alpha);
        try {
            owner.highlight.shadow(g, box, dock(), z, alpha * reveal, reveal);
            if (role == Role.LAMP) {
                widget.renderBackground(g);
                widget.renderForeground(g);
                chrome(g, b, reveal, dragging, owner);
                return;
            }
            var glass = (PanelElements.Surface)widget;
            if (reveal < 1) g.pushOpacity(reveal);
            try {
                if (backing > 0) rounded(g, box, r, Math.round(255*backing)<<24 | 0x263043);
                glass.renderGlass(g, box);
                float hot = VisionDynamics.ease(hover), flash = flight == null ? 0 : flight.light();
                owner.highlight.window(lightX, lightY, alpha*reveal);
                if (!owner.highlight.panel(box, dock(), hot, flash, motion.reflection()))
                    VisionGlass.light(g, box, r, lightX, lightY, hot, flash, motion.reflection());
            } finally { if (reveal < 1) g.popOpacity(); }
            if (content <= 0) return;
            if (role == Role.RAIL) owner.highlight.window(lightX, lightY, alpha*reveal*content);
            boolean clip = box.height() < b.height();
            if (clip) g.pushClip(new Rect2f(b.x(), b.y(), b.width(), box.height()-VisionLayout.INSET));
            if (content < 1) g.pushOpacity(content);
            try {
                glass.renderChildBackgrounds(g);
                glass.renderForeground(g);
                if (floating() && page != owner.activePage())
                    rounded(g, b, r, Math.round(66 * reveal) << 24 | 0x101a2c);
                chrome(g, b, reveal, dragging, owner);
            } finally {
                if (content < 1) g.popOpacity();
                if (clip) g.popClip();
            }
        } finally {
            if (alpha < 1) g.popOpacity();
        }
    }

    private void chrome(IRenderContext g, Rect2f b, float reveal, boolean dragging, VisionMotion owner) {
        float hot = dragging ? 1 : VisionDynamics.ease(hover);
        if (role.foldable() && (hot > 0 || role == Role.MAIN)) {
            float intensity = role == Role.MAIN ? 1 : hot;
            g.pushOpacity(reveal*intensity);
            try {
                owner.tool(g, WINDOW_FOLD, buttonX(), buttonY(), overButton && hot>0, this);
                if (role == Role.MAIN)
                    owner.tool(g, floating() ? WINDOW_DOCK : WINDOW_OPEN, dockX(), buttonY(), overDock && hot>0, this);
                if (floating())
                    owner.tool(g, WINDOW_CLOSE, closeX(), buttonY(), overClose && hot>0, this);
            } finally { g.popOpacity(); }
        }
        // Only the two narrow toolbars need a hint for their draggable upper rim.
        if (dock() && hot > 0) {
            for (int i=-1; i<=1; i++)
                PanelControl.disc(g, gripX()+4*i, gripY(), .84f, Math.round(183*reveal*hot)<<24|0xe1f4ff);
        }

    }
}
