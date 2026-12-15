package dev.mcoo.irisaddon;

/** Intersection with the same packed 16-cubed occupancy palette as the GPU DDA. */
final class MicroVoxelRay {
    private static final int MAX_MICRO_STEPS = 64;

    static boolean intersect(short[] rows, int code,
                             int cellX, int cellY, int cellZ,
                             double ox, double oy, double oz,
                             double dx, double dy, double dz,
                             double tStart, double tEnd,
                             double entryNx, double entryNy, double entryNz,
                             double[] out) {
        if (rows == null || !(tEnd > tStart)) {
            return false;
        }
        double eps = Math.min(1.0e-7, (tEnd - tStart) * 0.5);
        double tt = tStart + eps;
        double lx = (ox + dx * tt - cellX) * 16.0;
        double ly = (oy + dy * tt - cellY) * 16.0;
        double lz = (oz + dz * tt - cellZ) * 16.0;
        if (lx < 0.0) lx = 0.0;
        if (ly < 0.0) ly = 0.0;
        if (lz < 0.0) lz = 0.0;
        if (lx > 16.0) lx = 16.0;
        if (ly > 16.0) ly = 16.0;
        if (lz > 16.0) lz = 16.0;
        int mx = Math.max(0, Math.min(15, (int) Math.floor(lx)));
        int my = Math.max(0, Math.min(15, (int) Math.floor(ly)));
        int mz = Math.max(0, Math.min(15, (int) Math.floor(lz)));
        int stepX = dx > 0.0 ? 1 : (dx < 0.0 ? -1 : 0);
        int stepY = dy > 0.0 ? 1 : (dy < 0.0 ? -1 : 0);
        int stepZ = dz > 0.0 ? 1 : (dz < 0.0 ? -1 : 0);
        double vx = dx * 16.0;
        double vy = dy * 16.0;
        double vz = dz * 16.0;
        double tDeltaX = Math.abs(vx) > 1.0e-12 ? Math.abs(1.0 / vx) : Double.POSITIVE_INFINITY;
        double tDeltaY = Math.abs(vy) > 1.0e-12 ? Math.abs(1.0 / vy) : Double.POSITIVE_INFINITY;
        double tDeltaZ = Math.abs(vz) > 1.0e-12 ? Math.abs(1.0 / vz) : Double.POSITIVE_INFINITY;
        double tMaxX = Math.abs(vx) > 1.0e-12
                ? (((vx > 0.0) ? (mx + 1.0) : (double) mx) - lx) / vx
                : Double.POSITIVE_INFINITY;
        double tMaxY = Math.abs(vy) > 1.0e-12
                ? (((vy > 0.0) ? (my + 1.0) : (double) my) - ly) / vy
                : Double.POSITIVE_INFINITY;
        double tMaxZ = Math.abs(vz) > 1.0e-12
                ? (((vz > 0.0) ? (mz + 1.0) : (double) mz) - lz) / vz
                : Double.POSITIVE_INFINITY;
        double tCur = tt;
        boolean first = true;
        int lastAxis = -1;
        int lastStep = 0;
        for (int step = 0; step < MAX_MICRO_STEPS; step++) {
            if (mx < 0 || mx > 15 || my < 0 || my > 15 || mz < 0 || mz > 15) {
                return false;
            }
            if (((rows[(code << 8) | (my << 4) | mz] >>> mx) & 1) != 0) {
                double hitT;
                if (first) {
                    hitT = tStart;
                } else {
                    hitT = tCur;
                }
                if (hitT <= tEnd + 1.0e-6) {
                    out[0] = hitT;
                    if (first) {
                        out[1] = entryNx;
                        out[2] = entryNy;
                        out[3] = entryNz;
                    } else {
                        double nx = 0.0;
                        double ny = 0.0;
                        double nz = 0.0;
                        if (lastAxis == 0) nx = -lastStep;
                        else if (lastAxis == 1) ny = -lastStep;
                        else if (lastAxis == 2) nz = -lastStep;
                        out[1] = nx;
                        out[2] = ny;
                        out[3] = nz;
                    }
                    return true;
                }
                return false;
            }
            // All three crossing distances are measured from tt, never from the previous hit.
            double next = Math.min(tMaxX, Math.min(tMaxY, tMaxZ));
            tCur = tt + next;
            if (!Double.isFinite(next) || tCur > tEnd + 1.0e-8) return false;
            // Step tied axes together. Touching a voxel only at an edge is not a face hit.
            double tie = next + 1.0e-10;
            double strongest = -1;
            if (tMaxX <= tie) {
                mx += stepX;
                tMaxX += tDeltaX;
                lastAxis = 0;
                lastStep = stepX;
                strongest = Math.abs(dx);
            }
            if (tMaxY <= tie) {
                my += stepY;
                tMaxY += tDeltaY;
                if (Math.abs(dy) > strongest) {
                    lastAxis = 1;
                    lastStep = stepY;
                    strongest = Math.abs(dy);
                }
            }
            if (tMaxZ <= tie) {
                mz += stepZ;
                tMaxZ += tDeltaZ;
                if (Math.abs(dz) > strongest) {
                    lastAxis = 2;
                    lastStep = stepZ;
                }
            }
            first = false;
        }
        return false;
    }
}
