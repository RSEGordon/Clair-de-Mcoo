package dev.mcoo.irisaddon;

import dev.mcoo.irisaddon.optics.RayMath;

/** Run via the microRayTest task. No client, graphics context or test framework required. */
public final class MicroVoxelRayChecks {
    private static final short[] rows = new short[21 * 256];
    private static final double[] hit = new double[4];
    private static int checks;

    private static void check(double x, double y, double z, double dx, double dy, double dz,
                              double start, double end, double distance, int nx, int ny, int nz) {
        boolean found = MicroVoxelRay.intersect(rows,20,0,0,0,x,y,z,dx,dy,dz,start,end,nx,ny,nz,hit);
        checks++;
        if (found != (distance >= 0) || (found && (Math.abs(hit[0]-distance) > 1e-7
                || hit[1] != nx || hit[2] != ny || hit[3] != nz))) {
            throw new AssertionError("case " + checks + " expected " + distance + " got "
                    + (found ? java.util.Arrays.toString(hit) : "miss"));
        }
    }

    private static void checkBeamProfile() {
        for (float sharp : new float[]{.3f, .92f})
            for (float soft : new float[]{0, .38f, 1})
                for (float focus : new float[]{0, 1, 2})
                    for (float aperture : new float[]{0, .15f, .2f}) {
                        var p = BeamProfile.of(sharp, soft, focus, aperture);
                        double previous = p.weight(0);
                        if (!(previous >= 1 && p.gain() <= 1.32f && p.weight(1) == 0))
                            throw new AssertionError("Beam center or cutoff " + p);
                        for (int i = 1; i <= 256; i++) {
                            double value = p.weight(i / 256.0);
                            if (!(value >= 0 && value <= previous))
                                throw new AssertionError("Non-monotone beam " + p);
                            previous = value;
                        }
                    }
        var soft = BeamProfile.of(.92f, .38f, 1, .2f);
        var hard = BeamProfile.of(.92f, 0, 1, .2f);
        if (soft.weight(0) < hard.weight(0) || soft.weight(.9) >= hard.weight(.9))
            throw new AssertionError("Moving head focus or feather");
        System.out.println("Beam profile center, falloff and cutoff passed");
    }

    private static void checkLaser() {
        if (SearchlightGeometry.LASER_RADIUS * 2 != .0625f
                || !SearchlightGeometry.couldBeLens(.125f,.125f,.0625f)
                || SearchlightGeometry.couldBeLens(.125f,.125f,.125f))
            throw new AssertionError("LC quartz aperture");
        for (double n : new double[]{1.333, 1.5}) {
            double critical = Math.asin(1/n);
            if (RayMath.transmittedCosSquared(n, 1, Math.cos(critical - .0001)) <= 0
                    || RayMath.transmittedCosSquared(n, 1, Math.cos(critical + .0001)) >= 0
                    || RayMath.transmittedCosSquared(1, n, 0) <= 0)
                throw new AssertionError("Critical angle " + n);
        }
        if (RayMath.prismExit(-1, false, .88) || RayMath.prismExit(1, true, 1)
                || !RayMath.prismExit(0, false, .85) || !RayMath.prismExit(-1, true, .88))
            throw new AssertionError("Parallel slab, side exit or oblique TIR");
        System.out.println("Laser aperture and critical angles passed");
    }

    private static void checkReheat() {
        var slow = new IrisJetFlameCollector.Reheat();
        var fast = new IrisJetFlameCollector.Reheat();
        if (slow.update(0, 1, false) != 0 || fast.update(0, .09f, true) != 0)
            throw new AssertionError("reheat at idle or without afterburner");
        float mid = slow.update(2, 1, true);
        for (int i = 1; i < 16; i++) fast.update(i / 8.0, 1, true);
        if (!(mid > 0 && mid < 1) || Math.abs(fast.update(2, 1, true) - mid) > 1e-5
                || slow.update(2, 1, false) != mid)
            throw new AssertionError("reheat depends on render frame rate or advances during pause");
        float full = slow.update(5, 1, true);
        float cooling = slow.update(6, 1, false);
        if (full < .99f || !(cooling > 0 && cooling < full) || slow.update(8, 1, false) != 0
                || fast.update(1, 1, false) != 0)
            throw new AssertionError("reheat shutdown or replay seek");
        var apiDriven = new IrisJetFlameCollector.Reheat();
        if (apiDriven.update(10, 0.0f) != 0 || Math.abs(apiDriven.update(12, 0.8f) - 0.5f) > 1e-4
                || Math.abs(apiDriven.update(14, 0.8f) - 0.8f) > 1e-4)
            throw new AssertionError("API-driven reheat target ramp");
        System.out.println("Reheat transition checks passed");
    }

    private static void checkWheelSlip() {
        for (int i = 0; i < 4; i++) {
            boolean rear = i >= 2;
            WheelSlip wheel = new WheelSlip();
            double x = i % 2 == 0 ? -.8 : .8, z = rear ? -1.4 : 1.4;
            wheel.sample(x, z, 0, rear, 0, 12, 12, false, false, 0, .05f);
            if (wheel.sample(x, z - .6, 0, rear, 0, 12, 12, true, false, 0, .05f) != 0)
                throw new AssertionError("rolling backwards under braking");
            if (wheel.sample(x + .6, z, 0, rear, 0, 12, 12, false, false, 0, .05f) < .9)
                throw new AssertionError("missing sideways skid on wheel " + i);
            wheel.reset();
            for (int n = 0; n < 5; n++) {
                double yaw = -n * .04, radius = 8 - x;
                double ax = 8 - radius * Math.cos(yaw) - (z + 1.4) * Math.sin(yaw);
                double az = -radius * Math.sin(yaw) + (z + 1.4) * Math.cos(yaw);
                if (wheel.sample(ax, az, yaw, rear, 19.3f, 6.4f, 6.4f, false, false, 0, .05f) != 0)
                    throw new AssertionError("ordinary curve on wheel " + i);
            }
            wheel.reset();
            for (int n = 0; n < 5; n++) {
                float slip = wheel.sample(x, z + .5 * n, 0, rear, 0, 10, 0, true, true, 0, .05f);
                if ((slip > 0) != (rear && n >= 3)) throw new AssertionError("handbrake lock timing");
            }
            if (wheel.sample(x, z + 2.5, 0, rear, 0, 10, 10, true, false, 0, .05f) != 0)
                throw new AssertionError("grip recovery");
        }
        System.out.println("Four-wheel slip checks passed");
    }

    public static void main(String[] args) throws java.io.IOException {
        float[] scales = {.5f, 1f, 1.3f};
        float[] diameters = {.12f, .25f, .38f};
        for (int i = 0; i < scales.length; i++) {
            float width = .3125f * scales[i];
            float depth = .0625f * scales[i];
            if (!SearchlightGeometry.couldBeLens(width, width, depth)
                    || !SearchlightGeometry.couldBeLens(width + .009f, width, depth)
                    || SearchlightGeometry.couldBeLens(width, width, depth + .011f))
                throw new AssertionError("Searchlight scale " + scales[i]);
            for (float angle : new float[]{5, 15, 30, 45, 60, 80}) {
                double slope = Math.tan(Math.toRadians(angle * .5));
                float offset = SearchlightGeometry.startOffset(scales[i], angle);
                if (Math.abs(-2 * offset * slope - diameters[i]) > 1e-6 || diameters[i] > width)
                    throw new AssertionError("Aperture at " + scales[i] + " / " + angle);
            }
        }
        if (SearchlightGeometry.brightness(.5f, 100) != 1f
                || SearchlightGeometry.brightness(1f, 150) != 1.5f
                || SearchlightGeometry.brightness(1.3f, 0) != 0f
                || SearchlightGeometry.brightness(1.3f, 50) != 1.125f
                || SearchlightGeometry.brightness(1.3f, 100) != 2.25f)
            throw new AssertionError("Moving-head gain or dimmer response");
        System.out.println("Small, standard and moving-head searchlight checks passed");
        CompatibilityChecks.run();
        checkWheelSlip();
        SkidTrailChecks.run();
        checkBeamProfile();
        checkLaser();
        checkReheat();
        checkOpticalSampling();
        for (int y=0; y<16; y++) for (int z=0; z<16; z++)
            rows[20*256 + y*16 + z] = (short)(y < 8 ? 0xffff : 0);
        check(.25,3,.25,0,-1,0,2,3,2.5,0,1,0);
        check(.25,3,.25,0,-1,0,2,2.49,-1,0,1,0);
        check(-1,.75,.25,1,0,0,1,2,-1,-1,0,0);
        check(-1,.25,.25,1,0,0,1,2,1,-1,0,0);
        // Tread and riser in a stair, including an oblique ray crossing both X and Z cells.
        java.util.Arrays.fill(rows,20*256+128,21*256,(short)0xff00);
        check(-1,.75,.25,1,0,0,1,2,1.5,-1,0,0);
        check(.25,1,.25,0,-1,0,0,1,.5,0,1,0);
        check(0,.8,.1,.8,0,.6,0,1,.625,-1,0,0);
        check(0,.8,.2,.6,-.8,0,0,1,.375,0,1,0);
        // Rays from below, inverted slab, and a mirrored stair.
        java.util.Arrays.fill(rows,20*256,21*256,(short)0);
        java.util.Arrays.fill(rows,20*256+128,21*256,(short)0xffff);
        check(.25,-2,.25,0,1,0,2,3,2.5,0,-1,0);
        java.util.Arrays.fill(rows,20*256,20*256+128,(short)0x00ff);
        check(2,.25,.25,-1,0,0,1,2,1.5,1,0,0);
        if (PbrOptics.coherentFraction(.95)<=PbrOptics.coherentFraction(.4)
                || PbrOptics.schlick(.04,.1)<=PbrOptics.schlick(.04,1))
            throw new AssertionError("roughness / Fresnel response");
        var gold=PbrOptics.evaluate(0xffff00,0x8080ff,0xffdc42,1,1,
                0,0,-1,0,0,1,1,0,0,1);
        if (gold.red()<=gold.blue() || gold.energy()<.8 || gold.nz()!=1)
            throw new AssertionError("tinted metal");
        var tilted=PbrOptics.evaluate(0xff0800,0x9880ff,0xffffff,1,1,
                0,0,-1,0,0,1,1,0,0,1);
        if (tilted.nx()<=0 || tilted.nz()>=1) throw new AssertionError("TBN normal");
        var roughMetal=PbrOptics.evaluate(0x8ae800,0x7f6cff,0x343137,1,1,
                0,0,-1,0,0,1,1,0,0,1);
        if (roughMetal.energy()!=0) throw new AssertionError("rough metal volume streaks");
        var edge=PbrOptics.evaluate(0xff0000,0xff00ff,0xffffff,1,1,
                0,0,-1,0,0,1,1,0,0,1);
        if (edge.nz()<.99984 || Math.abs(edge.energy()-.04)>.001)
            throw new AssertionError("normal tilt / dielectric energy");
        var damp=ContrailWeather.estimate(0,250,0,192,.5f,true,1,1,1,60,true);
        var dry=ContrailWeather.estimate(0,250,0,192,.5f,false,0,1,1,60,true);
        var warm=ContrailWeather.estimate(0,90,0,192,.5f,true,1,1,1,60,true);
        var idle=ContrailWeather.estimate(0,250,0,192,.5f,true,1,0,1,60,true);
        var ground=ContrailWeather.estimate(0,250,0,192,.5f,true,1,1,1,60,false);
        if (damp.exhaust()<=dry.exhaust() || damp.lifetime()<=dry.lifetime()
                || warm.exhaust()!=0 || idle.exhaust()!=0 || ground.exhaust()!=0
                || ground.wing()!=0 || warm.wing()<=0)
            throw new AssertionError("wing vapor / exhaust separation");
        var wake = damp.shipWake(45);
        if (warm.shipWake(45).exhaust() != 0 || damp.shipWake(18).exhaust() != 0
                || !(wake.exhaust() > 0 && wake.exhaust() < damp.exhaust())
                || wake.lifetime() >= damp.lifetime() || idle.shipWake(45).exhaust() != 0)
            throw new AssertionError("spacecraft condensation envelope");
        System.out.println("LabPBR and contrail weather checks passed");
        System.out.println("MicroVoxelRay passed " + checks + " cases");
    }

    private static void checkOpticalSampling() {
        boolean dense = OpticalRaySampling.dense(false, 16, 7180);
        if (!dense || !OpticalRaySampling.dense(dense, 5, 3800)
                || OpticalRaySampling.dense(false, 5, 3800) || OpticalRaySampling.dense(dense, 1, 7900)
                || OpticalRaySampling.dense(dense, 16, 200))
            throw new AssertionError("Dense optics tier flaps or affects sparse scenes");
        int phases = 0;
        for (int i = 0; i < 16; i++) {
            long key = (0xCBF29CE484222325L ^ (i * 3000L)) * 0x100000001B3L;
            phases |= 1 << (OpticalRaySampling.refreshPhase(key) & 7);
        }
        if (Integer.bitCount(phases) < 4) throw new AssertionError("Aligned light refresh burst");
        for (float slope : new float[]{.05f, .1f, .12f, .25f, .65f}) {
            int previous = 0;
            for (int base : new int[]{64, 144, 256}) {
                int budget = OpticalRaySampling.extraBudget(base, 1);
                int count = OpticalRaySampling.count(base, 120, -.5f, slope, budget);
                if (count < previous || count < base || count - base > budget
                        || (base == 64 && count != base) || (slope < .12f && count > 256))
                    throw new AssertionError("Non-monotonic or unbounded optical sampling");
                previous = count;
            }
        }
        if (OpticalRaySampling.count(256, 120, -.5f, .3f, 768) != 1024
                || OpticalRaySampling.count(144, 10, -.5f, .3f, 768) != 144)
            throw new AssertionError("Near and far beam footprint selection");
        for (int lights = 1; lights <= 32; lights++) {
            int budget = OpticalRaySampling.extraBudget(144, lights);
            for (int i = 0; i < lights; i++) {
                budget -= OpticalRaySampling.count(144, 160, -.5f, .4f, budget) - 144;
                if (budget < 0) throw new AssertionError("Optical frame budget overrun");
            }
        }
        System.out.println("Optical sampling and multi-light budget checks passed");
    }
}
