package dev.mcoo.irisaddon.vector;

import ml.mypals.vectorthree.core.light.Light;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.phys.Vec3;

/** Find a level water surface below a downward rectangular emitter.
 * The visibility shader checks each individual ray, so banks are still dry. */
final class WaterPlane {
    private WaterPlane() {}

    static float drop(ClientLevel level, Light light) {
        Vec3 d = light.direction().normalize();
        if (level == null || !(d.y <= -.1) || !(light.areaReach() > 0)) return 0;
        Vec3 right = d.cross(new Vec3(0, 1, 0));
        right = right.lengthSqr() < 1e-6 ? new Vec3(1, 0, 0) : right.normalize();
        Vec3 up = right.cross(d).normalize();
        // Require the whole shadow atlas (including its 10% gutter) to
        // point down. A wide panel above the sea can still meet that test.
        double slope = light.radius() / light.areaReach();
        if (d.y + Math.abs(up.y) * slope * 1.1 >= -.05) return 0;
        Vec3 source = light.position();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int bottom = Math.max(level.getMinY(), (int)Math.floor(source.y + light.areaReach() * d.y));
        // Sample the face, not the viewer's fluid or the dimension's sea level.
        for (int y = Math.min(level.getMaxY(), (int)Math.floor(source.y)); y >= bottom; --y) {
            double t = (source.y - y - .5) / -d.y;
            double x = source.x + d.x * t, z = source.z + d.z * t;
            pos.set(x, y, z);
            if (!level.hasChunkAt(pos)) continue;
            var fluid = level.getFluidState(pos);
            if (!fluid.is(FluidTags.WATER)) continue;
            double depth = source.y - y - fluid.getOwnHeight();
            if (depth <= .5 + Math.abs(up.y) * light.areaHeight() * .5
                    || depth >= -d.y * light.areaReach()) return 0;
            // Confirm the actual entry cell at the fluid surface, not just the
            // mid-block probe above. For oblique lights the two can be different.
            double along = depth / -d.y;
            double lift = up.y / -d.y;
            int layer = y;
            boolean supported = WaterPlaneSamples.supported(
                    source.x + d.x * along, source.z + d.z * along, right.x, right.z,
                    up.x + d.x * lift, up.z + d.z * lift, light.areaWidth(), light.areaHeight(),
                    (sx, sz) -> {
                        pos.set(sx, layer, sz);
                        if (!level.hasChunkAt(pos)) return false;
                        var water = level.getFluidState(pos);
                        return water.is(FluidTags.WATER) && Math.abs(water.getOwnHeight() - fluid.getOwnHeight()) < .05
                                && !level.getFluidState(pos.above()).is(FluidTags.WATER);
                    });
            return supported ? (float)depth : 0;
        }
        return 0;
    }
}
