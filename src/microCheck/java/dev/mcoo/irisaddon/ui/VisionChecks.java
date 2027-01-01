package dev.mcoo.irisaddon.ui;

import dev.mcoo.irisaddon.IrisAddonConfig;
import dev.mcoo.irisaddon.LightStudy;
import dev.mcoo.irisaddon.ui.VisionDynamics.Role;
import org.joml.Vector2f;

import java.util.Arrays;

/** Headless checks for panel geometry, curved HUD input and immutable lighting snapshots. */
public final class VisionChecks {
    private VisionChecks() {}

    public static void run() {
        checkMotion();
        checkNavigation();
        checkPanelSprings();
        checkFlights();
        for (float height : new float[]{17.25f, 20f, 22.5f, 24f, 27.625f, 31f}) {
            float x = VisionLayout.arrowX(107.5f, height);
            float start = 107.5f - VisionLayout.arrowWidth(height);
            float radius = Math.min(8, height/2-1);
            if (x-radius < start || x+radius >= 107.5f || Math.abs(107.5f-x-height/2) > 1e-5f)
                throw new AssertionError("Arrow missed its end cap or target");
        }
        checkProjection();
        for (int width : new int[]{606, 632, 689, 690, 719, 720, 847, 848, 952, 1272, 1720}) {
            for (int height : new int[]{334, 352, 446, 532, 860}) {
                VisionLayout v = VisionLayout.fit(width, height);
                if (v.centerWidth() < v.inspector() || v.inspector() < 225
                        || v.floatingHeight() < 196 || v.centerWidth() < 6*34-6)
                    throw new AssertionError("No room for a second inspector and shelf " + v);
                for (int actions : new int[]{24,54}) {
                    var bar = v.toolbar(8,actions);
                    float total = 16 + actions + bar.label() + bar.presets() + bar.status()
                            + bar.theme() + bar.reset() + bar.save() + bar.done()
                            + (bar.label()==0 ? 6 : 7) * bar.gap();
                    if (bar.presets() < 6*36 || bar.status() < 0 || Math.abs(total-v.barWidth()) > .01f
                            || v.windowY(0)!=v.sideY() || v.windowHeight(0)!=v.sideHeight()
                            || v.shelfY()+VisionLayout.SHELF!=height-v.edge())
                        throw new AssertionError("Toolbar, cards or shelf do not fit " + v + " " + bar);
                }
                for (int i = 0; i < 8; i++) {
                    float y = v.windowY(i), x = v.windowX(i);
                    if (y < v.edge() + VisionLayout.DOCK + v.gap())
                        throw new AssertionError("Window covers screen actions " + v);
                    if (x < v.edge()+v.rail()+v.gap() || x+v.inspector() > width-v.edge()
                            || y < v.sideY() || y+v.windowHeight(i) > v.shelfY()-v.gap() || v.windowHeight(i) < 184)
                        throw new AssertionError("Window covers toolbar or rail " + i + " " + v);
                    if (i == 1 && x+v.inspector()+v.gap() > v.windowX(0))
                        throw new AssertionError("First tool covers inspector " + v);
                    for (int j=0;j<i;j++) if (x == v.windowX(j) && y == v.windowY(j))
                        throw new AssertionError("Repeated anchor " + v);
                }
                float sampleHalf = v.sampleSize() / 2;
                if (v.centerWidth() < 196 || v.sampleSize() < 196
                        || v.centerX()-sampleHalf < v.edge()+v.rail()+v.gap()
                        || v.centerX()+sampleHalf > v.rightX()-v.gap()
                        || v.sideHeight()/2 < sampleHalf)
                    throw new AssertionError("Vision panel overlap " + v);
            }
        }
        try {
            changed(LightStudy.Mode.BEAM, () -> IrisAddonConfig.setBeamIntensity(0));
            changed(LightStudy.Mode.BEAM, () -> IrisAddonConfig.setBeamSurfaceLightIntensity(0));
            changed(LightStudy.Mode.OPTICS, () -> IrisAddonConfig.setReflection(false));
            changed(LightStudy.Mode.LASER, () -> IrisAddonConfig.setLaserReflection(false));
            changed(LightStudy.Mode.BLOOM, () -> IrisAddonConfig.setBloomEnabled(false));
            changed(LightStudy.Mode.STAR, () -> IrisAddonConfig.setStarburstApertureBlades(7));
        } finally {
            IrisAddonConfig.resetDefaults();
        }
        System.out.println("Vision layout and five sample lighting modes passed");
    }

    private static void checkNavigation() {
        if (Role.TOP.foldable() || Role.RAIL.foldable() || !Role.MAIN.foldable())
            throw new AssertionError("Permanent navigation must not be on the shelf");
        for (int hz : new int[]{24,30,60,144,240}) {
            float hover = 0;
            for (int i=0; i<hz; i++) {
                boolean entering = i < hz/2;
                float next = VisionDynamics.focus(hover, entering, 1f/hz);
                float zoom = VisionDynamics.labelScale(next, 1, 50, 71);
                if (next < 0 || next > 1 || (entering ? next < hover : next > hover)
                        || zoom < 1 || zoom > 1.065f || VisionDynamics.labelScale(next, 1, 80, 70) != 1
                        || VisionDynamics.labelScale(next, 1, 80, 81) > 81f/80)
                    throw new AssertionError("Navigation zoom clipped or jumped at " + hz);
                hover = next;
            }
            if (hover != 0) throw new AssertionError("Hover failed to settle at " + hz);
        }
    }

    private static void checkFlights() {
        for (int hz : new int[]{24, 30, 60, 144, 240}) {
            for (float start : new float[]{0, 196, 496}) {
                var flight = start == 0 ? VisionFlight.open(32, 128) : VisionFlight.transfer(32, 128, start);
                float target = start < 250 ? 496 : 196;
                float low = 1, high = 0;
                boolean landed = false;
                for (int frame=0; frame<hz; frame++) {
                    boolean arrived = flight.advance(1f/hz);
                    float left = flight.remaining();
                    float size = flight.scale();
                    float h = flight.panelHeight(target);
                    if (!(left >= -.0151f && left <= 1 && size <= (start == 0 ? 1.025f : 1.009f) && size >= (start == 0 ? .33f : .942f))
                            || h < Math.min(start,target) || h > Math.max(start,target)
                            || (landed && left > 0))
                        throw new AssertionError("Unstable window transition at " + hz);
                    low = Math.min(low, size);
                    high = Math.max(high, size);
                    landed |= left < 0;
                    if (arrived) break;
                }
                if (!landed || low > .96f || high < (start == 0 ? 1.020f : 1.006f) || flight.remaining() != 0
                        || flight.content() != 1 || flight.alpha() != 1 || flight.moving()
                        || flight.scale() != 1 || flight.panelHeight(target) != target || flight.arc() != 0)
                    throw new AssertionError("Window missed its destination at " + hz);
            }
        }
    }

    private static void checkMotion() {
        for (int cross = -1; cross <= 1; cross++) {
            float previous = 0;
            for (int i = 1; i <= 100; i++) {
                float x = i / 100f, value = VisionLens.response(x, cross);
                if (!(previous < value && value <= 1 && value == -VisionLens.response(-x, cross)
                        && value == VisionLens.response(x, -cross) && (i == 100 ? value == 1 : value < x)))
                    throw new AssertionError("Invalid gaze response at " + x + ", " + cross);
                previous = value;
            }
        }
        if (VisionLens.response(0, 1) != 0 || VisionLens.follow(.5f, -1, 0) != .5f)
            throw new AssertionError("HUD moved at rest");
        for (int fps : new int[]{30, 60, 144}) {
            float position = -1;
            for (float target : new float[]{1, -.8f, 0}) {
                for (int i = 0; i < fps; i++) {
                    float next = VisionLens.follow(position, target, 1f / fps);
                    if (!(next >= Math.min(position, target) && next <= Math.max(position, target)))
                        throw new AssertionError("HUD overshot at " + fps + " fps");
                    position = next;
                }
                if (Math.abs(position - target) > 1e-5f)
                    throw new AssertionError("HUD failed to settle at " + fps + " fps");
            }
        }
    }

    private static void checkPanelSprings() {
        float previousReveal = 1;
        for (Role role : new Role[]{Role.TOP, Role.RAIL, Role.MAIN, Role.LAMP}) {
            float[] reference = null;
            for (int hz : new int[]{30, 60, 144}) {
                var motion = new VisionDynamics(role);
                if (motion.reveal() != 0) throw new AssertionError("Visible before entry " + role);
                // Sample during entry at the same instant, exactly 1/6 s at all three frame rates.
                for (int i = 0; i < hz/6; i++) motion.update(.6f, -.4f, 1f/hz);
                float[] sample = {motion.horizontal(), motion.vertical(), motion.reveal(), motion.reflection()};
                if (reference == null) reference = sample;
                for (int i = 0; i < sample.length; i++)
                    if (!(Math.abs(sample[i]-reference[i]) < 1e-4f))
                        throw new AssertionError("Frame-dependent spring " + role + " at " + hz + " Hz");
                if (hz == 30 && role != Role.LAMP) {
                    if (!(0 < motion.reveal() && motion.reveal() < previousReveal))
                        throw new AssertionError("Panel entry order " + role);
                    previousReveal = motion.reveal();
                }
                for (int i = 0; i < hz; i++) {
                    motion.update(-1, 1, 1f/hz);
                    if (!(Math.abs(motion.horizontal()) <= 1 && Math.abs(motion.vertical()) <= 1))
                        throw new AssertionError("Panel outside travel limits " + role);
                }
                if (motion.reveal() != 1 || Math.abs(motion.horizontal()-role.depth) > .001f
                        || Math.abs(motion.vertical()+.7f*role.depth) > .001f)
                    throw new AssertionError("Incorrect resting depth " + role);
            }
        }
        float previousTravel = 1;
        for (Role role : new Role[]{Role.TOP, Role.RAIL, Role.MAIN, Role.LAMP}) {
            var motion = new VisionDynamics(role);
            motion.still();
            motion.update(1, 1, 1f/30);
            float travel = -motion.horizontal();
            if (!(0 < travel && travel < previousTravel)) throw new AssertionError("Panel response " + role);
            previousTravel = travel;
            motion.still();
            motion.update(0, 0, 1f/60);
            if (motion.horizontal() != 0 || motion.vertical() != 0 || motion.reflection() != 0 || motion.reveal() != 1)
                throw new AssertionError("Residual motion after still " + role);
        }
    }

    private static void checkProjection() {
        float worst = 0;
        for (int[] size : new int[][]{{800, 480}, {1280, 720}, {1365, 767}, {1920, 1080},
                {1920, 1200}, {1080, 1920}, {3440, 1440}, {3840, 2160}, {5120, 1440}, {7680, 4320}}) {
            for (int x = -1; x <= 1; x++) {
                for (int y = -1; y <= 1; y++) {
                    VisionLens lens = new VisionLens(size[0], size[1], x, y);
                    checkCurvature(lens);
                    worst = Math.max(worst, checkMesh(lens));
                }
            }
        }
        System.out.println("Vision motion and curved HUD checks passed, max sampled pointer error " + worst + " px");
    }

    private static void checkCurvature(VisionLens lens) {
        float w = lens.width(), h = lens.height();
        for (int sx : new int[]{-1, 1}) {
            for (int sy : new int[]{-1, 1}) {
                float x = (.5f + sx*.5f) * w, y = (.5f + sy*.5f) * h;
                var corner = lens.project(x, y, new Vector2f());
                if (!(corner.x >= -.001f && corner.x <= w+.001f
                        && corner.y >= -.001f && corner.y <= h+.001f))
                    throw new AssertionError("HUD clipped at maximum tilt " + lens);
                if (lens.gazeX() != 0 || lens.gazeY() != 0) continue;
                var side = lens.project(x, h/2, new Vector2f());
                var end = lens.project(w/2, y, new Vector2f());
                if (!((corner.x-side.x)*sx > 0 && (corner.y-end.y)*sy > 0))
                    throw new AssertionError("HUD curves away from viewer " + lens);
            }
        }
    }

    private static float checkMesh(VisionLens lens) {
        int cols = lens.cols(), rows = lens.rows();
        float w = lens.width(), h = lens.height(), worst = 0;
        Vector2f a = new Vector2f(), b = new Vector2f(), c = new Vector2f(), d = new Vector2f();
        if (cols < 1 || rows < 1 || lens.project(w/2, h/2, a).distance(w/2, h/2) != 0
                || !(lens.project(0, 0, a).x > 0 && a.y > 0))
            throw new AssertionError("Missing curvature or off-centre lens " + lens);
        for (int i = 0; i < rows; i++) {
            float y0 = i/(float)rows*h, y1 = (i+1)/(float)rows*h;
            for (int j = 0; j < cols; j++) {
                float x0 = j/(float)cols*w, x1 = (j+1)/(float)cols*w;
                lens.project(x0, y0, a);
                lens.project(x0, y1, b);
                lens.project(x1, y1, c);
                lens.project(x1, y0, d);
                if (!((c.x-a.x)*(b.y-a.y) > (c.y-a.y)*(b.x-a.x)
                        && (c.x-a.x)*(d.y-a.y) < (c.y-a.y)*(d.x-a.x)))
                    throw new AssertionError("Folded HUD triangle " + lens);
                // Compare analytic picking against the actual two triangles of each GUI quad.
                float mx = (x0+x1)/2, my = (y0+y1)/2;
                Vector2f screen = lens.project(mx, my, new Vector2f());
                if (!(lens.unproject(screen.x, screen.y).distance(mx, my) < .01f))
                    throw new AssertionError("Lens inverse drift " + lens);
                float sx = a.x+c.x, sy = a.y+c.y;
                worst = Math.max(worst, lens.unproject(sx/2, sy/2).distance(mx, my));
                worst = Math.max(worst, lens.unproject((sx+b.x)/3, (sy+b.y)/3)
                        .distance((2*x0+x1)/3, (y0+2*y1)/3));
                worst = Math.max(worst, lens.unproject((sx+d.x)/3, (sy+d.y)/3)
                        .distance((x0+2*x1)/3, (2*y0+y1)/3));
            }
        }
        if (!(worst < .25f)) throw new AssertionError("HUD pointer error " + worst + " px for " + lens);
        return worst;
    }

    private static void changed(LightStudy.Mode mode, Runnable edit) {
        IrisAddonConfig.resetDefaults();
        LightStudy before = LightStudy.capture(mode);
        int[] original = new int[128*128], actual = new int[original.length];
        before.render(128, original);
        if (!before.equals(LightStudy.capture(mode))) throw new AssertionError("Invalid cache key");
        edit.run();
        before.render(128, actual);
        if (!Arrays.equals(original, actual)) throw new AssertionError("In-flight settings changed");
        LightStudy after = LightStudy.capture(mode);
        after.render(128, actual);
        if (before.equals(after) || Arrays.equals(original, actual))
            throw new AssertionError("Unresponsive lamp preview " + mode);
    }
}
