package dev.mcoo.irisaddon.ui;

import dev.hiore.components.platform.IRenderContext;
import dev.hiore.core.geom.Rect2f;
import dev.hiore.theme.ButtonVariant;
import dev.hiore.theme.OreTheme;
import net.minecraft.client.Minecraft;

import static dev.hiore.theme.ColorRole.*;
import static dev.mcoo.irisaddon.ui.PanelControl.disc;
import static dev.mcoo.irisaddon.ui.PanelElements.*;
import static dev.mcoo.irisaddon.ui.VisionLayout.RADIUS;

/** Paint only. All targets, scrolling and focus stay in the shared HiOre tree. */
final class VisionGlass {
    private static final String LIGHT = "clair_de_mcoo:textures/gui/glass_light.png";
    private static final int PEARL = 0xfff6faff;
    private static final int FOCUS = 0xff91d8ff;

    private VisionGlass() {}

    static OreTheme palette(OreTheme base) {
        return base.derive()
                .override(SURFACE_BASE, 0xe22e3441)
                .override(SURFACE_CARD, 0xee343d4b)
                .override(SURFACE_RAISED_PRESSED, 0x47ffffff)
                .override(SURFACE_RAISED_HOVER, 0x26ffffff)
                .override(SURFACE_SUNKEN, 0x5008101e)
                .override(TEXT_PRIMARY, 0xffffffff)
                .override(TEXT_SECONDARY, 0xffeef5ff)
                .override(TEXT_MUTED, 0xffd5dfed)
                .override(TEXT_ON_LIGHT, 0xff101c2b)
                .override(ICON_PRIMARY, 0xffb9e6ff)
                .override(ACCENT_DEFAULT, 0xff4889ed)
                .override(ACCENT_LIP, FOCUS)
                .override(SECONDARY_DEFAULT, 0x32ffffff)
                .override(SECONDARY_HOVER, 0x48ffffff)
                .build();
    }

    static float radius(Rect2f b, boolean dock) {
        return dock ? b.height()/2 : Math.min(RADIUS, Math.min(b.width(), b.height())/2);
    }

    static void surface(IRenderContext g, Rect2f b, Layer layer) {
        if (layer == Layer.FRAME) return;
        if (layer == Layer.CONTENT) {
            float inner = RADIUS - PANEL_INSET;
            rounded(g, b, inner, 0x24ecf7ff);
            rounded(g, b.x()+.6f, b.y()+.6f, b.width()-1.2f, b.height()-1.2f,
                    inner-.6f, VisionAcrylic.active() ? 0x6a080e1d : 0x62050c18);
            return;
        }
        float x = b.x(), y = b.y(), w = b.width(), h = b.height();
        boolean dock = layer == Layer.DOCK;
        float r = radius(b, dock);
        int blur = Minecraft.getInstance().options.getMenuBackgroundBlurriness();
        boolean acrylic = VisionAcrylic.active();
        int opacity = acrylic ? (dock ? 150 : 137) : LampPreview.live() || blur == 0 ? 228 : blur < 3 ? 195 : 164;
        // Newer HiOre treats a nonzero border as stroke only. The acrylic pass
        // needs filled alpha. Keep the old 32% interior tint and let VisionHighlight draw the rim.
        int tint = acrylic ? 0x3c4047 : 0x373b43;
        rounded(g, x, y, w, h, r, opacity << 24 | tint);
    }

    // The falloff texture has zero coverage outside its inscribed ellipse. Keep the
    // ellipse and both edge glints within the same curved silhouette as the glass.
    static void light(IRenderContext g, Rect2f b, float r, float pointerX, float pointerY,
                      float hover, float flight, float reflection) {
        float intensity = Math.max(hover, flight);
        if (b.width() < 2*r || b.height() < 2*r || intensity < .01f) return;
        float w = Math.min(186, b.width()), h = Math.min(158, b.height());
        float cx = b.x() + Math.clamp(pointerX-b.x(), w/2, b.width()-w/2);
        float cy = b.y() + Math.clamp(pointerY-b.y(), h/2, b.height()-h/2);
        if (flight > 0) {
            cx += (b.x()+b.width()*.5f-cx)*flight;
            cy += (b.y()+h/2-cy)*flight;
        }
        g.pushOpacity(.115f*intensity+.065f*flight);
        try { texture(g, LIGHT, cx-w/2, cy-h/2, w, h); }
        finally { g.popOpacity(); }

        float left = Math.abs(pointerX-b.x()), right = Math.abs(pointerX-b.right());
        float up = Math.abs(pointerY-b.y()), down = Math.abs(pointerY-b.bottom());
        float side = hover * Math.max(0, 1-Math.min(left,right)/100);
        float top = Math.max(flight, hover * Math.max(0, 1-Math.min(up,down)/96));
        float longEdge = Math.min(b.height()/2-r, 51);
        float shortEdge = Math.min(b.width()/2-r, 64);
        if (longEdge > 3 && side > 0) {
            float y = longEdge < 51 ? b.y()+b.height()/2 : b.y()+Math.clamp(pointerY-b.y(), r+51, b.height()-(r+51));
            glint(g, left < right ? b.x()+.7f : b.right()-.7f, y, longEdge, side, false);
        }
        if (shortEdge > 3 && top > 0) {
            float aim = flight > 0 ? b.x()+b.width()*(.5f+.3f*reflection) : pointerX;
            float x = shortEdge < 64 ? b.x()+b.width()/2 : b.x()+Math.clamp(aim-b.x(), r+64, b.width()-(r+64));
            glint(g, x, flight > 0 || up < down ? b.y()+.7f : b.bottom()-.7f, shortEdge, top, true);
        }
    }

    private static void glint(IRenderContext g, float x, float y, float half, float intensity, boolean horizontal) {
        for (int i=0; i<5; i++) {
            float a = half*(1-.18f*i), b = .55f+.4f*(4-i);
            float dx = horizontal ? a : b, dy = horizontal ? b : a;
            rounded(g, x-dx, y-dy, 2*dx, 2*dy, b, Math.round((8+15*i)*intensity)<<24 | 0xc3eaff);
        }
    }

    static void themeIcon(IRenderContext g, Rect2f b) {
        texture(g, "clair_de_mcoo:textures/gui/prism.png", b.x()+10, b.y()+(b.height()-12)/2, 12, 12);
    }

    // HiOre rounds blit coordinates to whole GUI units. Preserve the sub-unit HUD position.
    static void texture(IRenderContext g, String id, float x, float y, float w, float h) {
        g.pushTransform(x, y, 1);
        try {
            g.submitTexture(id, new Rect2f(0, 0, w, h), 0xffffffff);
        } finally {
            g.popTransform();
        }
    }

    private static int white(int alpha) { return (alpha << 24) | 0xffffff; }

    private static void focus(IRenderContext g, float x, float y, float w, float h) {
        rounded(g, x-1.5f, y-1.5f, w+3, h+3, h/2+1.5f, FOCUS);
        rounded(g, x-.5f, y-.5f, w+1, h+1, h/2+.5f, 0xff253545);
    }

    private static void pill(IRenderContext g, float x, float y, float w, float h, int fill) {
        rounded(g, x, y+1, w, h, h/2, 0x28030b14);
        rounded(g, x, y, w, h, h/2, fill);
        rounded(g, x+.5f, y+.5f, w-1, h-1, (h-1)/2, 0x22ffffff, .5f);
    }

    static void link(IRenderContext g, VisionHighlight material, Rect2f b, boolean active, float hover, boolean focused,
                     float pressure, float arrival) {
        if (!active && hover == 0 && !focused) return;
        float x = b.x(), y = b.y(), w = b.width(), h = b.height();
        if (focused) focus(g, x, y, w, h);
        // Equal right and vertical insets keep the arrow concentric with the end cap.
        float inset = active ? 1.1f * pressure + 5 * (1 - arrival) : 0;
        float edge = inset*.28f;
        x += inset;
        y += edge;
        w -= inset+edge;
        h -= 2*edge;
        if (active) rounded(g, x, y+1, w, h, h/2, 0x20071222);
        if (material != null && material.link(x,y,w,h,hover,active,arrival)) return;
        if (active) pill(g, x,y,w,h, 0xbde1eeff);
        else rounded(g, x,y,w,h,h/2, white(Math.round(31*hover)));
    }

    static void action(IRenderContext g, Rect2f b, ButtonVariant variant, float hover,
                       float pressure, boolean focused) {
        boolean primary = variant == ButtonVariant.PRIMARY;
        boolean ghost = variant == ButtonVariant.GHOST;
        if (ghost && hover == 0 && !focused) return;
        float w = b.width(), h = b.height();
        if (focused) focus(g, b.x(), b.y(), w, h);
        float dx = 1.75f*pressure - .75f*hover, dy = pressure - .5f*hover;
        float dim = Math.max(0, pressure);
        int fill = primary ? white(230 + Math.round(25*hover - 42*dim))
                : white(46 + Math.round(31*hover - 32*dim));
        if (ghost) rounded(g, b, h/2, white(Math.round(34*hover)));
        else pill(g, b.x()+dx, b.y()+dy, w-2*dx, h-2*dy, fill);
    }

    // Stay on the straight section of the capsule so highlights cannot spill over its ends.
    // All layers go through the active HiOre transform and scroll clip.
    private static void reflection(IRenderContext g, float x, float y, float width, float height,
                                   float lightX, float hover) {
        if (hover <= .01f) return;
        float half = Math.min(23, (width-height)*.32f);
        if (half < 2) return;
        float start = x+height*.5f+half, end = x+width-height*.5f-half;
        float cx = Math.clamp(lightX, start, Math.max(start,end));
        rounded(g, cx-half, y+.25f, half*2, 1.5f, .75f, white(Math.round(27*hover)));
        rounded(g, cx-half*.62f, y+.25f, half*1.24f, .75f, .375f, white(Math.round(74*hover)));
        rounded(g, cx-half*.25f, y+.25f, half*.5f, .5f, .25f, white(Math.round(96*hover)));
    }

    static void choice(IRenderContext g, Rect2f b, Rect2f indicator, float hover, boolean focused, float lightX) {
        float x = b.x(), y = b.y(), w = b.width(), h = b.height();
        if (focused) focus(g, x, y, w, h);
        rounded(g, b, h/2, 0x3ebed7f5);
        rounded(g, x+.6f, y+.6f, w-1.2f, h-1.2f, h/2-.6f, 0xa009162b);
        reflection(g, x, y, w, h, lightX, hover);

        // Bright bevel over a cool translucent core. Dark selected text also stays
        // legible on the part of a label covered during a multi-segment slide.
        x = indicator.x(); y = indicator.y(); w = indicator.width(); h = indicator.height();
        rounded(g, x, y+.8f, w, h, h/2, 0x54051228);
        rounded(g, indicator, h/2, 0xd6ddf1ff);
        rounded(g, x+.6f, y+.6f, w-1.2f, h-1.2f, h/2-.6f, 0x6578b9e9);
        rounded(g, x+.85f, y+.45f, w-1.7f, h-2, h/2-1, white(126+Math.round(34*hover)));
        reflection(g, x, y, w, h, lightX, hover);
    }

    private static void thumb(IRenderContext g, float x, float y, float radius, float stretch,
                              float lightX, float hover) {
        float left = x-radius-stretch, width = (radius+stretch)*2, height = 2*radius;
        float shift = Math.clamp((lightX-x)/12, -1f, 1f)*hover;
        rounded(g, left-.5f, y-radius+.25f, width+1, height+1, radius+.5f, 0x6004121f);
        rounded(g, left, y-radius, width, height, radius, 0xf8c4e1f6);
        rounded(g, left+.45f, y-radius+.1f, width-.9f, height-.9f, radius-.45f, PEARL);
        // A small moving catchlight over the white lens, independent of thumb position.
        rounded(g, x-radius*.5f+shift*radius*.33f, y-radius*.77f, radius, radius*.48f, radius*.24f, 0xffffffff);
    }

    static void toggle(IRenderContext g, float x, float y, float t, float hover, float pressure, boolean focused,
                       float lightX) {
        float eased = Math.clamp(t,0f,1f);
        if (focused) focus(g, x, y, 26, 14);
        rounded(g, x, y, 26, 14, 7, 0x72d2e8ff);
        rounded(g, x+.6f, y+.6f, 24.8f, 12.8f, 6.4f, 0xbc35475c);
        if (eased > 0) rounded(g, x+.5f, y+.5f, 25, 13, 6.5f, Math.round(245*eased) << 24 | 0x17bf8c);
        rounded(g, x+1.75f, y+.65f, 22.5f, 7, 3.5f, white(22+Math.round(24*hover)));
        reflection(g, x, y, 26, 14, lightX, hover);
        // Stretch most at mid-travel, where the track has room on both sides.
        float stretch = 7*eased*(1-eased) + .75f*Math.max(0, pressure);
        thumb(g, x+7+12*t, y+7, 5.5f+.35f*hover-.35f*pressure, stretch, lightX, hover);
    }

    static void slider(IRenderContext g, float x, float y, float w, float thumb, float hover,
                       float pressure, boolean focused, float lightX) {
        float half = 2 + .25f*hover + .55f*pressure;
        rounded(g, x, y-half, w, 2*half, half, 0x65c3d8f2);
        rounded(g, x+.5f, y-half+.5f, w-1, 2*half-1, half-.5f, 0x980a182b);
        rounded(g, x, y-half, thumb-x, 2*half, half, 0xea81c7f5);
        rounded(g, x+.5f, y-half+.4f, thumb-x-1, half, half*.5f, 0x88edfdff);
        reflection(g, x, y-half, w, 2*half, lightX, hover);
        if (focused) {
            disc(g, thumb, y, 8.5f, FOCUS);
            disc(g, thumb, y, 7.5f, 0xff243447);
        } else if (hover > 0) {
            disc(g, thumb, y, 9+pressure, white(Math.round(hover*(41+22*pressure))));
        }
        thumb(g, thumb, y, 5.5f + hover*.5f + .85f*pressure, 0, lightX, hover);
    }
}
