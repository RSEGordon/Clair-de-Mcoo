package dev.mcoo.irisaddon;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.joml.Vector3f;

/**
 * v1.11.0 — Baked block visual model -> {@code 16×16×16} micro-voxel rasterizer.
 *
 * <p>Takes the real baked quads of a {@link BlockStateModel} (collected for every
 * {@link Direction} plus the unculled {@code null} bucket) and rasterizes each quad's two
 * triangles into a 16-pixel-per-block boolean grid. Texture alpha is honoured per micro-voxel
 * via {@link SpriteContents#isTransparent(int, int, int)}, so cutout / hollow models (fence
 * gates, trapdoors, doors, iron bars, ladders, torches, lanterns, chains, leaves, copper
 * grates) carve their exact transparent pixel holes instead of casting solid AABB shadows.</p>
 *
 * <p>After shell rasterization a 6-connected flood fill from the outside fills every enclosed
 * interior cell, turning cuboid shells (slabs, stairs, walls, posts, torch sticks) into solid
 * micro-voxel volumes while preserving every open gap and window hole.</p>
 */
public final class BlockModelVoxelizer {
    public static final int RES = 16;
    public static final int CELLS = RES * RES * RES;

    private static final Direction[] DIRECTIONS_WITH_NULL = {
            Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH,
            Direction.WEST, Direction.EAST, null
    };

    private BlockModelVoxelizer() {
    }

    /** Micro-voxel array index: x in bits 0..3, z in 4..7, y in 8..11. */
    public static int index(int x, int y, int z) {
        return (y << 8) | (z << 4) | x;
    }

    public static boolean isSolid(boolean[] grid, int x, int y, int z) {
        if (x < 0 || x >= RES || y < 0 || y >= RES || z < 0 || z >= RES) {
            return false;
        }
        return grid[index(x, y, z)];
    }

    /**
     * Voxelize a block state using its baked model, falling back to its outline / collision
     * shape when the model is unavailable or produces no geometry.
     */
    public static boolean[] voxelize(BlockState state, BlockGetter level, BlockPos pos,
                                     BlockStateModelSet modelSet) {
        boolean[] grid = new boolean[CELLS];
        if (state == null) {
            return grid;
        }
        byte[] faceMask = new byte[CELLS];
        boolean anyQuad = false;
        try {
            if (modelSet != null) {
                BlockStateModel model = modelSet.get(state);
                if (model != null) {
                    List<BlockStateModelPart> parts = new ArrayList<>();
                    model.collectParts(RandomSource.create(42L), parts);
                    for (BlockStateModelPart part : parts) {
                        if (part == null) {
                            continue;
                        }
                        for (Direction direction : DIRECTIONS_WITH_NULL) {
                            List<BakedQuad> quads = part.getQuads(direction);
                            if (quads == null || quads.isEmpty()) {
                                continue;
                            }
                            for (BakedQuad quad : quads) {
                                if (quad == null) {
                                    continue;
                                }
                                rasterizeQuad(grid, faceMask, quad);
                                anyQuad = true;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // Fall through to VoxelShape fallback.
            anyQuad = false;
        }
        if (anyQuad) {
            fillEnclosedInterior(grid, faceMask);
            stampExtendedPistonShaft(grid, state);
            if (hasAny(grid)) {
                return grid;
            }
        }
        // Fallback safety: never emit an empty grid for a block that has a visible outline.
        VoxelShape shape = null;
        try {
            if (level != null) {
                shape = state.getShape(level, pos);
            }
            if (shape == null || shape.isEmpty()) {
                if (level != null) {
                    shape = state.getCollisionShape(level, pos);
                } else {
                    shape = state.getCollisionShape(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, pos);
                }
            }
        } catch (Throwable ignored) {
            shape = null;
        }
        if (shape != null && !shape.isEmpty()) {
            boolean[] fallback = new boolean[CELLS];
            rasterizeShape(fallback, shape);
            return fallback;
        }
        return new boolean[CELLS];
    }

    /** Rasterize a VoxelShape's exact AABBs into the 16³ grid. */
    public static void rasterizeShape(boolean[] grid, VoxelShape shape) {
        if (shape == null) {
            return;
        }
        for (var box : shape.toAabbs()) {
            int x0 = clamp((int) Math.floor(box.minX * RES + 1.0e-5), 0, RES - 1);
            int y0 = clamp((int) Math.floor(box.minY * RES + 1.0e-5), 0, RES - 1);
            int z0 = clamp((int) Math.floor(box.minZ * RES + 1.0e-5), 0, RES - 1);
            int x1 = clamp((int) Math.ceil(box.maxX * RES - 1.0e-5) - 1, 0, RES - 1);
            int y1 = clamp((int) Math.ceil(box.maxY * RES - 1.0e-5) - 1, 0, RES - 1);
            int z1 = clamp((int) Math.ceil(box.maxZ * RES - 1.0e-5) - 1, 0, RES - 1);
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    for (int x = x0; x <= x1; x++) {
                        grid[index(x, y, z)] = true;
                    }
                }
            }
        }
    }

    private static boolean hasAny(boolean[] grid) {
        for (boolean b : grid) {
            if (b) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Quad -> micro-voxel shell rasterization
    // ------------------------------------------------------------------

    private static void rasterizeQuad(boolean[] grid, byte[] faceMask, BakedQuad quad) {
        Vector3f[] p = new Vector3f[4];
        double[] uvU = new double[4];
        double[] uvV = new double[4];
        for (int i = 0; i < 4; i++) {
            var position = quad.position(i);
            p[i] = new Vector3f(position.x() * RES, position.y() * RES, position.z() * RES);
            if (!finite(p[i])) {
                return;
            }
            long packed = quad.packedUV(i);
            uvU[i] = UVPair.unpackU(packed);
            uvV[i] = UVPair.unpackV(packed);
        }
        SpriteData sprite = resolveSprite(quad);
        Direction direction = quad.direction();
        byte faceBit = (byte) faceBit(direction);
        rasterizeTriangle(grid, faceMask, faceBit, p[0], p[1], p[2],
                uvU[0], uvV[0], uvU[1], uvV[1], uvU[2], uvV[2], direction, sprite);
        rasterizeTriangle(grid, faceMask, faceBit, p[0], p[2], p[3],
                uvU[0], uvV[0], uvU[2], uvV[2], uvU[3], uvV[3], direction, sprite);
    }

    private static boolean finite(Vector3f v) {
        return Float.isFinite(v.x) && Float.isFinite(v.y) && Float.isFinite(v.z);
    }

    private static void rasterizeTriangle(boolean[] grid, byte[] faceMask, byte faceBit,
                                          Vector3f p0, Vector3f p1, Vector3f p2,
                                          double u0, double v0, double u1, double v1,
                                          double u2, double v2,
                                          Direction direction, SpriteData sprite) {
        float nx = p1.y * p2.z - p1.z * p2.y - (p0.y * p2.z - p0.z * p2.y)
                + (p0.y * p1.z - p0.z * p1.y);
        float ny = p1.z * p2.x - p1.x * p2.z - (p0.z * p2.x - p0.x * p2.z)
                + (p0.z * p1.x - p0.x * p1.z);
        float nz = p1.x * p2.y - p1.y * p2.x - (p0.x * p2.y - p0.y * p2.x)
                + (p0.x * p1.y - p0.y * p1.x);
        float ax = Math.abs(nx);
        float ay = Math.abs(ny);
        float az = Math.abs(nz);
        float max = Math.max(ax, Math.max(ay, az));
        if (max < 1.0e-7f) {
            return;
        }
        int da;
        if (ax >= ay && ax >= az) {
            da = 0;
        } else if (ay >= az) {
            da = 1;
        } else {
            da = 2;
        }
        int a1;
        int a2;
        if (da == 0) {
            a1 = 1;
            a2 = 2;
        } else if (da == 1) {
            a1 = 0;
            a2 = 2;
        } else {
            a1 = 0;
            a2 = 1;
        }
        float[] c0 = {p0.x, p0.y, p0.z};
        float[] c1 = {p1.x, p1.y, p1.z};
        float[] c2 = {p2.x, p2.y, p2.z};

        boolean axisAligned = Math.abs(c0[da] - c1[da]) < 1.0e-4f
                && Math.abs(c0[da] - c2[da]) < 1.0e-4f;
        int fixedIndex = -1;
        int directionStep = directionStep(direction, da);
        if (axisAligned && directionStep != 0) {
            float c = c0[da];
            if (directionStep > 0) {
                // Outward +axis: solid side is at lower coordinate.
                fixedIndex = clamp((int) Math.ceil(c - 1.0e-4) - 1, 0, RES - 1);
            } else {
                // Outward -axis: solid side is at higher coordinate.
                fixedIndex = clamp((int) Math.floor(c + 1.0e-4), 0, RES - 1);
            }
        }

        double x0 = c0[a1];
        double y0 = c0[a2];
        double dx1 = c1[a1] - x0;
        double dy1 = c1[a2] - y0;
        double dx2 = c2[a1] - x0;
        double dy2 = c2[a2] - y0;
        double area = dx1 * dy2 - dx2 * dy1;
        if (Math.abs(area) < 1.0e-8) {
            return;
        }
        double minU = Math.min(c0[a1], Math.min(c1[a1], c2[a1]));
        double maxU = Math.max(c0[a1], Math.max(c1[a1], c2[a1]));
        double minV = Math.min(c0[a2], Math.min(c1[a2], c2[a2]));
        double maxV = Math.max(c0[a2], Math.max(c1[a2], c2[a2]));
        int i1Min = clamp((int) Math.floor(minU), 0, RES - 1);
        int i1Max = clamp((int) Math.floor(maxU), 0, RES - 1);
        int i2Min = clamp((int) Math.floor(minV), 0, RES - 1);
        int i2Max = clamp((int) Math.floor(maxV), 0, RES - 1);

        for (int i2 = i2Min; i2 <= i2Max; i2++) {
            double py = i2 + 0.5;
            double ry = py - y0;
            for (int i1 = i1Min; i1 <= i1Max; i1++) {
                double px = i1 + 0.5;
                double rx = px - x0;
                double w1 = (rx * dy2 - dx2 * ry) / area;
                double w2 = (dx1 * ry - rx * dy1) / area;
                double w0 = 1.0 - w1 - w2;
                if (w0 < -1.0e-6 || w1 < -1.0e-6 || w2 < -1.0e-6) {
                    continue;
                }
                if (sprite != null && sprite.isTransparent(
                        u0 * w0 + u1 * w1 + u2 * w2,
                        v0 * w0 + v1 * w1 + v2 * w2)) {
                    continue;
                }
                int along;
                if (fixedIndex >= 0) {
                    along = fixedIndex;
                } else {
                    double plane = c0[da] * w0 + c1[da] * w1 + c2[da] * w2;
                    along = clamp((int) Math.floor(plane), 0, RES - 1);
                }
                setCell(grid, faceMask, fixedIndex >= 0 ? faceBit : (byte) 0,
                        da, a1, a2, i1, i2, along);
            }
        }
    }

    private static void setCell(boolean[] grid, byte[] faceMask, byte faceBit,
                                int da, int a1, int a2, int i1, int i2, int iAlong) {
        int x;
        int y;
        int z;
        if (da == 0) {
            x = iAlong;
            y = i1;
            z = i2;
        } else if (da == 1) {
            x = i1;
            y = iAlong;
            z = i2;
        } else {
            x = i1;
            y = i2;
            z = iAlong;
        }
        int idx = index(x, y, z);
        grid[idx] = true;
        if (faceBit != 0) {
            faceMask[idx] |= faceBit;
        }
    }

    /** Outward face direction encoded as one of 6 bits: -X,+X,-Y,+Y,-Z,+Z. */
    private static int faceBit(Direction direction) {
        if (direction == null) {
            return 0;
        }
        if (direction.getStepX() != 0) {
            return direction.getStepX() < 0 ? 1 : 2;
        }
        if (direction.getStepY() != 0) {
            return direction.getStepY() < 0 ? 4 : 8;
        }
        if (direction.getStepZ() != 0) {
            return direction.getStepZ() < 0 ? 16 : 32;
        }
        return 0;
    }

    // ------------------------------------------------------------------
    // Texture alpha test
    // ------------------------------------------------------------------

    private static SpriteData resolveSprite(BakedQuad quad) {
        try {
            var info = quad.materialInfo();
            if (info == null) {
                return null;
            }
            TextureAtlasSprite sprite = info.sprite();
            if (sprite == null) {
                return null;
            }
            SpriteContents contents = sprite.contents();
            if (contents == null) {
                return null;
            }
            boolean alphaTest;
            try {
                alphaTest = contents.transparency() != null && contents.transparency().hasTransparent();
            } catch (Throwable ignored) {
                alphaTest = true;
            }
            if (!alphaTest) {
                return null;
            }
            double du = sprite.getU1() - sprite.getU0();
            double dv = sprite.getV1() - sprite.getV0();
            if (Math.abs(du) < 1.0e-7 || Math.abs(dv) < 1.0e-7) {
                return null;
            }
            return new SpriteData(contents, sprite.getU0(), sprite.getV0(), du, dv,
                    Math.max(1, contents.width()), Math.max(1, contents.height()));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class SpriteData {
        private final SpriteContents contents;
        private final double u0;
        private final double v0;
        private final double du;
        private final double dv;
        private final int width;
        private final int height;

        private SpriteData(SpriteContents contents, double u0, double v0, double du, double dv,
                           int width, int height) {
            this.contents = contents;
            this.u0 = u0;
            this.v0 = v0;
            this.du = du;
            this.dv = dv;
            this.width = width;
            this.height = height;
        }

        private boolean isTransparent(double u, double v) {
            double localU = (u - u0) / du;
            double localV = (v - v0) / dv;
            int px = clamp((int) Math.floor(localU * width), 0, width - 1);
            int py = clamp((int) Math.floor(localV * height), 0, height - 1);
            try {
                return contents.isTransparent(0, px, py);
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    /**
     * Minecraft's extended {@code piston_head} model pokes its 4×4 shaft 4 pixels (-4..0)
     * back into the adjacent {@code piston[extended=true]} base block (pixels 12..15 along
     * FACING). Stamp that exact 4×4×4 shaft into the extended base so the piston rod never
     * disconnects by 4 pixels!
     */
    private static void stampExtendedPistonShaft(boolean[] grid, BlockState state) {
        if (!(state.getBlock() instanceof PistonBaseBlock)) {
            return;
        }
        try {
            if (!state.hasProperty(PistonBaseBlock.EXTENDED)
                    || !state.getValue(PistonBaseBlock.EXTENDED)
                    || !state.hasProperty(PistonBaseBlock.FACING)) {
                return;
            }
            Direction facing = state.getValue(PistonBaseBlock.FACING);
            int x0 = 6;
            int x1 = 9;
            int y0 = 6;
            int y1 = 9;
            int z0 = 6;
            int z1 = 9;
            switch (facing) {
                case EAST -> { x0 = 12; x1 = 15; }
                case WEST -> { x0 = 0; x1 = 3; }
                case UP -> { y0 = 12; y1 = 15; }
                case DOWN -> { y0 = 0; y1 = 3; }
                case SOUTH -> { z0 = 12; z1 = 15; }
                case NORTH -> { z0 = 0; z1 = 3; }
            }
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    for (int x = x0; x <= x1; x++) {
                        grid[index(x, y, z)] = true;
                    }
                }
            }
        } catch (Throwable ignored) {
            // Defensive: ignore unexpected custom piston properties.
        }
    }

    // ------------------------------------------------------------------
    // Interior fill: require enclosure along AT LEAST 2 independent axes (X/Y/Z).
    // Real 3D cuboids (slabs, stairs, walls, posts, piston bases) are enclosed on
    // all 3 axes, while open walkways (open fence gates) and window cutouts
    // (oak trapdoors / oak doors) are only bracketed along 1 axis -> stay 100% open!
    // ------------------------------------------------------------------

    private static void fillEnclosedInterior(boolean[] grid, byte[] faceMask) {
        byte[] enclosedCount = new byte[CELLS];
        // Axis 0 (X), 1 (Y), 2 (Z).
        for (int axis = 0; axis < 3; axis++) {
            int negBit = 1 << (axis * 2);
            int posBit = 1 << (axis * 2 + 1);
            for (int u = 0; u < RES; u++) {
                for (int v = 0; v < RES; v++) {
                    int start = -1;
                    for (int i = 0; i < RES; i++) {
                        int idx = lineIndex(axis, u, v, i);
                        byte mask = faceMask[idx];
                        if ((mask & negBit) != 0 && start < 0) {
                            start = i;
                        }
                        if ((mask & posBit) != 0 && start >= 0) {
                            for (int k = start + 1; k < i; k++) {
                                enclosedCount[lineIndex(axis, u, v, k)]++;
                            }
                            start = -1;
                        }
                    }
                }
            }
        }
        for (int idx = 0; idx < CELLS; idx++) {
            if (!grid[idx] && enclosedCount[idx] >= 2) {
                grid[idx] = true;
            }
        }
    }

    private static int lineIndex(int axis, int u, int v, int i) {
        if (axis == 0) {
            return index(i, u, v);
        }
        if (axis == 1) {
            return index(u, i, v);
        }
        return index(u, v, i);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int directionStep(Direction direction, int axis) {
        if (direction == null) {
            return 0;
        }
        if (axis == 0) {
            return direction.getStepX();
        }
        if (axis == 1) {
            return direction.getStepY();
        }
        return direction.getStepZ();
    }
}
