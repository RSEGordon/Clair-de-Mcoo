package dev.mcoo.irisaddon.ui;

import dev.hiore.components.ComponentContext;
import dev.hiore.components.IconKey;
import dev.hiore.components.LiteralText;
import dev.hiore.components.OreWidget;
import dev.hiore.components.platform.IRenderContext;
import dev.hiore.components.platform.IInputEvent;
import dev.hiore.core.geom.Rect2f;
import dev.hiore.layout.LayoutStyle;
import dev.hiore.theme.ColorRole;
import dev.hiore.theme.TypeRole;
import dev.mcoo.irisaddon.ui.VisionDynamics.Role;
import net.minecraft.client.Minecraft;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;

/** HiOre reads bounds for drawing, clipping and input. Keep its layout frames as fixed anchors. */
final class VisionMotion extends OreWidget {
    private final List<VisionWindow> planes = new ArrayList<>(5);
    private final List<VisionWindow> shelf = new ArrayList<>(5);
    private VisionWindow captured, hovered, raised, lastTap;
    private PanelControl.WindowActions actions;

    void toolbar(OreWidget bar, PanelControl.WindowActions buttons) {
        actions = buttons;
        place(bar, layout.edge(), layout.edge(), Role.TOP);
    }

    final VisionHighlight highlight = new VisionHighlight();
    private final List<OreWidget> categories = new ArrayList<>();
    private VisionFlight arrival;
    private Afterimage outgoing;
    private float cursorX, cursorY;

    void category(PanelElements.Link link) {
        categories.add(link);
        link.stage = this;
    }
    enum Action { SHOW, FLOAT, CLOSE }
    record Request(int page, Action action) {}
    private Request pending;
    private enum Grip { DRAG, FOLD, CLOSE, TRANSFER }
    private Grip grip;
    private boolean pressed, moved;
    private long hintSince;
    private static final LiteralText TO_MAIN = new LiteralText("移回主面板");
    private static final LiteralText POP_OUT = new LiteralText("弹出为浮窗");
    private long lastTapTime;
    private float pointerX, pointerY, startX, startY;
    private final float travel;
    private final VisionLayout layout;
    private final int scale;
    private final VisionSurface surface;
    private float dx, dy, shelfX, shelfY;
    private VisionTransform panelMap;
    private final Rect2f shelfAnchor = new Rect2f();
    private LiteralText notice;
    private long noticeUntil;
    private long closeAt;
    private boolean firstUpdate = true;
    private static final long EXIT_NANOS = 172_000_000L;
    private float sceneScale, originX, originY;
    private float pixelsPerUnit;

    boolean closing() { return closeAt != 0; }
    boolean finished() { return closing() && System.nanoTime() >= closeAt; }

    boolean beginExit() {
        if (closing()) return true;
        if (context.theme().reducedMotion()) return false;
        closeAt = System.nanoTime() + EXIT_NANOS;
        pending = null;
        captured = hovered = null;
        notice = null;
        return true;
    }

    // Match the scene's CONTAIN viewport, then work in Minecraft GUI units. Never
    // ask HiOre to rasterize the same glyph again at a succession of new sizes.
    private void prepareTransform() {
        var win = Minecraft.getInstance().getWindow();
        float ratio = scale/(float)win.getGuiScale();
        float w = Math.round(win.getGuiScaledWidth()/ratio), h = Math.round(win.getGuiScaledHeight()/ratio);
        float fit = Math.clamp(Math.min((w-8)/layout.width(), (h-8)/layout.height()), .1f, 1f);
        sceneScale = ratio*fit;
        pixelsPerUnit = scale*fit;
        originX = (w*ratio-layout.width()*sceneScale)*.5f;
        originY = (h*ratio-layout.height()*sceneScale)*.5f;
    }

    void transform(IRenderContext g, Rect2f from, Rect2f to) {
        float s = to.width()/from.width();
        if (!surface.active()) {
            g.pushTransform(to.x()-from.x(), to.y()-from.y(), 1);
            return;
        }
        panelMap = new VisionTransform(s, (1-s)*originX + (to.x()-from.x()*s)*sceneScale,
                (1-s)*originY + (to.y()-from.y()*s)*sceneScale);
        mark(panelMap);
    }

    void endTransform(IRenderContext g) {
        if (surface.active()) {
            mark(VisionTransform.END);
            panelMap = null;
        }
        else g.popTransform();
    }

    // Compose around a fixed local bearing, then restore the enclosing panel,
    // including any entrance scale. HiOre still shapes the same native font.
    boolean beginLabel(float x, float y, float size) {
        if (panelMap == null || size == 1) return false;
        float a = (1-size)*panelMap.scale();
        mark(new VisionTransform(panelMap.scale()*size, panelMap.dx()+a*(originX+x*sceneScale),
                panelMap.dy()+a*(originY+y*sceneScale)));
        return true;
    }

    void endLabel() { mark(panelMap); }

    void scroll(IRenderContext g, dev.hiore.components.OreScrollPane scroll) {
        var fade = panelMap == null ? null : VisionSoftEdges.begin(scroll, panelMap, sceneScale, originX, originY);
        try {
            scroll.renderBackground(g);
            scroll.renderForeground(g);
        } finally { VisionSoftEdges.end(fade); }
    }

    private static void mark(VisionTransform transform) {
        var state = Minecraft.getInstance().gameRenderer.gameRenderState().guiRenderState;
        state.nextStratum();
        state.addGuiElement(transform);
        state.nextStratum();
    }

    VisionMotion(ComponentContext context, VisionLayout layout, int scale, VisionSurface surface) {
        super(context);
        this.layout = layout;
        style().width(layout.width()).height(layout.height());
        travel = Math.min(14, layout.edge() - 1);
        this.scale = scale;
        pixelsPerUnit = scale;
        this.surface = surface;
    }

    void notice(String text, long until) {
        notice = new LiteralText(text);
        noticeUntil = until;
    }

    void place(OreWidget widget, float x, float y, Role role) {
        mount(new VisionWindow(widget, role), x, y);
    }

    private void mount(VisionWindow p, float x, float y) {
        p.widget.style().position(LayoutStyle.Position.ABSOLUTE).left(x).top(y);
        if (context.theme().reducedMotion()) p.motion.still();
        planes.add(p);
        addChild(p.widget);
        // A stable partition keeps toolbars on their own layer, independent of focus.
        planes.sort(java.util.Comparator.comparing(VisionWindow::dock));
    }

    void openPage(int index, int slot, String title, IconKey icon, OreWidget widget) {
        var window = new VisionWindow(widget, Role.MAIN, index, slot, title, icon);
        mount(window, layout.windowX(slot), layout.windowY(slot));
        raised = window;
    }

    int freeSlot() {
        int slot = 1;
        for (;;) {
            boolean taken = false;
            for (var p : planes) if (p.slot == slot) { taken = true; break; }
            if (!taken) return slot;
            slot++;
        }
    }

    private VisionWindow pageWindow(int index) {
        for (var p : planes) if (p.role == Role.MAIN && p.page == index) return p;
        return null;
    }

    VisionWindow mainWindow() {
        for (var p : planes) if (p.slot == 0) return p;
        return null;
    }
    int mainPage() {
        var main = mainWindow();
        return main == null ? -1 : main.page;
    }
    boolean floating(int index) {
        var p = pageWindow(index);
        return p != null && p.floating();
    }
    boolean opened(int index) { return pageWindow(index) != null; }
    boolean folded(int index) {
        var p = pageWindow(index);
        return p != null && p.minimized;
    }
    int activePage() {
        for (int i=planes.size()-1; i>=0; i--) {
            var p = planes.get(i);
            if (p.role == Role.MAIN && !p.minimized) return p.page;
        }
        return -1;
    }

    boolean focusPage(int index) {
        var p = pageWindow(index);
        if (p == null) return false;
        minimize(p, false);
        raise(p);
        return true;
    }

    // The widget tree must stay intact until HiOre has finished dispatching pointer-up.
    void request(int index, Action action) { pending = new Request(index, action); }
    Request takeRequest() {
        Request request = pending;
        pending = null;
        if (request != null && !context.theme().reducedMotion()) prepareFlight(request);
        return request;
    }

    // Capture the source before a page changes parents. Geometry is in scene coordinates
    // so it follows exactly the same lens as the resting windows.
    private void prepareFlight(Request request) {
        arrival = null;
        outgoing = null;
        var source = pageWindow(request.page());
        var main = mainWindow();
        if (request.action() == Action.CLOSE) {
            if (source != null && !source.minimized)
                outgoing = new Afterimage(source, true, categories.get(request.page()).bounds());
        } else if (request.action() == Action.FLOAT && (source == null || !source.floating())) {
            if (source == null) {
                var row = categories.get(request.page()).bounds();
                arrival = VisionFlight.open(VisionLayout.arrowX(row.right(),row.height()), row.y()+row.height()/2);
            } else {
                arrival = flightFrom(source);
            }
        } else if (request.action() == Action.SHOW && source != null && source.floating()) {
            arrival = flightFrom(source);
            if (main != null && !main.minimized) outgoing = new Afterimage(main, false, null);
        } else if (request.action() == Action.SHOW && source == null && main != null && !main.minimized) {
            main.changePage();
        }
    }

    private VisionFlight flightFrom(VisionWindow source) {
        var b = source.minimized ? source.chip : source.visualBounds();
        float x = b.x()+b.width()/2, y = b.y()+b.height()/2;
        return source.minimized ? VisionFlight.open(x, y) : VisionFlight.transfer(x, y, b.height());
    }

    void arrive(Request request) {
        if (arrival == null) return;
        var window = pageWindow(request.page());
        if (window != null) window.arrive(arrival);
        arrival = null;
    }

    /** A detached page can finish painting but cannot receive input. Drop it on reuse. */
    private static final class Afterimage {
        private final OreWidget title, body;
        private final Rect2f box;
        private final float dx, dy;
        private final boolean closing;
        private float t;

        Afterimage(VisionWindow p, boolean closing, Rect2f row) {
            this.closing = closing;
            var b = p.rect();
            box = new Rect2f(b.x(), b.y(), b.width(), b.height());
            title = p.widget.children().get(0);
            body = p.widget.children().get(1);
            dx = closing ? VisionLayout.arrowX(row.right(),row.height())-b.x()-b.width()/2 : 0;
            dy = closing ? row.y()+row.height()/2-b.y()-b.height()/2 : 0;
        }

        boolean step(float seconds) {
            t += Math.clamp(seconds, 0f, .1f) / (closing ? .21f : .245f);
            return t >= 1 || body.parent() != null;
        }

        float contentAlpha() { return 1 - VisionDynamics.ease(t/(closing ? .72f : .55f)); }

        void render(IRenderContext g, VisionMotion owner) {
            if (body.parent() != null || t >= 1) return;
            float move = closing ? t*t*(1.55f-.55f*t) : 0;
            float s = closing ? 1+.012f*VisionDynamics.ease(t/.22f)-.75f*VisionDynamics.ease((t-.18f)/.82f) : 1;
            float alpha = 1 - VisionDynamics.ease((t-.12f)/.88f);
            float content = contentAlpha();
            if (closing) owner.transform(g, box, new Rect2f(box.x()+box.width()*(1-s)/2+dx*move,
                    box.y()+box.height()*(1-s)/2+dy*move, box.width()*s, box.height()*s));
            g.pushOpacity(alpha);
            try {
                owner.highlight.cutout(box, false, alpha);
                owner.highlight.shadow(g, box, false, .82f, alpha, 1);
                VisionGlass.surface(g, box, PanelElements.Layer.MAIN);
                if (content <= 0) return;
                g.pushOpacity(content);
                try {
                    title.renderBackground(g);
                    body.renderBackground(g);
                    title.renderForeground(g);
                    body.renderForeground(g);
                } finally { g.popOpacity(); }
            } finally {
                g.popOpacity();
                if (closing) owner.endTransform(g);
            }
        }
    }

    void removePage(int index) {
        var p = pageWindow(index);
        if (p == null) return;
        if (captured == p) captured = null;
        if (hovered == p) hovered = null;
        if (raised == p) raised = null;
        if (lastTap == p) lastTap = null;
        planes.remove(p);
        shelf.remove(p);
        if (!p.minimized) removeChild(p.widget);
        positionShelf();
        markDirty();
    }

    void input(IInputEvent.Kind kind) {
        pressed = kind == IInputEvent.Kind.POINTER_DOWN;
    }

    private void raise(VisionWindow p) {
        if (p == raised) return;
        planes.remove(p);
        int pos = planes.size();
        if (!p.dock()) while (pos > 0 && planes.get(pos-1).dock()) pos--;
        planes.add(pos, p);
        raised = p;
    }

    private VisionWindow at(float x, float y) {
        // Draw and hit-test the exact same three layers: windows, restore icons, docks.
        int i = planes.size()-1;
        for (; i>=0 && planes.get(i).dock(); i--) {
            var p = planes.get(i);
            if (p.visible() && (p.widget.contains(x,y) || (p.inTransit() && p.visualBounds().contains(x,y)))) return p;
        }
        for (var p : shelf) if (p.chip.contains(x,y)) return p;
        for (; i>=0; i--) {
            var p = planes.get(i);
            if (p.visible() && (p.widget.contains(x,y) || (p.inTransit() && p.visualBounds().contains(x,y)))) return p;
        }
        return null;
    }

    @Override public OreWidget hitTest(float x, float y) {
        var p = at(x,y);
        cursorX = x;
        cursorY = y;
        if (p != hovered || p == null || !p.overDock) hintSince = System.nanoTime();
        hovered = p;
        if (p == null) return null;
        if (p.minimized) return this;
        p.overButton = p.button(x,y);
        p.overClose = p.close(x,y);
        p.overDock = p.transfer(x,y);
        if (p.fold > 0 || p.inTransit()) return p.widget;
        if (pressed) raise(p);
        if (p.grip(x,y)) return this;
        // Empty glass is still a hit. Never dispatch a click to the window underneath.
        OreWidget target = p.widget.hitTest(x,y);
        return target == null ? p.widget : target;
    }

    @Override public boolean pointerDown(float x, float y) {
        var p = at(x,y);
        if (p == null || p.inTransit() || (!p.minimized && !p.grip(x,y))) return false;
        if (!p.minimized) raise(p);
        captured = p;
        grip = p.minimized || p.button(x,y) ? Grip.FOLD : p.close(x,y) ? Grip.CLOSE
                : p.transfer(x,y) ? Grip.TRANSFER : Grip.DRAG;
        moved = false;
        pointerX = x;
        pointerY = y;
        startX = p.offsetX;
        startY = p.offsetY;
        return true;
    }

    @Override public boolean pointerMove(float x, float y) {
        if (captured == null) return false;
        float mx = x-pointerX, my = y-pointerY;
        moved |= mx*mx+my*my > 2.25f;
        if (moved && grip == Grip.DRAG) {
            captured.offsetX = startX + mx;
            captured.offsetY = startY + my;
            project(false);
        }
        return true;
    }

    @Override public boolean pointerUp(float x, float y) {
        if (captured == null) return false;
        pointerMove(x,y);
        var p = captured;
        captured = null;
        if (grip == Grip.TRANSFER) {
            if (p.transfer(x,y)) request(p.page, p.floating() ? Action.SHOW : Action.FLOAT);
        } else if (grip == Grip.CLOSE) {
            if (p.close(x,y)) request(p.page, Action.CLOSE);
        } else if (grip == Grip.FOLD) {
            if (p.minimized ? p.chip.contains(x,y) : p.button(x,y)) minimize(p, !p.minimized);
        } else if (!moved) {
            long now = System.nanoTime();
            if (lastTap == p && now-lastTapTime < 350_000_000L) {
                if (p.floating()) request(p.page, Action.SHOW);
                else {
                    for (var panel : planes) panel.offsetX = panel.offsetY = 0;
                    project(false);
                }
                lastTap = null;
            } else {
                lastTap = p;
                lastTapTime = now;
            }
        }
        return true;
    }

    private void minimize(VisionWindow p, boolean minimize) {
        if (!p.role.foldable() || p.minimized == minimize) return;
        p.minimized = minimize;
        if (minimize) {
            // Detached windows cannot capture Tab, wheel or keyboard actions.
            removeChild(p.widget);
            shelf.add(p);
            raised = null;
        } else {
            shelf.remove(p);
            addChild(p.widget);
            raise(p);
        }
        positionShelf();
        markDirty();
    }

    private void positionShelf() {
        if (shelf.isEmpty()) return;
        float width = shelf.size()*34-6;
        float x = bounds().x() + (bounds().width() - width)/2;
        float y = bounds().y() + layout.shelfY();
        shelfX = -dx*travel;
        shelfY = -.7f*dy*travel;
        shelfX = Math.clamp(shelfX, bounds().x()+1-x, Math.max(0, bounds().right()-width-1-x));
        shelfX = align(shelfX);
        shelfY = align(shelfY);
        shelfAnchor.set(x,y,width,28);
        for (var p : shelf) {
            p.chip.set(x+shelfX, y+shelfY, 28, 28);
            x += 34;
        }
    }

    @Override public void update(float seconds) {
        if (closing()) return;
        // Mount time and font warmup do not count as time spent entering on screen.
        if (firstUpdate) {
            seconds = Math.min(seconds, 1f/60);
            firstUpdate = false;
        }
        super.update(seconds);
        boolean reduced = context.theme().reducedMotion();
        if (outgoing != null && (reduced || outgoing.step(seconds))) outgoing = null;
        for (var p : planes) {
            p.update(seconds, p == raised, p == hovered, reduced);
            p.followLight(cursorX, cursorY, seconds, reduced);
        }
        var mc = Minecraft.getInstance();
        var mouse = mc.mouseHandler;
        var window = mc.getWindow();
        if (reduced) {
            dx = dy = 0;
            for (var plane : planes) plane.motion.still();
            project(false);
            return;
        }
        if (captured != null || mouse.isLeftPressed() || GLFW.glfwGetMouseButton(window.handle(), GLFW.GLFW_MOUSE_BUTTON_LEFT) == GLFW.GLFW_PRESS
                || (overlayManager() != null && overlayManager().top() != null)) {
            // A held mouse stops parallax, never the entrance of a newly mounted panel.
            boolean entering = false;
            for (var p : planes) entering |= p.motion.advanceEntry(seconds);
            if (entering) project(false);
            return;
        }
        float x = (float)Math.clamp(2 * mouse.xpos() / Math.max(1, window.getScreenWidth()) - 1, -1, 1);
        float y = (float)Math.clamp(2 * mouse.ypos() / Math.max(1, window.getScreenHeight()) - 1, -1, 1);
        float tx = VisionLens.response(x, y), ty = VisionLens.response(y, x);
        dx = VisionLens.follow(dx, tx, seconds);
        dy = VisionLens.follow(dy, ty, seconds);
        for (var plane : planes) plane.follow(tx, ty, seconds);
        project(false);
    }

    @Override public void renderBackground(IRenderContext g) {
        // Paint both passes per window in renderForeground, in the same order used for picking.
    }

    // Bounds only cull unnecessary mask draws. The mask follows the rounded
    // window itself, including during a fold, transfer or page animation.
    boolean overlaps(VisionWindow window, Rect2f b) {
        if (window.role == Role.LAMP) return false;
        if (window.slot == 0 && outgoing != null && !outgoing.closing) return true;
        for (var other : planes) {
            if (other == window) break;
            if (other.fold == 1 || (other.role == Role.LAMP && !other.visible())) continue;
            var a = other.visualBounds();
            if (a.right() > b.x() && a.x() < b.right() && a.bottom() > b.y() && a.y() < b.bottom()) return true;
        }
        return false;
    }

    @Override public void renderForeground(IRenderContext g) {
        float exit = closing() ? Math.clamp(1 - (closeAt-System.nanoTime())/(float)EXIT_NANOS, 0f, 1f) : 0;
        if (exit >= 1) return;
        for (var p : planes) p.exit = exit;
        boolean drawing = surface.begin(dx, dy, overlayManager() != null && overlayManager().top() != null);
        if (drawing) prepareTransform();
        float opacity = 1-VisionDynamics.ease((exit-.08f)/.92f);
        highlight.begin(drawing, sceneScale, originX, originY, opacity);
        if (exit > 0) g.pushOpacity(opacity);
        try {
            var state = Minecraft.getInstance().gameRenderer.gameRenderState().guiRenderState;
            for (var p : planes) {
                if (p.dock() || p.fold == 1) continue;
                if (outgoing != null && !outgoing.closing && p.slot == 0) {
                    state.nextStratum();
                    outgoing.render(g, this);
                }
                state.nextStratum();
                p.render(g, this, p == captured && grip == Grip.DRAG);
            }
            if (outgoing != null && outgoing.closing) {
                state.nextStratum();
                outgoing.render(g, this);
            }
            if (!shelf.isEmpty()) {
                state.nextStratum();
                renderShelf(g);
            }
            if (hovered != null && hovered.overDock && !hovered.minimized && captured == null
                    && System.nanoTime() - hintSince > 320_000_000L) {
                state.nextStratum();
                bubble(g, hovered.floating() ? TO_MAIN : POP_OUT, hovered.dockX(), hovered.buttonY()+13);
            } else if (notice != null && System.nanoTime() < noticeUntil) {
                state.nextStratum();
                bubble(g, notice, bounds().x()+layout.centerX(), bounds().y()+layout.edge()+VisionLayout.DOCK+6);
            }
            for (var p : planes) {
                if (!p.dock() || p.fold == 1) continue;
                state.nextStratum();
                p.render(g, this, p == captured && grip == Grip.DRAG);
            }
            var hint = actions.hint();
            if (hint != null) {
                var b = actions.bounds();
                state.nextStratum();
                bubble(g, hint, b.x()+b.width()/2, b.bottom()+12);
            }
        } finally {
            if (exit > 0) g.popOpacity();
            if (drawing) surface.end();
        }
    }

    private void renderShelf(IRenderContext g) {
        float x = shelfAnchor.x()+14, y = shelfAnchor.y()+14;
        transform(g, shelfAnchor, new Rect2f(shelfAnchor.x()+shelfX, shelfAnchor.y()+shelfY, shelfAnchor.width(), 28));
        try {
            for (var p : shelf) {
                float hot = VisionDynamics.ease(p.hover);
                float r = 14+hot;
                var b = new Rect2f(x-r,y-r,2*r,2*r);
                highlight.shadow(g, b, true, .62f, 1, 1);
                PanelControl.disc(g, x, y, r, 0xb21e2b40);
                highlight.window(cursorX-shelfX, cursorY-shelfY, 1);
                if (!highlight.panel(b, true, hot, 0, 0))
                    PanelControl.disc(g, x, y, r, 0x36b8d9ff);
                if (hot > 0) PanelControl.disc(g, x, y, r-.6f, Math.round(54*hot)<<24 | 0x9cd5ff);
                icon(g, p.symbol(), x-7, y-7, 14, ColorRole.TEXT_PRIMARY);
                if (p == hovered) bubble(g, p.label, x, y-39);
                x += 34;
            }
        } finally { endTransform(g); }
    }

    private void bubble(IRenderContext g, LiteralText label, float x, float y) {
        var metrics = context.textMeasurer().measure(label, TypeRole.LABEL, 220);
        float width = metrics.width() + 18;
        if (bounds().width() >= width + 4)
            x = Math.clamp(x, bounds().x()+width/2+2, bounds().right()-width/2-2);
        PanelElements.rounded(g, x-width/2, y, width, 19, 9.5f, 0xeb162338);
        text(g, label, x-metrics.width()*.5f, textCenterY(y,19,metrics), TypeRole.LABEL, ColorRole.TEXT_PRIMARY);
    }

    void tool(IRenderContext g, IconKey key, float x, float y, boolean hot, VisionWindow owner) {
        int color = hot ? 0x68e7f2ff : owner.role == Role.LAMP ? 0x9f243653 : 0x24ffffff;
        PanelControl.disc(g, x, y, hot ? 9 : 8, color);
        icon(g, key, x-5, y-5, 10, ColorRole.TEXT_PRIMARY);
    }

    @Override public void syncFrames() {
        super.syncFrames();
        // A resize or page switch replaces the bounds, including the scroll pane content.
        project(true);
    }

    private void project(boolean force) {
        // A theme switch can update the freshly mounted stage before its first layout pass.
        if (bounds().isEmpty()) return;
        positionShelf();
        for (var plane : planes) {
            if (plane.minimized) continue;
            var motion = plane.motion;
            if (plane.widget instanceof PanelElements.Surface glass) {
                glass.reveal(motion.reveal());
            }
            var base = plane.widget.layoutNode().frame();
            if (base.isEmpty() || base.width()+2 > bounds().width() || base.height()+2 > bounds().height()) continue;
            float sx = (motion.horizontal()-plane.depthGain*dx)*travel;
            float sy = (motion.vertical()-.7f*plane.depthGain*dy)*travel;
            float x = Math.clamp(plane.offsetX+sx, bounds().x()+1-base.x(), bounds().right()-1-base.right());
            float y = Math.clamp(plane.offsetY+sy, bounds().y()+1-base.y(), bounds().bottom()-1-base.bottom());
            if (!plane.dock()) {
                float top = bounds().y() + layout.edge() + VisionLayout.DOCK - .7f*dy*travel;
                float bottom = bounds().y() + layout.shelfY() - .7f*dy*travel;
                y = Math.clamp(y, top + 2 - base.y(), bottom - 2 - base.bottom());
            }
            if (plane == captured && moved) {
                plane.offsetX = x - sx;
                plane.offsetY = y - sy;
            }
            x = align(x);
            y = align(y);
            var actual = plane.widget.bounds();
            if (force || actual.x() != base.x()+x || actual.y() != base.y()+y)
                projectTree(plane.widget, x, y);
        }
    }

    // Snap exactly once, at framebuffer resolution. Sampling SVG atlases between
    // texels independently from the SDF can otherwise shift icons by a screen pixel.
    private float align(float offset) { return Math.round(offset*pixelsPerUnit)/pixelsPerUnit; }

    private VisionWindow window(String name) {
        if (name.startsWith("page")) {
            var page = pageWindow(Integer.parseInt(name.substring(4)));
            if (page != null) return page;
            throw new IllegalArgumentException(name);
        }
        if (name.equals("MAIN") && mainWindow() != null) return mainWindow();
        Role role = Role.valueOf(name);
        for (var p : planes) if (p.role == role) return p;
        throw new IllegalArgumentException(name);
    }
    float[] windowRect(String name) {
        var b = window(name).rect();
        return new float[]{b.x(), b.y(), b.width(), b.height()};
    }
    float[] windowHandle(String name) {
        var p = window(name);
        return new float[]{p.gripX(), p.gripY()};
    }
    float[] minimizePoint(String name) {
        var p = window(name);
        return new float[]{p.buttonX(), p.buttonY()};
    }
    float[] dockPoint(String name) {
        var p = window(name);
        return new float[]{p.dockX(), p.buttonY()};
    }
    float[] closePoint(String name) {
        var p = window(name);
        return new float[]{p.closeX(), p.buttonY()};
    }
    boolean minimized(String name) { return window(name).minimized; }
    String frontWindow() {
        for (int i=planes.size()-1; i>=0; i--) {
            var p = planes.get(i);
            if (!p.dock() && p.visible()) return p.page < 0 ? p.role.name() : "page" + p.page;
        }
        return "";
    }

    static void projectTree(OreWidget widget, float x, float y) {
        widget.bounds().set(widget.layoutNode().frame()).offset(x, y);
        var children = widget.children();
        for (int i=0; i<children.size(); i++) projectTree(children.get(i), x, y);
    }
}
