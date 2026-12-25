package dev.mcoo.irisaddon;

import dev.mcoo.irisaddon.optics.RayMath;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;

import java.util.IdentityHashMap;
import java.util.List;

/** Trace the axis of a narrow shaft. Each branch spends the original range and power budget. */
final class LaserOptics {
    private static final double EPS = 1e-5;
    // Bound the whole tree separately from reflections along an individual path.
    private static final int MAX_SEGMENTS = 128;
    private static final float MIN_POWER = .008f;
    // Both halves share exactly the same point and tangent, including at large world coordinates.
    record Joint(Vec3 point, Vec3 inward, Vec3 tangent) {}
    static final class Shaft {
        final float radius;
        Joint start, end;
        Shaft(float radius) { this.radius = radius; }
    }
    private final IdentityHashMap<VolumetricBeam, Shaft> shafts = new IdentityHashMap<>();
    private final double[] micro = new double[4];
    private int remaining;

    void beginFrame() { shafts.clear(); }

    // A traced segment uses a conservative cylinder for rasterization, then narrows it in the shader.
    Shaft shaft(VolumetricBeam beam) { return shafts.get(beam); }

    void trace(VolumetricBeam source, ClientLevel level, GpuVoxelGrid grid,
               EntityModelShadowPass entities, List<VolumetricBeam> result) {
        remaining = MAX_SEGMENTS;
        Vector3f axis = source.axis();
        Vec3 origin = new Vec3(source.originX(), source.originY(), source.originZ());
        Vec3 dir = new Vec3(axis.x, axis.y, axis.z).normalize();
        int medium = sample(level, grid, BlockPos.containing(origin.add(dir.scale(EPS))));
        if (medium >= 20) medium = 0;
        Vector3f color = new Vector3f(source.baseR(), source.baseG(), source.baseB());
        if (medium >= 3 && medium <= 18) {
            float[] dye = BeamRefractionHelper.dyeRgb(medium);
            color.mul(dye[0], dye[1], dye[2]);
        }
        follow(source, level, grid, entities, result, origin, dir, medium, 0, 0, 1,
                color,
                source.apertureRadius(), 0);
    }

    private record Hit(double distance, int code, Vec3 normal, BlockPos cell) {}

    private static int sample(ClientLevel level, GpuVoxelGrid grid, BlockPos pos) {
        return grid.blockCodeAt(level, pos.getX(), pos.getY(), pos.getZ());
    }

    private static double next(int cell, double origin, double direction) {
        return direction == 0 ? Double.POSITIVE_INFINITY :
                (cell + (direction > 0 ? 1 : 0) - origin) / direction;
    }

    // Walk exact voxel faces, advancing tied axes together at corners.
    private Hit firstHit(ClientLevel level, GpuVoxelGrid grid, Vec3 p, Vec3 d, int medium, double limit) {
        BlockPos.MutableBlockPos cell = BlockPos.containing(p.add(d.scale(EPS))).mutable();
        Vec3 normal = d.scale(-1);
        double t = 0;
        for (int step = 0; step < 1024 && t < limit; step++) {
            int x = cell.getX(), y = cell.getY(), z = cell.getZ();
            double a = next(x, p.x, d.x), b = next(y, p.y, d.y), c = next(z, p.z, d.z);
            double end = Math.min(a, Math.min(b, c));
            int code = sample(level, grid, cell);
            if (code >= 20) {
                if (grid.intersectMicro(code, x,y,z, p.x,p.y,p.z, d.x,d.y,d.z, t, Math.min(end,limit),
                        normal.x,normal.y,normal.z, micro)) {
                    return new Hit(micro[0], 1, new Vec3(micro[1], micro[2], micro[3]), cell.immutable());
                }
                code = 0;
            }
            if (code == 1 || code != medium) return new Hit(t, code, normal, cell.immutable());
            if (end >= limit) break;
            int sx = a <= end + 1e-9 ? (d.x > 0 ? 1 : -1) : 0;
            int sy = b <= end + 1e-9 ? (d.y > 0 ? 1 : -1) : 0;
            int sz = c <= end + 1e-9 ? (d.z > 0 ? 1 : -1) : 0;
            normal = sx != 0 ? new Vec3(-sx,0,0) : sy != 0 ? new Vec3(0,-sy,0) : new Vec3(0,0,-sz);
            cell.set(x+sx, y+sy, z+sz);
            t = end;
        }
        return null;
    }

    private static double index(int code) {
        return code == 19 ? 1.333 : code >= 2 ? 1.50 : 1.0;
    }

    private void follow(VolumetricBeam src, ClientLevel level, GpuVoxelGrid grid,
                        EntityModelShadowPass entities, List<VolumetricBeam> out,
                        Vec3 p, Vec3 d, int medium, int reflections, double path, float power,
                        Vector3f rgb, float radius, float spread) {
        double range = src.range() - path;
        if (range < EPS || power < MIN_POWER || remaining <= 0) return;
        Hit hit = firstHit(level, grid, p, d, medium, range);
        double length = hit == null ? range : hit.distance;
        if (length < EPS) return;
        Vec3 end = p.add(d.scale(length));
        double travelled = path + length;
        float endRadius = (float)Math.min(2 * src.apertureRadius(), radius + spread * length);
        VolumetricBeam segment = new VolumetricBeam(p.x,p.y,p.z, new Vector3f((float)d.x,(float)d.y,(float)d.z),
                (float)length, 0, 0, rgb.x,rgb.y,rgb.z, src.brightness()*power, null, src.ignoreRootEntityId(),
                medium == 19, null, (float)path, src.range(), endRadius, 1, null, null, false, endRadius);
        if (IrisAddonConfig.beamEntityOcclusionEnabled()) {
            entities.captureEntities(level, BeamEntityOccluder.collectEntities(level, segment));
            double stop = entities.intersectEntities(p.x,p.y,p.z,d.x,d.y,d.z,length,src.ignoreRootEntityId());
            if (stop < length) {
                segment = new VolumetricBeam(p.x,p.y,p.z, segment.axis(), (float)stop, 0,0, rgb.x,rgb.y,rgb.z,
                        segment.brightness(), null, src.ignoreRootEntityId(), medium == 19, null,
                        (float)path, src.range(), endRadius, 1, null, null, false, endRadius);
                hit = null;
            }
        }
        Shaft shaft = new Shaft(radius);
        shafts.put(segment, shaft);
        out.add(segment);
        remaining--;
        if (hit == null || remaining == 0) return;
        boolean canBounce = reflections < IrisAddonConfig.laserMaxReflections();

        Vec3 n = hit.normal;
        if (hit.code == 1) {
            if (!canBounce || !IrisAddonConfig.laserReflection()) return;
            var state = level.getBlockState(hit.cell);
            var spec = BeamRefractionHelper.specularProps(state.getBlock());
            float energy = !IrisAddonConfig.pbr() || IrisAddonConfig.fallback() ? spec.reflectivity() : 0;
            Vector3f tint = new Vector3f(spec.tintR(),spec.tintG(),spec.tintB());
            var mat = LabMaterials.sample(state,end.x-hit.cell.getX(),end.y-hit.cell.getY(),end.z-hit.cell.getZ(),
                    n.x,n.y,n.z,d.x,d.y,d.z,endRadius,energy);
            // Vanilla has no roughness map. Use a small fixed blur for polished blocks.
            float roughness = .08f;
            if (mat != null) {
                energy = mat.energy();
                tint.set(mat.red(),mat.green(),mat.blue());
                n = new Vec3(mat.nx(),mat.ny(),mat.nz());
                roughness = mat.roughness();
            }
            if (energy <= 0) return;
            float slope = Math.min(.004f, spread + .012f * roughness * IrisAddonConfig.laserSpread());
            follow(src,level,grid,entities,out,end,d.subtract(n.scale(2*d.dot(n))).normalize(),medium,
                    reflections+1,travelled,power*energy,new Vector3f(rgb).mul(tint),endRadius,slope);
            return;
        }

        boolean bend = IrisAddonConfig.laserRefraction();
        double n1 = index(medium), n2 = index(hit.code);
        double cos = Math.clamp(-d.dot(n),0,1);
        double eta = n1/n2;
        double k = RayMath.transmittedCosSquared(n1, n2, cos);
        boolean tir = bend && n1 > n2 && k <= 0;
        double cosT = Math.sqrt(Math.max(0,k));
        double reflected = tir ? 1 : IrisAddonConfig.laserReflection() && n1 != n2
                ? RayMath.fresnel(n1,n2,cos,cosT) : 0;
        if (!tir && reflected < 1) {
            Vec3 transmitted = bend && n1 != n2
                    ? d.scale(eta).add(n.scale(eta*cos-cosT)).normalize() : d;
            Vector3f color = new Vector3f(rgb);
            if (hit.code >= 3 && hit.code <= 18) {
                float[] dye = BeamRefractionHelper.dyeRgb(hit.code);
                color.mul(dye[0],dye[1],dye[2]);
            }
            follow(src,level,grid,entities,out,end,transmitted,hit.code,reflections,travelled,
                    power*(float)(1-reflected),color,endRadius,spread);
        }
        // TIR retains full power. At the limit terminate it, never transmit through the surface.
        if (canBounce && reflected > 0) {
            int child = out.size();
            follow(src,level,grid,entities,out,end,d.add(n.scale(2*cos)).normalize(),medium,reflections+1,
                    travelled,power*(float)reflected,rgb,endRadius,spread);
            // Only join a real TIR pair. A split Fresnel branch must not trim the transmitted shaft.
            if (tir && out.size() > child) {
                Joint joint = new Joint(end, n, d.add(n.scale(cos)).normalize());
                shaft.end = joint;
                shafts.get(out.get(child)).start = joint;
            }
        }
    }
}
