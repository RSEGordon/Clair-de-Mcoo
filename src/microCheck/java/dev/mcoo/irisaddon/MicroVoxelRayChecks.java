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

    private static void checkBeamBrightness() {
        var wall = new BeamBrightness(0, 1);
        var air = new BeamBrightness(1, 0);
        if (wall.radiance() != 0 || wall.surface() != 1
                || air.radiance() != .55f || air.surface() != 0)
            throw new AssertionError("Beam and surface brightness must be independent");
        if (!new BeamBrightness(-1, 4).equals(new BeamBrightness(0, 3))
                || !new BeamBrightness(Float.NaN, Float.POSITIVE_INFINITY).equals(new BeamBrightness(1, 1)))
            throw new AssertionError("Invalid brightness limits");
        System.out.println("Independent beam and surface brightness passed");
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

    private static void checkLampSections() {
        var random = new java.util.Random(605);
        int probes = 0;
        for (int fixture = 0; fixture < 200; fixture++) {
            double x = random.nextDouble(-2e6, 2e6), y = random.nextDouble(-64, 320);
            double z = random.nextDouble(-2e6, 2e6);
            double yaw = random.nextDouble(2 * Math.PI);
            double pitch = fixture % 10 == 0 ? Math.PI / 2 : random.nextDouble(-1.57, 1.57);
            double dx = Math.cos(yaw)*Math.cos(pitch), dy = Math.sin(pitch), dz = Math.sin(yaw)*Math.cos(pitch);
            double range = random.nextDouble(10, 200);
            double mouth = fixture % 4 == 0 ? .03125 : .25;
            double slope = fixture % 4 == 0 ? 0 : Math.tan(random.nextDouble(.13, .525));
            var mask = new BeamSectionMask(x, y, z, dx, dy, dz, range, mouth*1.04, slope*1.04);
            for (int i = 0; i < 1024; i++) {
                double t = i % 4 == 0 ? range : random.nextDouble(range);
                double r = (mouth + slope*t) * (i % 3 == 0 ? 1.04 : random.nextDouble(1.04));
                double angle = random.nextDouble(2 * Math.PI);
                double u = r*Math.cos(angle), v = r*Math.sin(angle);
                double px = x + t*dx - u*Math.sin(yaw) - v*dy*Math.cos(yaw);
                double py = y + t*dy + v*Math.cos(pitch);
                double pz = z + t*dz + u*Math.cos(yaw) - v*dy*Math.sin(yaw);
                if (!mask.touches((int)Math.floor(px/16), (int)Math.floor(py/16), (int)Math.floor(pz/16)))
                    throw new AssertionError("Dropped illuminated section at " + px + "," + py + "," + pz);
                probes++;
            }
        }
        var thin = new BeamSectionMask(0, 0, 0, 0, 0, -1, 200, .04, 0);
        if (thin.touches(5, 0, -4) || thin.touches(0, 0, 4) || thin.touches(0, 0, -20))
            throw new AssertionError("Distant section should be skipped");
        var aim = new BeamSectionMask(-18.1, 205.8, 129.95, 0, 0, -1, 195, .28, .28).withAimMargin();
        for (double angle : new double[]{-.074, -.036, 0, .036, .074}) {
            var turn = new BeamSectionMask(-18.18, 205.81, 129.93, Math.sin(angle), 0,
                    -Math.cos(angle), 195, .28, .28);
            if (!aim.covers(turn)) throw new AssertionError("Small lamp movement must reuse the table");
            for (int i = 0; i <= 195; i++) {
                double radius = turn.mouth() + i * turn.slope();
                for (int k = 0; k < 64; k++) {
                    double theta = Math.PI * k / 32, u = Math.cos(theta) * radius, v = Math.sin(theta) * radius;
                    double x = turn.ox() + turn.dx() * i + u * Math.cos(angle);
                    double y = turn.oy() + v;
                    double z = turn.oz() + turn.dz() * i + u * Math.sin(angle);
                    if (!aim.touches((int)Math.floor(x/16), (int)Math.floor(y/16), (int)Math.floor(z/16)))
                        throw new AssertionError("Turning lamp dropped a covered section");
                }
            }
        }
        if (aim.covers(new BeamSectionMask(-18, 206, 130, .1, 0, -Math.sqrt(.99), 195, .28, .28)))
            throw new AssertionError("Large movement must invalidate the table");
        System.out.println("Off-window beam coverage passed " + probes + " points");
        System.out.println("Turning lamp coverage passed " + (5 * 196 * 64) + " points");
    }

    public static void main(String[] args) throws java.io.IOException {
        SkinCutoutChecks.run();
        checkLampSections();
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
        checkBeamBrightness();
        checkBeamProfile();
        checkLaser();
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
        System.out.println("LabPBR checks passed");
        dev.mcoo.irisaddon.ui.VisionChecks.run();
        System.out.println("MicroVoxelRay passed " + checks + " cases");
    }

    private static void checkTransmission() {
        // Red and green lights behind clear plus blue glass used to become identical.
        for (boolean tinted : new boolean[]{true,false}) {
            if (BeamProfile.glassChannel(0,.9f,true,tinted) != 0
                    || BeamProfile.glassChannel(.5f,.25f,true,tinted) != .125f
                    || BeamProfile.glassChannel(.5f,.25f,false,tinted) != (tinted ? .375f : .25f))
                throw new AssertionError("Editor filter or beacon mixing");
        }
        // A planar face must stay flat up to its edge, including off-centre lanes.
        if (BeamProfile.panelRadius(.75,-.6,2,1,.4) != 0
                || Math.abs(BeamProfile.panelRadius(1,0,2,1,.4)-1) > 1e-6
                || BeamProfile.panelRadius(1,1,2,1,.4) < 1.4
                || BeamProfile.panelRadius(1,1,2,1,0) != 0)
            throw new AssertionError("Panel edge or rounded corners");
        // Independently integrate the radial filters from capsule.fsh and surface.fsh.
        for (boolean surface : new boolean[]{false,true}) {
            double integral = 0;
            for (int i=0;i<4096;i++) {
                double r = (i+.5)*2.4/4096;
                double x = Math.clamp((r-.55)/(1.44-.55),0.0,1.0);
                double k = surface ? Math.exp(-2.5*r*r) : Math.exp(-2.2*r*r)*(1-x*x*(3-2*x));
                integral += 2*Math.PI*r*k*2.4/4096;
            }
            for (int n : new int[]{64,384,1024}) {
                for (float r : new float[]{.11f,.14f,.8f,2.5f}) {
                    double energy = n*r*r*integral*BeamProfile.panelWeight(3,1,.5f,n,r,surface);
                    if (Math.abs(energy-8)>.0001) throw new AssertionError("Panel energy "+energy);
                }
            }
        }
        // The old 1/phi rotation made this circular correlation exactly one.
        for (int n : new int[]{64,144,256,1024}) {
            double x=0,y=0;
            int[] sectors=new int[8];
            for (int i=0;i<n;i++) {
                double t=OpticalRaySampling.spectrum(i);
                if (!(t>=0 && t<1 && t==OpticalRaySampling.spectrum(i))) throw new AssertionError("Spectrum phase");
                sectors[(int)(8*t)]++;
                double angle=i*2.399963229728653 + 2*Math.PI*t;
                x+=Math.cos(angle); y+=Math.sin(angle);
            }
            if (Math.hypot(x,y)/n>.12) throw new AssertionError("Colour locked to ray angle");
            for (int samples:sectors) if (Math.abs(samples-n/8)>2) throw new AssertionError("Uneven spectrum");
        }
        for (int b=0;b<=12;b++) {
            float r=OpticalRaySampling.exitRadius(.2f,30,.01f,b);
            if ((b<2 ? r!=.2f : !(r>.2f && r<=.5f))
                    || OpticalRaySampling.exitRadius(.2f,0,.01f,b)!=.2f
                    || OpticalRaySampling.exitRadius(.2f,30,0,b)!=.2f)
                throw new AssertionError("Secondary filter changed interface or primary at bounce "+b);
        }
        System.out.println("Panel flux, spectral independence and secondary footprint checks passed");
    }

    private static void checkOpticalSampling() {
        checkTransmission();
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
