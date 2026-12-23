package dev.mcoo.irisaddon;

final class SkidTrailChecks {
    private static final int S = SkidTrails.STRIDE;

    private static void mark(SkidTrails trails, SkidTrails.Wheel wheel, double x, double z, float time) {
        trails.sample(wheel, x, 0, z, .2f, .8f, .1f, .1f, .1f, .5f, time, 10, false, 0, 1, .05f);
    }

    static void run() {
        checkLampCurve();
        var trails = new SkidTrails(32);
        var wheel = new SkidTrails.Wheel();
        wheel.roll(0, 0, 0);
        mark(trails, wheel, .3, 0, 0);
        mark(trails, wheel, .6, 0, 0);
        if (trails.build(0, 0, 0, 0) != 6) throw new AssertionError("unshared skid cross-section");
        float[] v = trails.vertices();
        for (int i = 0; i < 6; i++) {
            if (Math.abs(v[i * S] - (i / 2) * .3) > 1e-5) throw new AssertionError("extended skid end");
        }
        mark(trails, wheel, 4.6, 1, 1);
        mark(trails, wheel, 7.6, 4, 2);
        int count = trails.build(0, 0, 0, 6);
        v = trails.vertices();
        for (int i = 0; i < count; i += 2) {
            int p = i * S, q = p + S;
            double width = Math.hypot(v[p] - v[q], v[p + 2] - v[q + 2]);
            if (!(Math.abs(width - .496) < 1e-5)) throw new AssertionError("tire width on turn");
            if (i > 0 && (!(v[p] > v[p - 2*S]) || !(v[q] > v[q - 2*S]) || v[p+8] < v[p-2*S+8]))
                throw new AssertionError("fold or discontinuous age along skid");
        }
        wheel.roll(10, 0, 4);
        mark(trails, wheel, 10.3, 4, 3);
        wheel.lift();
        mark(trails, wheel, 11, 4, 3);
        mark(trails, wheel, 30, 4, 3);
        if (trails.size() != 5 || trails.build(0, 0, 0, 6) != count + 6)
            throw new AssertionError("bridged rolling, airborne or teleported wheel");
        v = trails.vertices();
        for (int i = 0; i < S; i++) {
            if (v[(count-1)*S+i] != v[count*S+i] || v[(count+1)*S+i] != v[(count+2)*S+i])
                throw new AssertionError("visible triangles between separate trails");
        }
        trails.expire(10);
        if (trails.size() != 2) throw new AssertionError("expired skid links");
        trails.clear();
        var other = new SkidTrails.Wheel();
        for (int i = 0; i < 90; i++) {
            mark(trails, wheel, i * .3, 0, 20);
            mark(trails, other, i * .3, 3, 20);
        }
        if (trails.size() != 30 || trails.build(0, 0, 0, 20) != 66)
            throw new AssertionError("ring wrap disconnected a wheel or joined two wheels");
        trails.expire(31);
        for (int i = 0; i < 24; i++)
            trails.sample(wheel, 26.7, 0, 0, .2f, 1, .1f, .1f, .1f, .6f, 32, 10, true, 0, 1, .05f);
        if (trails.size() != 1) throw new AssertionError("stacked stationary burnout");
        System.out.println("Continuous skid strip checks passed");
    }

    private static void checkLampCurve() {
        var a = new RibbonCurve.Knot();
        var b = new RibbonCurve.Knot();
        var c = new RibbonCurve.Knot();
        var sample = new RibbonCurve.Knot();
        // A long telemetry step followed by a short live tip on a rising turn.
        b.x = 4;
        c.x = 4.12; c.y = .09; c.z = .20;
        a.tangent(a, b, false);
        b.tangent(a, c, false);
        c.tangent(b, c, false);
        sample.interpolate(a, b, 4, 1);
        double tx = sample.tx / 4, ty = sample.ty / 4, tz = sample.tz / 4;
        sample.interpolate(b, c, .25, 0);
        if (Math.abs(sample.tx * 4 - tx) + Math.abs(sample.ty * 4 - ty) + Math.abs(sample.tz * 4 - tz) > 1e-9
                || !(ty > 0 && tz > 0)) throw new AssertionError("lamp curve kink at unequal sample spacing");
        sample.interpolate(b, c, .25, 1);
        if (sample.x != c.x || sample.y != c.y || sample.z != c.z)
            throw new AssertionError("trail detached from lamp");
        b.tangent(a, c, true);
        if (b.ty != 0) throw new AssertionError("wheel cross-section tilted off road");
        System.out.println("3D lamp tangent and endpoint checks passed");
    }
}
