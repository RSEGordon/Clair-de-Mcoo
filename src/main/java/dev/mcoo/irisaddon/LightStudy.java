package dev.mcoo.irisaddon;

import static dev.mcoo.irisaddon.IrisAddonConfig.*;
import static dev.mcoo.irisaddon.optics.RayMath.smoothstep01;
import static java.lang.Math.*;

/**
 * Small, self-contained lighting study for the settings panel. A snapshot can be
 * painted on a worker, even on the title screen. Nothing enters the world passes.
 */
public final class LightStudy {
    public enum Mode { BEAM, OPTICS, LASER, BLOOM, STAR }

    private record Settings(Mode mode, BeamProfile profile, double beam, double spot, double opacity,
                            boolean shadow, boolean mirror, boolean metal, boolean rough, boolean fresnel,
                            double laser, double spread, double halo, boolean bounce, boolean transmit,
                            double bloom, double radius, double stars, double length, int spikes) {}

    private final Settings s;

    private LightStudy(Settings s) { this.s = s; }

    public static LightStudy capture(Mode mode) {
        boolean laser = mode == Mode.LASER;
        boolean powered = beamEnabled() || mode == Mode.BLOOM || mode == Mode.STAR;
        double bloom = bloomEnabled() && bloomWorldBlockHaloEnabled()
                ? bloomStrength() * (15.5 - bloomMinBrightness()) / (5 * bloomGamma()) : 0;
        double stars = starburstEnabled() && starburstWorldBlocksEnabled()
                ? starburstIntensity() * min(1, (15.2 - starburstMinBrightness()) * .5) : 0;
        return new LightStudy(new Settings(mode, beamProfile(.18f),
                powered && !laser ? beamIntensity() : 0,
                powered && !laser && beamSurfaceLightEnabled() ? beamSurfaceLightIntensity() : 0,
                beamMaxOpacity(), beamEntityOcclusionEnabled(), reflection() && beamMirror(),
                pbr() && metalTint(), pbr() && roughness(), fresnel(),
                powered && laser ? laserCoreIntensity() : 0, laserSpread(),
                bloomLaserHaloEnabled() ? laserHaloStrength() : 0,
                laserReflection() && laserMaxReflections() > 0, laser ? laserRefraction() : beamRefractionEnabled(),
                bloom, bloomRadius(), stars, starburstLength(), starburstSpikeCount()));
    }

    @Override public boolean equals(Object other) {
        return other instanceof LightStudy study && s.equals(study.s);
    }

    @Override public int hashCode() { return s.hashCode(); }

    // Orthographic camera, +Z toward the viewer. The floor tilts away from
    // the viewer. Distances are fractions of the projected frame width.
    private static final double CX = .429, CY = .573, R = .143, FLOOR = .765;
    private static final double X = .254, Y = .211, Z = .192;
    private static final double DX = .430, DY = FLOOR - Y, DZ = -Z;
    private static final double AXIS2 = DX*DX + DY*DY + DZ*DZ;
    private static final double PROJECTED = sqrt(DX*DX + DY*DY);
    private static final double TO_BALL2 = sq(CX-X) + sq(CY-Y) + Z*Z;
    private static final double SLOPE = 3.05;

    private static double sq(double x) { return x*x; }
    private static double glow(double d2) { return 1 / (1 + d2); }
    private static int channel(double v, double grain) {
        return (int) clamp(255 * sqrt(v / (1 + v)) + grain, 0, 255);
    }

    /** Write an opaque, top-down ARGB square. Only the caller's array is modified. */
    public void render(int size, int[] argb) {
        if (size <= 0 || (long) size * size > argb.length) throw new IllegalArgumentException("Image size");
        boolean laser = s.mode == Mode.LASER;
        boolean glass = s.mode == Mode.OPTICS && s.transmit;
        boolean warm = s.mode == Mode.OPTICS || s.mode == Mode.STAR;
        double red = laser || warm ? 1 : .52, green = laser ? .045 : .79, blue = laser ? .14 : warm ? .54 : 1;
        double gain = s.mode == Mode.BLOOM || s.mode == Mode.STAR ? .3 : 1;
        double lens = laser ? s.laser : max(s.spot, s.beam);
        for (int j = 0; j < size; j++) {
            double y = (j+.5)/size, floorZ = (y-FLOOR)*SLOPE;
            double horizon = smoothstep01(.49, .656, y);
            for (int i = 0; i < size; i++) {
                double x = (i+.5)/size;
                double center2 = sq(x-.5) + sq(y-.5);
                if (center2 >= .25) {
                    argb[j*size+i] = 0xff0b0e14;
                    continue;
                }
                double dx = x-CX, dy = y-CY, r2 = dx*dx + dy*dy;
                double p = x-X, q = y-Y;
                double along = (p*DX + q*DY) / PROJECTED;
                double side = (p*DY - q*DX) / PROJECTED;
                double z = floorZ;
                // The cyclorama catches a broad blue strip light along the horizon.
                double room = .004 + .064*sq(glow(sq((y-.61)*7) + sq((x-.375)*2.3)));
                double base = room * (1 - horizon*.6);
                double key = 0, spec = 0, rim = 0;
                if (r2 < R*R) {
                    z = sqrt(R*R-r2);
                    double nx = dx/R, ny = dy/R, nz = z/R;
                    double inv = 1/sqrt(p*p + q*q + sq(Z-z));
                    double incidence = ((Z-z)*nz - p*nx - q*ny)*inv;
                    double lobe = max(0, 2*nz*incidence - (Z-z)*inv);
                    double facing = max(0, incidence);
                    // Reflected ceiling strips and floor. The key uses the same
                    // incident cone and surface multiplier as the pool below it.
                    double rx = 2*nx*nz, ry = 2*ny*nz;
                    double strip = glow(sq((rx+.84)*24) + sq((ry+.27)*2.5)) * smoothstep01(.65,.79, -nx);
                    double bounce = smoothstep01(.12, .73, ry);
                    base = .001 + .017*sq(max(0, -ny)) + .024*strip;
                    rim = s.fresnel ? .47*pow(1-nz, 3)*(.65+.35*nx) : 0;
                    if (s.mirror) {
                        base += .98*sq(strip) + .03*bounce;
                        double edge = smoothstep01(.62,.85,nx);
                        rim += edge*2.8*sq(glow(sq((rx-.69)*20) + sq((ry-.08)*1.6)));
                        rim += .21*sq(glow(sq((ry-.76)*15)+sq((rx-.16)*1.5))) * smoothstep01(.66,.87,ny);
                        base += .067*sq(glow(sq((ry+.46)*7)+sq((rx-.3)*1.6)))*nz;
                    }
                    double incident = footprint(p,q,z) * s.spot * gain;
                    key = incident * facing * (s.metal ? .38 : .68);
                    spec = incident * (8*pow(lobe, s.rough ? 130 : 520) + .35*pow(lobe, 12));
                    if (s.mirror) key += .13*s.spot*bounce*sq(glow(sq((rx-.4)*2)));
                    if (glass) {
                        // A broad transmitted caustic under the opposite rim.
                        double arc = sq(glow(sq((ry-.78)*11) + sq((rx-.38)*2.2)));
                        key = .48*key + s.spot*arc*smoothstep01(.63,.82,ny);
                        base += room*sq(nz);
                    }
                } else if (horizon > 0) {
                    double shadow = s.shadow ? visibility(p,q,z) : 1;
                    double falloff = glow(sq(floorZ*.85));
                    key = s.spot * gain * footprint(p,q,z) * (.045+.955*shadow) * falloff;
                    double contact = sq(glow(sq(dx/.18) + sq(floorZ/.17)));
                    base += .033*falloff*horizon;
                    base *= 1-.8*contact;
                    key *= 1-.75*contact;
                    if (glass) {
                        key += 1.1*s.spot*sq(glow(sq((dx-.087)*12)+sq((floorZ+.14)*19)));
                    }
                    if (s.mirror) {
                        // Virtual image of the sphere reflected in the ground plane.
                        double offset = 2*(FLOOR-CY) / (1 + 1/sq(SLOPE));
                        double d = sqrt(dx*dx + sq(y-CY-offset));
                        double blur = s.rough ? .047 : .008;
                        double reflection = 1-smoothstep01(R-blur, R+blur, d);
                        base *= 1-.6*reflection;
                        key *= 1-.75*reflection;
                        rim = .084*reflection*glow(sq((dx-.055)*15));
                        rim += .054*glow(sq((d-R)*49))*glow(sq(dx*5))*horizon;
                        rim += .044*glow(sq((dx-.9*R)*51.0)+sq(floorZ*2.7));
                        key += .19*s.spot*sq(glow(sq((x-X)*18) + sq((y-.86)*5)));
                    }
                }
                double haze = laser ? laser(x,y) : volume(along,side,p,q,z)*gain;
                double lamp = sq(side/.038) + sq(along/.012);
                if (abs(side)<.049 && along>-.122 && along<.014) {
                    double tube = along + .015*sqrt(1-sq(side/.049));
                    if (tube>-.103 && tube<0) {
                        base = .007 + .12*sq(glow(sq((side+.033)*140)));
                        if (tube<-.02 && tube>-.085) base *= .7+.3*cos(660*tube);
                        if (tube>-.006 || tube<-.099) base += .18;
                        rim = .72*sq(glow(sq((side+.046)*375)));
                    }
                }
                if (lamp < 1.65) base = lamp < 1 ? .05 : .13;
                double d2 = p*p+q*q;
                double flare = lens*(.22*glow(d2*550) + 2.4*sq(glow(d2*4300)));
                if (s.mode == Mode.BLOOM) {
                    double h = 1 / (.03 + .089*s.radius);
                    flare += s.bloom * (.87*sq(glow(d2*h*h)) + .14*sq(glow(sq(x-CX)*32+sq(y-CY+.10)*68)));
                }
                if (s.mode == Mode.STAR && s.stars>0 && d2<.3) {
                    double d = sqrt(d2);
                    double off = d*sin(s.spikes*.5*(atan2(q,p)+.16))*2/s.spikes;
                    flare += 2.8*s.stars*sq(glow(sq(off/.003))) * sq(glow(sq(d/(.15*s.length))));
                }
                double white = spec + lens*max(0, 1.1-lamp)*6 + (laser ? .28*max(0,haze-4) : 0);
                double light = key + haze + flare;
                double vignette = 1-smoothstep01(.38,.5,sqrt(center2));
                int seed = (j*size+i)*0x9e3779b9;
                double grain = ((seed ^ (seed >>> 13)) & 255)/180.0-.18;
                double a = .002 + vignette*(white + .47*base + red*light + .31*rim);
                double b = .003 + vignette*(white + .72*base + green*light + .65*rim);
                double c = .006 + vignette*(white + 1.16*base + blue*light + rim);
                argb[j*size+i] = 0xff000000 | channel(a,grain)<<16 | channel(b,grain)<<8 | channel(c,grain);
            }
        }
    }

    private double footprint(double p, double q, double z) {
        double t = (p*DX + q*DY + (z-Z)*DZ)/AXIS2;
        if (t<=0) return 0;
        double d2 = sq(p-DX*t)+sq(q-DY*t)+sq(z-Z-DZ*t);
        double radius = .036+.21*t;
        return d2 < radius*radius ? s.profile.weight(sqrt(d2)/radius) : 0;
    }

    // Penumbra of the suspended sphere as seen from the lens.
    private static double visibility(double p, double q, double z) {
        double d = p*(CX-X) + q*(CY-Y) - (z-Z)*Z;
        double l2 = p*p + q*q + sq(z-Z);
        if (d<0 || d>=l2) return 1;
        double width = .003 + .018*(1-d/l2);
        return smoothstep01(sq(R-width), sq(R+width), TO_BALL2 - d*d/l2);
    }

    private double volume(double along, double side, double p, double q, double z) {
        if (s.beam<=0 || along<0) return 0;
        double t = along/PROJECTED, radius = .036 + .21*t;
        if (abs(side)>=radius) return 0;
        double half = sqrt(radius*radius - side*side);
        double center = Z+DZ*t, start = max(center-half,z), span = center+half-start;
        if (span<=0) return 0;
        double weight = 0;
        for (int k=0;k<8;k++) {
            double depth = start + span*(k+.5)/8;
            double r = sqrt(sq(depth-center)+side*side)/radius;
            weight += s.profile.weight(r)*(s.shadow ? visibility(p,q,depth) : 1);
        }
        double opticalDepth = weight*span/(8*radius);
        return s.opacity*(1-exp(-.72*opticalDepth*s.beam)) / (.32+2.3*t);
    }

    private double laser(double x,double y) {
        if (s.laser <= 0) return 0;
        double nx = .17, ny = -sqrt(1-nx*nx);
        double hx = CX+nx*R, hy = CY+ny*R;
        double u = hx-X, v = hy-Y;
        double result = line(x-X,y-Y,u,v);
        if (s.bounce) {
            double k = 2*(u*nx+v*ny);
            result += .91*line(x-hx,y-hy,2*(u-k*nx),2*(v-k*ny));
        }
        if (s.transmit) {
            // Snell refraction through a glass sphere. For a chord the normal
            // angle at the exit is the same as the internal angle at entry.
            double inv = 1/sqrt(u*u+v*v);
            double cosI = -(u*nx+v*ny)*inv;
            double cosT = sqrt(1-(1-cosI*cosI)/2.25);
            double a = u*inv/1.5 + (cosI/1.5-cosT)*nx;
            double b = v*inv/1.5 + (cosI/1.5-cosT)*ny;
            double ex = hx+2*R*cosT*a, ey = hy+2*R*cosT*b;
            double ox = 1.5*a + (cosI-1.5*cosT)*(ex-CX)/R;
            double oy = 1.5*b + (cosI-1.5*cosT)*(ey-CY)/R;
            result += .26*line(x-hx,y-hy,ex-hx,ey-hy);
            result += .52*line(x-ex,y-ey,(FLOOR-ey)*ox/oy,FLOOR-ey);
        }
        return s.laser*(result + 2*sq(glow((sq(x-hx)+sq(y-hy))*1800)));
    }

    private double line(double x, double y, double u, double v) {
        double t = clamp((u*x+v*y)/(u*u+v*v),0,1);
        double d2 = sq(x-u*t)+sq(y-v*t);
        double r = .0018+.0025*s.spread;
        return 8*sq(glow(d2/(r*r))) + .44*s.halo*sq(glow(d2/(r*r*40)));
    }
}
