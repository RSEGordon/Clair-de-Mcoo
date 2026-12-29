package dev.mcoo.irisaddon.vector;

/** Project a panel's sample axes onto the water surface, independently of the game world. */
final class WaterPlaneSamples {
    private WaterPlaneSamples() {}

    @FunctionalInterface
    interface Surface {
        boolean at(int x, int z);
    }

    static boolean supported(double x, double z, double rightX, double rightZ,
                             double upX, double upZ, double width, double height, Surface surface) {
        int cx = (int)Math.floor(x), cz = (int)Math.floor(z);
        if (!surface.at(cx, cz)) return false;
        int firstX = cx, firstZ = cz;
        for (int i = 0; i < 4; ++i) {
            boolean right = i < 2;
            double sign = (i & 1) == 0 ? 1 : -1;
            double dx = sign * (right ? rightX : upX);
            double dz = sign * (right ? rightZ : upZ);
            double offset = .35 * (right ? width : height);
            int sx = (int)Math.floor(x + dx * offset), sz = (int)Math.floor(z + dz * offset);
            // A narrow panel can put every sample in one voxel. Check the adjacent
            // surface along that axis without widening the light or its shadow map.
            if (sx == cx && sz == cz) {
                if (Math.abs(dx) > Math.abs(dz) || (right && Math.abs(dx) == Math.abs(dz)))
                    sx += dx > 0 ? 1 : -1;
                else
                    sz += dz > 0 ? 1 : -1;
            }
            if ((sx == firstX && sz == firstZ) || !surface.at(sx, sz)) continue;
            if (firstX != cx || firstZ != cz) return true;
            firstX = sx;
            firstZ = sz;
        }
        return false;
    }
}
