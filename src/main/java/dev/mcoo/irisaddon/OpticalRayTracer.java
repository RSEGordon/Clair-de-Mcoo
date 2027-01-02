package dev.mcoo.irisaddon;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Interaction;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.PlayerModelPart;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;

import static dev.mcoo.irisaddon.DynamicOpticalRayPass.MAX_BOUNCES;
import static dev.mcoo.irisaddon.optics.RayMath.*;

/** CPU-side secondary rays, cache and packed geometry. Buffers are reused by the GPU pass. */
final class OpticalRayTracer {
    static final int MAX_SEGMENTS = 16384;
    static final int MAX_SPLATS = 8192;
    private static final int MAX_SEGMENTS_PER_RAY = 48;
    private static final int MAX_TRACE_STEPS = 160;
    static final int SEG_STRIDE = 16;
    static final int SPLAT_STRIDE = 8;

    private static final double GOLDEN_ANGLE = 2.399963229728653;
    // Every Vogel tier uses the same angular sequence (up to 256 x 4 rays).
    private static final double[] DISK_X = new double[1024];
    private static final double[] DISK_Y = new double[1024];
    private static final double IOR_AIR = 1.0;
    private static final double IOR_WATER = 1.333;
    private static final double IOR_GLASS = 1.50;
    private static final float SPECTRAL_STRATIFIED_ENERGY = 1.65f;
    /** Gaussian-to-continuum normalisation for the Vogel partition-of-unity kernel. */
    private static final float KERNEL_NORM = 2.7284f;
    /** Same for the surface splat Gaussian kernel exp(-2.5 r²). */
    private static final float SPLAT_NORM = 2.209f;
    private static final float[][] GLASS_DYES = new float[16][3];

    static {
        for (int i = 0; i < DISK_X.length; i++) {
            DISK_X[i] = Math.cos(i * GOLDEN_ANGLE);
            DISK_Y[i] = Math.sin(i * GOLDEN_ANGLE);
        }
        for (int i = 0; i < 16; i++) {
            float[] c = BeamRefractionHelper.dyeRgb(i + 3);
            GLASS_DYES[i][0] = c[0];
            GLASS_DYES[i][1] = c[1];
            GLASS_DYES[i][2] = c[2];
        }
    }

    // ------------------------------------------------------------------
    // CPU trace buffers
    // ------------------------------------------------------------------

    final float[] segments = new float[MAX_SEGMENTS * SEG_STRIDE];
    int segmentCount;
    int contributingLights;
    final float[] splats = new float[MAX_SPLATS * SPLAT_STRIDE];
    int splatCount;
    private int extraRaysRemaining;
    private double eyeX;
    private double eyeY;
    private double eyeZ;
    private final TraceContext ctx = new TraceContext();
    private final double[] microOut = new double[4];

    // Stationary per-beam ray-trace cache (v1.12.4)
    private static final int MAX_CACHED_BEAMS = 64;
    private static final int CACHE_REFRESH_INTERVAL = 40;
    private static final int CACHE_EVICT_AGE = 60;
    private final Map<Long, CachedBeamTrace> beamCache = new java.util.LinkedHashMap<>(64, .75f, true);
    private ClientLevel cachedLevel;
    private int frameCounter;
    int debugWaterSplats;

    public void beginFrame(int lightCount) {
        contributingLights = 0;
        segmentCount = 0;
        splatCount = 0;
        extraRaysRemaining = OpticalRaySampling.extraBudget(IrisAddonConfig.beamOpticalRays(), lightCount);
        debugWaterSplats = 0;
        frameCounter++;
        if ((frameCounter & 31) == 0 && !beamCache.isEmpty()) {
            Iterator<Map.Entry<Long, CachedBeamTrace>> it = beamCache.entrySet().iterator();
            while (it.hasNext()) {
                if (frameCounter - it.next().getValue().lastUsedFrame > CACHE_EVICT_AGE) {
                    it.remove();
                }
            }
        }
    }

    private static final class CachedBeamTrace {
        AABB dependencies;
        long voxelGen;
        long entityHash;
        int lastTracedFrame;
        int lastUsedFrame;
        boolean crossed;
        int segCount;
        int splatCount;
        Vec3 origin;
        float[] relativeSegments;
        float[] relativeSplats;
    }

    // Even sub-milliblock moves and slow pans can cross a prism edge. The
    // geometry probe is independent of animated colour and positive intensity.
    private static long geometryKey(VolumetricBeam beam) {
        long h = 0xCBF29CE484222325L;
        h = mixHash(h, Double.doubleToLongBits(beam.originX()));
        h = mixHash(h, Double.doubleToLongBits(beam.originY()));
        h = mixHash(h, Double.doubleToLongBits(beam.originZ()));
        Vector3f ax = beam.axis();
        h = mixHash(h, Float.floatToIntBits(ax.x));
        h = mixHash(h, Float.floatToIntBits(ax.y));
        h = mixHash(h, Float.floatToIntBits(ax.z));
        h = mixHash(h, Float.floatToIntBits(beam.range()));
        h = mixHash(h, Float.floatToIntBits(beam.angleDeg()));
        h = mixHash(h, Float.floatToIntBits(beam.startOffset()));
        h = mixHash(h, Float.floatToIntBits(beam.aspectY()));
        if (beam.sideHint() != null) {
            h = mixHash(h, Float.floatToIntBits(beam.sideHint().x));
            h = mixHash(h, Float.floatToIntBits(beam.sideHint().y));
            h = mixHash(h, Float.floatToIntBits(beam.sideHint().z));
        }
        return mixHash(h, LabMaterials.key());
    }

    private static long computeBeamKey(VolumetricBeam beam, int rayCount, float edgeSharpness,
                                       boolean surfaceLightEnabled, BeamBrightness levels) {
        long h = geometryKey(beam);
        h = mixHash(h, Float.floatToIntBits(beam.baseR()));
        h = mixHash(h, Float.floatToIntBits(beam.baseG()));
        h = mixHash(h, Float.floatToIntBits(beam.baseB()));
        h = mixHash(h, Float.floatToIntBits(beam.brightness()));
        h = mixHash(h, Float.floatToIntBits(levels.beam()));
        h = mixHash(h, rayCount);
        h = mixHash(h, Float.floatToIntBits(edgeSharpness));
        h = mixHash(h, surfaceLightEnabled ? 1L : 0L);
        h = mixHash(h, Float.floatToIntBits(beam.totalRange()));
        h = mixHash(h, Float.floatToIntBits(beam.normOverride()));
        h = mixHash(h, Float.floatToIntBits(levels.surface()));
        h = mixHash(h, IrisAddonConfig.beamEntityOcclusionEnabled() ? 1 : 0);
        h = mixHash(h, beam.ignoreRootEntityId());
        return h;
    }

    private static long mixHash(long h, long v) {
        return (h ^ v) * 0x100000001B3L;
    }

    private static final PlayerModelPart[] PLAYER_LAYERS = PlayerModelPart.values();

    private static long computeEntityPoseHash(List<Entity> list) {
        if (list.isEmpty()) {
            return 0L;
        }
        long h = 0x9E3779B97F4A7C15L;
        for (Entity e : list) {
            h = mixHash(h, e.getId());
            h = mixHash(h, Math.round(e.getX() * 100.0));
            h = mixHash(h, Math.round(e.getY() * 100.0));
            h = mixHash(h, Math.round(e.getZ() * 100.0));
            h = mixHash(h, Math.round(e.getYRot() * 10.0f));
            h = mixHash(h, Math.round(e.getXRot() * 10.0f));
            if (e instanceof net.minecraft.client.player.AbstractClientPlayer player) {
                int layers = 0;
                for (var layer : PLAYER_LAYERS) if (player.isModelPartShown(layer)) layers |= layer.getMask();
                h = mixHash(h, layers);
                h = mixHash(h, player.getSkin().body().texturePath().hashCode());
            }
            if (e instanceof LivingEntity living) {
                h = mixHash(h, Math.round(living.yBodyRot * 10.0f));
                h = mixHash(h, Math.round(living.walkAnimation.position() * 100.0f));
                h = mixHash(h, Math.round(living.attackAnim * 100.0f));
            }
        }
        return h;
    }

    private void replayCached(CachedBeamTrace cached) {
        // Subtract world positions in double precision before rebasing the local geometry.
        float dx = (float) (cached.origin.x - eyeX);
        float dy = (float) (cached.origin.y - eyeY);
        float dz = (float) (cached.origin.z - eyeZ);
        int copySegs = Math.min(cached.segCount, MAX_SEGMENTS - segmentCount);
        int copySplats = Math.min(cached.splatCount, MAX_SPLATS - splatCount);
        int firstSeg = segmentCount * SEG_STRIDE;
        int firstSplat = splatCount * SPLAT_STRIDE;
        System.arraycopy(cached.relativeSegments, 0, segments, firstSeg, copySegs * SEG_STRIDE);
        System.arraycopy(cached.relativeSplats, 0, splats, firstSplat, copySplats * SPLAT_STRIDE);
        segmentCount += copySegs;
        splatCount += copySplats;
        if (dx == 0 && dy == 0 && dz == 0) return;
        for (int dst = firstSeg; dst < segmentCount * SEG_STRIDE; dst += SEG_STRIDE) {
            segments[dst] += dx;
            segments[dst + 1] += dy;
            segments[dst + 2] += dz;
            segments[dst + 4] += dx;
            segments[dst + 5] += dy;
            segments[dst + 6] += dz;
        }
        for (int dst = firstSplat; dst < splatCount * SPLAT_STRIDE; dst += SPLAT_STRIDE) {
            splats[dst] += dx;
            splats[dst + 1] += dy;
            splats[dst + 2] += dz;
        }
    }

    boolean segmentBudgetFull() {
        return segmentCount >= MAX_SEGMENTS;
    }

    private boolean crossedBoundary;

    boolean traceEditor(EditorOptics.Emitter light, ClientLevel level, GpuVoxelGrid grid,
                        EntityModelShadowPass shadows, Vec3 eye) {
        int before = segmentCount, marks = splatCount;
        crossedBoundary = false;
        try {
            traceBeam(light.beam(), level, grid, shadows, eye, light);
            // Never replace transmission with a truncated sample set.
            if (segmentCount >= MAX_SEGMENTS || splatCount >= MAX_SPLATS) {
                segmentCount = before;
                splatCount = marks;
                return false;
            }
            if (segmentCount > before) contributingLights++;
            return crossedBoundary && (segmentCount > before || splatCount > marks);
        } catch (RuntimeException error) {
            segmentCount = before;
            splatCount = marks;
            throw error;
        } finally {
            ctx.editor = null;
        }
    }

    void traceSecondary(VolumetricBeam beam, ClientLevel level, GpuVoxelGrid grid,
                        EntityModelShadowPass shadows, Vec3 eye) {
        if (!needsDynamicOptics(beam, level, grid)) return;
        int segmentsBefore = segmentCount, splatsBefore = splatCount;
        try {
            traceBeam(beam, level, grid, shadows, eye);
            if (segmentCount > segmentsBefore) contributingLights++;
        } catch (RuntimeException failure) {
            segmentCount = segmentsBefore;
            splatCount = splatsBefore;
            throw failure;
        }
    }

    public boolean hasGeometry() {
        return segmentCount > 0 || splatCount > 0;
    }

    public int segmentCount() {
        return segmentCount;
    }

    public int splatCount() {
        return splatCount;
    }

    /**
     * Quick 13-ray probe (center + 4 inner + 8 outer) across the cone aperture. Returns
     * {@code true} only if at least one probe ray hits water, glass, or a vanilla specular
     * block (metallic / quartz / smooth-polished, including slabs and stairs). Normal lights
     * and aircraft beams in open air take the 100% unchanged fast GPU cone path.
     */
    private record Probe(long generation, int frame, boolean result, AABB bounds) {}
    private final java.util.LinkedHashMap<Long,Probe> probes = new java.util.LinkedHashMap<>(128,.75f,true);
    long probeHits, probeMisses, traceHits, traceMisses;

    public boolean needsDynamicOptics(VolumetricBeam beam, ClientLevel level, GpuVoxelGrid grid) {
        if (level != cachedLevel) {
            probes.clear();
            beamCache.clear();
            cachedLevel = level;
        }
        if (grid == null || !grid.isReady()) return probeOptics(beam,level,grid);
        if (beam == null || !(beam.brightness() > 0) || !Float.isFinite(beam.brightness())) return false;
        long key = geometryKey(beam);
        Probe old = probes.get(key);
        if (old != null && frameCounter - old.frame() < 32 + OpticalRaySampling.refreshPhase(key)
                && grid.unchanged(old.generation(),old.bounds())) {
            probeHits++;
            return old.result();
        }
        probeMisses++;
        boolean result = probeOptics(beam,level,grid);
        if (old == null && probes.size() >= 128) probes.pollFirstEntry();
        probes.put(key,new Probe(grid.modificationGeneration(),frameCounter,result,
                BeamEntityOccluder.coneBounds(beam).inflate(2)));
        return result;
    }

    private static boolean probeOptics(VolumetricBeam beam, ClientLevel level,
                                             GpuVoxelGrid voxelGrid) {
        if (beam == null || level == null || !(IrisAddonConfig.beamRefractionEnabled() || IrisAddonConfig.reflection())) {
            return false;
        }
        float brightness = beam.brightness();
        if (!(brightness > 0.0f) || !Float.isFinite(brightness)) {
            return false;
        }
        Vector3f axis = new Vector3f(beam.axis()).normalize();
        Vector3f[] basis = beam.basis();
        Vector3f side = basis[0];
        Vector3f side2 = basis[1];
        float tanHalf = beam.tanHalf();
        if (!(tanHalf > 0.0f) || !Float.isFinite(tanHalf)) {
            return false;
        }
        double mouthR = Math.max(0.0, -beam.startOffset()) * tanHalf;
        double[] out = new double[4];
        // 13 probe rays: center + 4 inner (r=0.5) + 8 outer (r=0.90).
        for (int i = 0; i < 13; i++) {
            double ux;
            double uy;
            if (i == 0) {
                ux = 0.0;
                uy = 0.0;
            } else if (i <= 4) {
                double angle = Math.PI * 2.0 * (i - 1) / 4.0;
                ux = 0.5 * Math.cos(angle);
                uy = 0.5 * Math.sin(angle);
            } else {
                double angle = Math.PI * 2.0 * (i - 5) / 8.0;
                ux = 0.90 * Math.cos(angle);
                uy = 0.90 * Math.sin(angle);
            }
            double ox = beam.originX() + mouthR * (ux * side.x + uy * side2.x);
            double oy = beam.originY() + mouthR * (ux * side.y + uy * side2.y);
            double oz = beam.originZ() + mouthR * (ux * side.z + uy * side2.z);
            double dx = axis.x + tanHalf * (ux * side.x + uy * side2.x);
            double dy = axis.y + tanHalf * (ux * side.y + uy * side2.y);
            double dz = axis.z + tanHalf * (ux * side.z + uy * side2.z);
            double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (!(len > 1.0e-9)) {
                continue;
            }
            dx /= len;
            dy /= len;
            dz /= len;
            double axisDot = Math.max(1.0e-4, dx * axis.x + dy * axis.y + dz * axis.z);
            double maxDist = beam.range() / axisDot;
            if (probeRay(level, voxelGrid, ox, oy, oz, dx, dy, dz, maxDist, out)) {
                return true;
            }
        }
        // Robust conservative fallback for small 1x1 specular blocks / slabs / stairs
        // that can slip between the 13 probe rays: scan non-air chunk sections inside
        // the real cone volume (pure-air sections are skipped in O(1)).
        return scanConeForOpticalBlocks(beam, level);
    }

    private static boolean scanConeForOpticalBlocks(VolumetricBeam beam, ClientLevel level) {
        AABB bounds;
        try {
            bounds = BeamEntityOccluder.coneBounds(beam);
        } catch (Throwable ignored) {
            return false;
        }
        Vector3f axis = new Vector3f(beam.axis()).normalize();
        float tanHalf = beam.tanHalf();
        float aspect = Math.max(1.0f, beam.aspectY());
        double originX = beam.originX();
        double originY = beam.originY();
        double originZ = beam.originZ();
        double startOffset = beam.startOffset();
        double range = beam.range();
        int minSX = floorInt(bounds.minX) >> 4;
        int maxSX = floorInt(bounds.maxX) >> 4;
        int minSY = floorInt(bounds.minY) >> 4;
        int maxSY = floorInt(bounds.maxY) >> 4;
        int minSZ = floorInt(bounds.minZ) >> 4;
        int maxSZ = floorInt(bounds.maxZ) >> 4;
        int sectionBudget = 96;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int sx = minSX; sx <= maxSX && sectionBudget > 0; sx++) {
            for (int sz = minSZ; sz <= maxSZ && sectionBudget > 0; sz++) {
                LevelChunk chunk;
                try {
                    chunk = level.getChunk(sx, sz);
                } catch (Throwable ignored) {
                    continue;
                }
                if (chunk == null) {
                    continue;
                }
                for (int sy = minSY; sy <= maxSY && sectionBudget > 0; sy++) {
                    int index = level.getSectionIndexFromSectionY(sy);
                    LevelChunkSection[] sections = chunk.getSections();
                    if (index < 0 || index >= sections.length) {
                        continue;
                    }
                    LevelChunkSection section = sections[index];
                    if (section == null || section.hasOnlyAir()) {
                        continue;
                    }
                    // Coarse cone-vs-section cull (section half diagonal ~13.9).
                    double scx = sx * 16.0 + 8.0 - originX;
                    double scy = sy * 16.0 + 8.0 - originY;
                    double scz = sz * 16.0 + 8.0 - originZ;
                    double sax = scx * axis.x + scy * axis.y + scz * axis.z;
                    if (sax < -16.0 || sax > range + 16.0) {
                        continue;
                    }
                    double lx = scx - axis.x * sax;
                    double ly = scy - axis.y * sax;
                    double lz = scz - axis.z * sax;
                    double lat = Math.sqrt(lx * lx + ly * ly + lz * lz);
                    double allowed = tanHalf * Math.max(0.0, sax - startOffset) * aspect;
                    if (lat > allowed + 15.0) {
                        continue;
                    }
                    sectionBudget--;
                    PalettedContainer<BlockState> states = section.getStates();
                    boolean refract = IrisAddonConfig.beamRefractionEnabled();
                    if (!states.maybeHas(state -> !state.isAir() && (reflective(state) ||
                            (refract && (state.getFluidState().is(FluidTags.WATER)
                            || BeamRefractionHelper.glassCode(state.getBlock()) != 0))))) continue;
                    int baseX = sx << 4;
                    int baseY = sy << 4;
                    int baseZ = sz << 4;
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            for (int x = 0; x < 16; x++) {
                                BlockState state = states.get(x, y, z);
                                if (state.isAir()) {
                                    continue;
                                }
                                if (reflective(state) || (refract && (state.getFluidState().is(FluidTags.WATER)
                                        || BeamRefractionHelper.glassCode(state.getBlock()) != 0))) {
                                    double cx = baseX + x + 0.5 - originX;
                                    double cy = baseY + y + 0.5 - originY;
                                    double cz = baseZ + z + 0.5 - originZ;
                                    double axial = cx * axis.x + cy * axis.y + cz * axis.z;
                                    if (axial < -1.5 || axial > range + 1.5) {
                                        continue;
                                    }
                                    double px = cx - axis.x * axial;
                                    double py = cy - axis.y * axial;
                                    double pz = cz - axis.z * axial;
                                    double radius = tanHalf * Math.max(0.0, axial - startOffset)
                                            * aspect + 1.2;
                                    if (px * px + py * py + pz * pz <= radius * radius) {
                                        return true;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return false;
    }

    private static boolean probeRay(ClientLevel level, GpuVoxelGrid voxelGrid,
                                    double ox, double oy, double oz,
                                    double dx, double dy, double dz,
                                    double maxDist, double[] microOut) {
        if (!(maxDist > 1.0e-4)) {
            return false;
        }
        int cellX = floorInt(ox + dx * 1.0e-6);
        int cellY = floorInt(oy + dy * 1.0e-6);
        int cellZ = floorInt(oz + dz * 1.0e-6);
        int code = blockCode(level, voxelGrid, cellX, cellY, cellZ);
        if (code == 19 || (code >= 2 && code <= 18)) {
            return true;
        }
        if (code == 1) {
            return reflective(level.getBlockState(new BlockPos(cellX, cellY, cellZ)));
        }
        int stepX = dx > 0.0 ? 1 : (dx < 0.0 ? -1 : 0);
        int stepY = dy > 0.0 ? 1 : (dy < 0.0 ? -1 : 0);
        int stepZ = dz > 0.0 ? 1 : (dz < 0.0 ? -1 : 0);
        double tDeltaX = dx != 0.0 ? Math.abs(1.0 / dx) : Double.POSITIVE_INFINITY;
        double tDeltaY = dy != 0.0 ? Math.abs(1.0 / dy) : Double.POSITIVE_INFINITY;
        double tDeltaZ = dz != 0.0 ? Math.abs(1.0 / dz) : Double.POSITIVE_INFINITY;
        double tMaxX = dx != 0.0
                ? ((dx > 0.0 ? cellX + 1.0 : (double) cellX) - ox) / dx
                : Double.POSITIVE_INFINITY;
        double tMaxY = dy != 0.0
                ? ((dy > 0.0 ? cellY + 1.0 : (double) cellY) - oy) / dy
                : Double.POSITIVE_INFINITY;
        double tMaxZ = dz != 0.0
                ? ((dz > 0.0 ? cellZ + 1.0 : (double) cellZ) - oz) / dz
                : Double.POSITIVE_INFINITY;
        double cellEnterT = 0.0;
        double entryNx = -dx;
        double entryNy = -dy;
        double entryNz = -dz;
        for (int step = 0; step < MAX_TRACE_STEPS; step++) {
            double tExitCell = Math.min(tMaxX, Math.min(tMaxY, tMaxZ));
            double limit = Math.min(tExitCell, maxDist);
            if (code >= 20) {
                if (voxelGrid != null && voxelGrid.intersectMicro(code, cellX, cellY, cellZ,
                        ox, oy, oz, dx, dy, dz, cellEnterT, limit,
                        entryNx, entryNy, entryNz, microOut)) {
                    return reflective(level.getBlockState(new BlockPos(cellX, cellY, cellZ)));
                }
            }
            if (tExitCell >= maxDist) {
                return false;
            }
            int axis;
            int stepSign;
            if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
                axis = 0;
                cellX += stepX;
                tMaxX += tDeltaX;
                stepSign = stepX;
            } else if (tMaxY <= tMaxZ) {
                axis = 1;
                cellY += stepY;
                tMaxY += tDeltaY;
                stepSign = stepY;
            } else {
                axis = 2;
                cellZ += stepZ;
                tMaxZ += tDeltaZ;
                stepSign = stepZ;
            }
            double hx = axis == 0 ? -stepSign : 0.0;
            double hy = axis == 1 ? -stepSign : 0.0;
            double hz = axis == 2 ? -stepSign : 0.0;
            double nextT = tExitCell;
            code = blockCode(level, voxelGrid, cellX, cellY, cellZ);
            if (code == 19) {
                return true;
            }
            if (code >= 2 && code <= 18) {
                return true;
            }
            if (code == 1) {
                return reflective(level.getBlockState(new BlockPos(cellX, cellY, cellZ)));
            }
            if (code >= 20) {
                cellEnterT = nextT;
                entryNx = hx;
                entryNy = hy;
                entryNz = hz;
            }
        }
        return false;
    }

    /**
     * Trace one beam's Vogel-spiral ray bundle, appending volumetric capsules and terminal
     * surface spotlight splats for this frame.
     */
    public void traceBeam(VolumetricBeam beam, ClientLevel level, GpuVoxelGrid voxelGrid,
                          EntityModelShadowPass entityShadowPass, Vec3 eye) {
        traceBeam(beam, level, voxelGrid, entityShadowPass, eye, null);
    }

    private void traceBeam(VolumetricBeam beam, ClientLevel level, GpuVoxelGrid voxelGrid,
                           EntityModelShadowPass entityShadowPass, Vec3 eye, EditorOptics.Emitter editor) {
        if (beam == null || level == null || eye == null || voxelGrid == null) {
            return;
        }
        float brightness = beam.brightness();
        if (!(brightness > 0.0f) || !Float.isFinite(brightness)) {
            return;
        }
        eyeX = eye.x;
        eyeY = eye.y;
        eyeZ = eye.z;

        if (level != cachedLevel) {
            probes.clear();
            beamCache.clear();
            cachedLevel = level;
        }
        int baseRays = editor == null ? IrisAddonConfig.beamOpticalRays() : editor.rays();
        // Reserve before looking up the trace so cache hits and refreshes get identical
        // layouts. Leave headroom for later lights and long reflection chains.
        int available = Math.min(extraRaysRemaining,
                Math.min((MAX_SEGMENTS - segmentCount) / 8, (MAX_SPLATS - splatCount) / 4));
        int rayCount = editor != null ? baseRays : OpticalRaySampling.count(baseRays, beam.range(), beam.startOffset(),
                beam.tanHalf(), available);
        extraRaysRemaining -= rayCount - baseRays;
        float edgeSharpCfg = editor != null && editor.kind() == EditorOptics.Kind.SPOT ? editor.edge() : Math.max(0.30f, Math.min(0.92f, IrisAddonConfig.beamEdgeSharpness()));
        boolean surfEnabledCfg = IrisAddonConfig.beamSurfaceLightEnabled();
        long voxelGen = voxelGrid.modificationGeneration();
        AABB entityBounds = editor == null ? BeamEntityOccluder.coneBounds(beam).inflate(8.0)
                : new AABB(beam.originX(), beam.originY(), beam.originZ(), beam.originX(), beam.originY(),
                        beam.originZ()).inflate(Math.min(160, beam.range() * (1 + beam.tanHalf()))
                        + Math.hypot(editor.width(), editor.height()) * 0.5);
        Vec3 origin = new Vec3(beam.originX(), beam.originY(), beam.originZ());
        float tick = BeamEntityOccluder.currentPartialTick();
        List<Entity> occluders = IrisAddonConfig.beamEntityOcclusionEnabled()
                ? level.getEntities((Entity)null, entityBounds, e ->
                    BeamEntityOccluder.isBeamOccluder(e,origin,beam.ignoreRootEntityId(),tick))
                : List.of();
        long entityHash = computeEntityPoseHash(occluders);
        BeamBrightness levels = editor == null ? BeamBrightness.current() : editor.brightness();
        long beamKey = mixHash(computeBeamKey(beam, baseRays, edgeSharpCfg, surfEnabledCfg, levels), rayCount);
        beamKey = mixHash(beamKey, Float.floatToIntBits(IrisAddonConfig.beamSoftness()));
        beamKey = mixHash(beamKey, Float.floatToIntBits(IrisAddonConfig.beamFocus()));
        beamKey = mixHash(beamKey, Float.floatToIntBits(beam.apertureRadius()));
        if (editor != null) {
            beamKey = mixHash(beamKey, 0x56335350L + editor.kind().ordinal());
            beamKey = mixHash(beamKey, Float.floatToIntBits(editor.width()));
            beamKey = mixHash(beamKey, Float.floatToIntBits(editor.waterDrop()));
            beamKey = mixHash(beamKey, Float.floatToIntBits(editor.height()));
            beamKey = mixHash(beamKey, Float.floatToIntBits(editor.reflection()));
            beamKey = mixHash(beamKey, Float.floatToIntBits(editor.volume()));
            beamKey = mixHash(beamKey, Float.floatToIntBits(editor.diffuse()));
            beamKey = mixHash(beamKey, editor.bounces()*4L + (editor.dispersion() ? 2 : 0) + (editor.refract() ? 1 : 0));
        }
        CachedBeamTrace cached = beamCache.get(beamKey);
        if (cached != null
                && voxelGrid.unchanged(cached.voxelGen, cached.dependencies)
                && cached.entityHash == entityHash
                && (frameCounter - cached.lastTracedFrame) < CACHE_REFRESH_INTERVAL - (OpticalRaySampling.refreshPhase(beamKey) & 7)) {
            cached.voxelGen = voxelGen;
            cached.lastUsedFrame = frameCounter;
            crossedBoundary = cached.crossed;
            replayCached(cached);
            traceHits++;
            return;
        }
        traceMisses++;
        voxelGrid.startTraceBounds();
        int segStartIdx = segmentCount;
        int splatStartIdx = splatCount;

        TraceContext c = ctx;
        c.beam = beam;
        c.level = level;
        c.grid = voxelGrid;
        c.entities = entityShadowPass;
        c.axis = new Vector3f(beam.axis()).normalize();
        Vector3f[] basis = beam.basis();
        c.side = basis[0];
        c.side2 = basis[1];
        c.tanHalf = beam.tanHalf();
        c.startOffset = beam.startOffset();
        c.editor = editor;
        c.aspectY = Math.max(0.25f, beam.aspectY());
        c.totalRange = Math.max(1.0f, beam.totalRange());
        c.norm = beam.normOverride() > 0.01f
                ? beam.normOverride()
                : Math.max(0.45f, c.tanHalf * 2.5f + 0.35f);
        c.baseR = clamp01(beam.baseR());
        c.baseG = clamp01(beam.baseG());
        c.baseB = clamp01(beam.baseB());
        c.ignoreRoot = beam.ignoreRootEntityId();
        c.globalScale = levels.radiance() * brightness / c.norm;
        if (editor != null) c.globalScale *= editor.volume();
        // Native and replay splats share a target. Scale each before adding them.
        c.surfaceBrightness = brightness * levels.surface();
        c.surfaceLightEnabled = surfEnabledCfg && levels.surface() > 0;

        // Capture all real animated entity model triangles along the beam region.
        if (c.entities != null && IrisAddonConfig.beamEntityOcclusionEnabled()) {
            c.entities.captureEntities(level, occluders);
        }

        int waterBefore = debugWaterSplats;
        traceDisk(c, baseRays, rayCount);
        // Preserve a complete disk for glass-heavy replay frames. Retry only
        // this emitter, leaving previously submitted lights untouched.
        if (editor != null) {
            while ((segmentCount >= MAX_SEGMENTS || splatCount >= MAX_SPLATS) && rayCount > 128) {
                segmentCount = segStartIdx;
                splatCount = splatStartIdx;
                debugWaterSplats = waterBefore;
                crossedBoundary = false;
                rayCount = Math.max(128, rayCount / 2);
                traceDisk(c, baseRays, rayCount);
            }
            if (Boolean.getBoolean("clair.debugReplayRays"))
                System.out.println("Clair replay rays " + rayCount + " segments " + segmentCount + " splats " + splatCount);
        }
        if (rayCount > baseRays && (segmentCount >= MAX_SEGMENTS || splatCount >= MAX_SPLATS)) {
            // Highly branching paths can exceed the estimate. Cache a complete base
            // disk for this tier instead of showing just its center or retrying every frame.
            segmentCount = segStartIdx;
            splatCount = splatStartIdx;
            debugWaterSplats = waterBefore;
            traceDisk(c, baseRays, baseRays);
        }

        // Keep the trace relative to its original camera, even far from the world origin.
        if (beamCache.size() >= MAX_CACHED_BEAMS && cached == null) {
            beamCache.remove(beamCache.keySet().iterator().next());
        }
        CachedBeamTrace store = cached != null ? cached : new CachedBeamTrace();
        store.dependencies = voxelGrid.traceBounds(entityBounds);
        if (segmentCount >= MAX_SEGMENTS || splatCount >= MAX_SPLATS) {
            beamCache.remove(beamKey);
            return;
        }
        store.voxelGen = voxelGen;
        store.entityHash = entityHash;
        store.lastTracedFrame = frameCounter;
        store.lastUsedFrame = frameCounter;
        store.crossed = editor != null && crossedBoundary;
        store.segCount = segmentCount - segStartIdx;
        store.splatCount = splatCount - splatStartIdx;
        store.origin = eye;
        int segFloats = store.segCount * SEG_STRIDE;
        if (store.relativeSegments == null || store.relativeSegments.length < segFloats) {
            store.relativeSegments = new float[segFloats];
        }
        System.arraycopy(segments, segStartIdx * SEG_STRIDE, store.relativeSegments, 0, segFloats);
        int splatFloats = store.splatCount * SPLAT_STRIDE;
        if (store.relativeSplats == null || store.relativeSplats.length < splatFloats) {
            store.relativeSplats = new float[splatFloats];
        }
        System.arraycopy(splats, splatStartIdx * SPLAT_STRIDE, store.relativeSplats, 0, splatFloats);
        beamCache.put(beamKey, store);
    }

    private static double radicalInverse(int n, int base) {
        double x = 0, step = 1.0/base;
        while (n > 0) {
            x += (n % base) * step;
            n /= base;
            step /= base;
        }
        return x;
    }

    private static int sceneCode(TraceContext c, int x, int y, int z) {
        if (c.editor == null) return blockCode(c.level, c.grid, x, y, z);
        int value = c.grid.blockCodeAt(c.level, x, y, z);
        return !c.editor.refract() && value >= 2 && value <= 19 ? 0 : value;
    }

    private void traceDisk(TraceContext c, int baseRays, int rayCount) {
        c.rayCount = rayCount;
        c.invSqrtRays = (float) (1.0 / Math.sqrt(rayCount));
        // Scale the footprint floors too, so nearby samples don't stack at full brightness.
        c.radiusScale = (float) Math.sqrt((double) baseRays / rayCount);
        VolumetricBeam beam = c.beam;
        Vector3f axis = c.axis;
        Vector3f side = c.side;
        Vector3f side2 = c.side2;
        float tanHalf = c.tanHalf;
        BeamProfile profile = BeamProfile.forLight(beam, c.editor);
        c.panel = c.editor != null && c.editor.kind() == EditorOptics.Kind.AREA ? profile : null;
        double mouthR = Math.max(0.0, -c.startOffset) * tanHalf;
        for (int i = 0; i < rayCount; i++) {
            if (segmentCount >= MAX_SEGMENTS) {
                break;
            }
            double rr = Math.sqrt((i + 0.5) / rayCount);
            double ux = rr * DISK_X[i];
            double uy = rr * DISK_Y[i];
            // Each kernel's area already scales as 1/K via its radius.
            float weight = (float) profile.weight(rr);
            double ox = beam.originX() + mouthR * (ux * side.x + uy * side2.x);
            double oy = beam.originY() + mouthR * (ux * side.y + uy * side2.y);
            double oz = beam.originZ() + mouthR * (ux * side.z + uy * side2.z);
            double dx = axis.x + tanHalf * (ux * side.x + uy * side2.x);
            double dy = axis.y + tanHalf * (ux * side.y + uy * side2.y);
            double dz = axis.z + tanHalf * (ux * side.z + uy * side2.z);
            boolean point = c.editor != null && c.editor.kind() == EditorOptics.Kind.POINT;
            if (point) {
                double y = 1 - 2 * (i + 0.5) / rayCount;
                double ring = Math.sqrt(1 - y*y);
                dx = ring * DISK_X[i];
                dy = y;
                dz = ring * DISK_Y[i];
                weight = 1f;
            } else if (c.panel != null) {
                // Match the origin AND direction of each visibility atlas lane.
                // An independent disk changes both the density and the shape at a glass edge.
                c.u = 2*radicalInverse(i+1, 2) - 1;
                c.v = 2*radicalInverse(i+1, 3) - 1;
                double x = c.u * .5 * c.editor.width();
                double y = c.v * .5 * c.editor.height();
                ox += side.x*x + side2.x*y;
                oy += side.y*x + side2.y*y;
                oz += side.z*x + side2.z*y;
                dx = axis.x + tanHalf * (c.u*side.x + c.v*side2.x);
                dy = axis.y + tanHalf * (c.u*side.y + c.v*side2.y);
                dz = axis.z + tanHalf * (c.u*side.z + c.v*side2.z);
                weight = 1f;
            }
            double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (!(len > 1.0e-9)) continue;
            dx /= len;
            dy /= len;
            dz /= len;
            // The stack is drained or discarded before the next incident ray.
            RayState st = c.initial;
            st.ox = ox;
            st.oy = oy;
            st.oz = oz;
            st.dx = dx;
            st.dy = dy;
            st.dz = dz;
            st.pathDist = 0.0;
            double axisDot = Math.max(1.0e-4, dx * axis.x + dy * axis.y + dz * axis.z);
            st.remainingRange = point ? beam.range() : beam.range() / axisDot;
            st.r = c.baseR;
            st.g = c.baseG;
            st.b = c.baseB;
            st.energy = 1.0f;
            st.bounce = 0;
            st.inWater = false;
            st.inGlass = false;
            st.glassNx = 0.0f;
            st.glassNy = 0.0f;
            st.glassNz = 0.0f;
            st.hadGlassTir = false;
            st.glassTinted = false;
            st.rayIndex = i;
            st.weight = weight;
            st.freeStart = true;
            st.primaryShare = 0;
            st.diffuse = false;
            int startCode = sceneCode(c,
                    floorInt(ox + dx * 1.0e-6), floorInt(oy + dy * 1.0e-6),
                    floorInt(oz + dz * 1.0e-6));
            if (startCode == 19) {
                st.inWater = true;
            } else if (startCode >= 2 && startCode <= 18) {
                st.inGlass = true;
                if (startCode >= 3 && startCode <= 18) {
                    float[] dye = GLASS_DYES[startCode - 3];
                    st.r = c.editor == null ? dye[0] : st.r * dye[0];
                    st.g = c.editor == null ? dye[1] : st.g * dye[1];
                    st.b = c.editor == null ? dye[2] : st.b * dye[2];
                    st.glassTinted = true;
                }
            }
            c.currentRaySegments = 0;
            traceInitialState(c, st);
        }

    }

    // ==================================================================
    // CPU ray tracer
    // ==================================================================

    private static final class TraceContext {
        final RayState initial = new RayState();
        final ArrayDeque<RayState> pending = new ArrayDeque<>();
        VolumetricBeam beam;
        ClientLevel level;
        GpuVoxelGrid grid;
        EntityModelShadowPass entities;
        Vector3f axis;
        Vector3f side;
        Vector3f side2;
        float tanHalf;
        float startOffset;
        EditorOptics.Emitter editor;
        boolean diffusePath;
        float aspectY;
        float totalRange;
        float norm;
        float baseR;
        float baseG;
        float baseB;
        int rayCount;
        float invSqrtRays;
        float radiusScale;
        float transmissionWeight;
        int airBounce;
        double legStart;
        BeamProfile panel;
        double u, v;
        int ignoreRoot;
        float globalScale;
        float surfaceBrightness;
        boolean surfaceLightEnabled;
        int currentRaySegments;
    }

    private static final class RayState {
        double ox, oy, oz;
        double dx, dy, dz;
        double pathDist;
        double remainingRange;
        float r, g, b;
        float energy;
        int bounce;
        boolean inWater;
        boolean inGlass;
        float glassNx, glassNy, glassNz;
        boolean hadGlassTir;
        boolean glassTinted;
        int rayIndex;
        float weight;
        float primaryShare;
        boolean freeStart;
        boolean diffuse;
    }

    private void traceInitialState(TraceContext c, RayState initial) {
        ArrayDeque<RayState> stack = c.pending;
        stack.clear();
        stack.addLast(initial);
        while (!stack.isEmpty()) {
            if (segmentCount >= MAX_SEGMENTS || c.currentRaySegments >= MAX_SEGMENTS_PER_RAY) {
                break;
            }
            RayState s = stack.pollLast();
            traceSingleState(c, s, stack);
        }
    }

    private void traceSingleState(TraceContext c, RayState s, ArrayDeque<RayState> stack) {
        // Only the shared, straight portion is also drawn by the primary cone.
        // Reflections, prism exits and TIR start independent paths at full weight.
        c.diffusePath = s.diffuse;
        c.airBounce = s.diffuse || s.inWater || s.inGlass ? 0 : s.bounce;
        // A parallel pane can offset a ray without spreading the bundle.
        // Its two planar crossings need no additional filtering.
        RayState incoming = c.initial;
        if (c.airBounce == 2 && s.dx*incoming.dx + s.dy*incoming.dy + s.dz*incoming.dz > 1 - 1e-10)
            c.airBounce = 0;
        c.legStart = s.pathDist;
        c.transmissionWeight = 1.0f - s.primaryShare;
        double ox = s.ox;
        double oy = s.oy;
        double oz = s.oz;
        double dx = s.dx;
        double dy = s.dy;
        double dz = s.dz;
        double pathBase = s.pathDist;
        double rem = s.remainingRange;
        float cr = s.r;
        float cg = s.g;
        float cb = s.b;
        float energy = s.energy;
        int bounce = s.bounce;
        boolean inWater = s.inWater;
        boolean inGlass = s.inGlass;
        float glassNx = s.glassNx;
        float glassNy = s.glassNy;
        float glassNz = s.glassNz;
        boolean hadGlassTir = s.hadGlassTir;
        boolean glassTinted = s.glassTinted;
        if (!(rem > 1.0e-4)) {
            return;
        }
        int cellX = floorInt(ox + dx * 1.0e-6);
        int cellY = floorInt(oy + dy * 1.0e-6);
        int cellZ = floorInt(oz + dz * 1.0e-6);
        int code = sceneCode(c, cellX, cellY, cellZ);
        int stepX = dx > 0.0 ? 1 : (dx < 0.0 ? -1 : 0);
        int stepY = dy > 0.0 ? 1 : (dy < 0.0 ? -1 : 0);
        int stepZ = dz > 0.0 ? 1 : (dz < 0.0 ? -1 : 0);
        double tDeltaX = dx != 0.0 ? Math.abs(1.0 / dx) : Double.POSITIVE_INFINITY;
        double tDeltaY = dy != 0.0 ? Math.abs(1.0 / dy) : Double.POSITIVE_INFINITY;
        double tDeltaZ = dz != 0.0 ? Math.abs(1.0 / dz) : Double.POSITIVE_INFINITY;
        double tMaxX = dx != 0.0
                ? ((dx > 0.0 ? cellX + 1.0 : (double) cellX) - ox) / dx
                : Double.POSITIVE_INFINITY;
        double tMaxY = dy != 0.0
                ? ((dy > 0.0 ? cellY + 1.0 : (double) cellY) - oy) / dy
                : Double.POSITIVE_INFINITY;
        double tMaxZ = dz != 0.0
                ? ((dz > 0.0 ? cellZ + 1.0 : (double) cellZ) - oz) / dz
                : Double.POSITIVE_INFINITY;
        double cellEnterT = 0.0;
        double entryNx = -dx;
        double entryNy = -dy;
        double entryNz = -dz;
        double tEntity = Double.POSITIVE_INFINITY;
        if (c.entities != null && IrisAddonConfig.beamEntityOcclusionEnabled()) {
            tEntity = c.entities.intersectEntities(ox, oy, oz, dx, dy, dz, rem, c.ignoreRoot);
        }

        for (int step = 0; step < MAX_TRACE_STEPS; step++) {
            if (c.currentRaySegments >= MAX_SEGMENTS_PER_RAY || segmentCount >= MAX_SEGMENTS) {
                return;
            }
            double tExitCell = Math.min(tMaxX, Math.min(tMaxY, tMaxZ));
            double maxT = Math.min(rem, tEntity);
            if (cellEnterT > maxT + 1.0e-6) {
                if (bounce > 0) {
                    double stopT = Math.max(0.0, maxT);
                    emitSegment(c, ox, oy, oz, ox + dx * stopT, oy + dy * stopT, oz + dz * stopT,
                            pathBase, pathBase + stopT,
                            cr, cg, cb, energy, s.weight,
                            inWater, inGlass, s.freeStart, true);
                    c.currentRaySegments++;
                }
                return;
            }
            double limit = Math.min(tExitCell, maxT);
            if (code == 1) {
                if (cellEnterT <= maxT + 1.0e-6) {
                    double hid = Math.max(0.0, cellEnterT);
                    handleOpaqueHit(c, s, stack, ox, oy, oz, dx, dy, dz, hid,
                            entryNx, entryNy, entryNz, cellX, cellY, cellZ, code,
                            cr, cg, cb, energy, pathBase, bounce, inWater, inGlass,
                            glassNx, glassNy, glassNz, hadGlassTir, glassTinted);
                    return;
                }
            }
            if (code >= 20) {
                if (c.grid.intersectMicro(code, cellX, cellY, cellZ,
                        ox, oy, oz, dx, dy, dz, cellEnterT, limit,
                        entryNx, entryNy, entryNz, microOut)) {
                    double tHit = microOut[0];
                    handleOpaqueHit(c, s, stack, ox, oy, oz, dx, dy, dz, tHit,
                            microOut[1], microOut[2], microOut[3], cellX, cellY, cellZ, code,
                            cr, cg, cb, energy, pathBase, bounce, inWater, inGlass,
                            glassNx, glassNy, glassNz, hadGlassTir, glassTinted);
                    return;
                }
            }
            if (tExitCell >= maxT) {
                if (bounce > 0) {
                    double stopT = Math.max(0.0, maxT);
                    emitSegment(c, ox, oy, oz, ox + dx * stopT, oy + dy * stopT, oz + dz * stopT,
                            pathBase, pathBase + stopT,
                            cr, cg, cb, energy, s.weight,
                            inWater, inGlass, s.freeStart, true);
                    c.currentRaySegments++;
                }
                return;
            }
            double tNext = tExitCell;
            int axis;
            int stepSign;
            if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
                axis = 0;
                cellX += stepX;
                tMaxX += tDeltaX;
                stepSign = stepX;
            } else if (tMaxY <= tMaxZ) {
                axis = 1;
                cellY += stepY;
                tMaxY += tDeltaY;
                stepSign = stepY;
            } else {
                axis = 2;
                cellZ += stepZ;
                tMaxZ += tDeltaZ;
                stepSign = stepZ;
            }
            double nx = axis == 0 ? -stepSign : 0.0;
            double ny = axis == 1 ? -stepSign : 0.0;
            double nz = axis == 2 ? -stepSign : 0.0;
            double hx = ox + dx * tNext;
            double hy = oy + dy * tNext;
            double hz = oz + dz * tNext;
            int nextCode = sceneCode(c, cellX, cellY, cellZ);
            boolean nextWater = nextCode == 19;
            boolean nextGlass = nextCode >= 2 && nextCode <= 18;
            if (!nextWater && !nextGlass && nextCode != 0 && nextCode < 20) {
                // opaque code 1 handled next iteration (unreachable, kept defensive)
            }
            if (nextCode == 1) {
                handleOpaqueHit(c, s, stack, ox, oy, oz, dx, dy, dz, tNext,
                        nx, ny, nz, cellX, cellY, cellZ, nextCode,
                        cr, cg, cb, energy, pathBase, bounce, inWater, inGlass,
                        glassNx, glassNy, glassNz, hadGlassTir, glassTinted);
                return;
            }
            if (nextCode >= 20) {
                code = nextCode;
                cellEnterT = tNext;
                entryNx = nx;
                entryNy = ny;
                entryNz = nz;
                continue;
            }
            boolean mediumChange = (nextWater != inWater) || (nextGlass != inGlass);
            if (mediumChange) {
                double pathNext = pathBase + tNext;
                double rDist = tNext;
                double pHx = hx;
                double pHy = hy;
                double pHz = hz;
                // Snap water surface interfaces to the exact rendered fluid height.
                if (nextWater && !inWater && ny > 0.5) {
                    double surfT = waterSurfaceT(c.level, cellX, cellY, cellZ, oy, dy, tMaxY);
                    if (surfT > 0.0 && surfT >= tNext - 1.0e-6 && surfT <= tMaxY + 1.0e-6) {
                        rDist = surfT;
                        pHx = ox + dx * surfT;
                        pHy = oy + dy * surfT;
                        pHz = oz + dz * surfT;
                        pathNext = pathBase + surfT;
                    }
                } else if (inWater && !nextWater && ny < -0.5) {
                    // New cell is air above the water block we just left.
                    double surfT = waterSurfaceT(c.level, cellX, cellY - 1, cellZ, oy, dy, tNext);
                    if (surfT > 0.0 && surfT <= tNext + 1.0e-6) {
                        rDist = surfT;
                        pHx = ox + dx * surfT;
                        pHy = oy + dy * surfT;
                        pHz = oz + dz * surfT;
                        pathNext = pathBase + surfT;
                    }
                }
                if (bounce > 0) {
                    emitSegment(c, ox, oy, oz, pHx, pHy, pHz, pathBase, pathNext,
                            cr, cg, cb, energy, s.weight,
                            inWater, inGlass, s.freeStart, false);
                    c.currentRaySegments++;
                }
                if (bounce >= MAX_BOUNCES) {
                    return;
                }
                if (c.editor != null) {
                    if (!s.diffuse && bounce < c.editor.bounces()) {
                        editorBoundary(c, s, stack, nx, ny, nz, pHx, pHy, pHz, pathNext,
                                rem - rDist, nextCode, cr, cg, cb);
                    }
                    return;
                }
                // Match beam/occlusion.fsh. Only the fully straight core skips secondary emission.
                double cosEntry = clamp(-(dx * nx + dy * ny + dz * nz), 0.0, 1.0);
                int nextBounce = bounce + 1;
                if (bounce == 0 && !inWater && !inGlass && nextGlass && cosEntry >= 0.997) {
                    nextBounce = 0;
                }
                boolean continueAfter = pushTransition(c, stack, s, dx, dy, dz,
                        nx, ny, nz, pHx, pHy, pHz, pathNext,
                        rem - rDist - 0.015, cr, cg, cb, energy, nextBounce,
                        inWater, inGlass, glassNx, glassNy, glassNz,
                        hadGlassTir, glassTinted, nextCode, nextWater, nextGlass);
                return;
            }
            if (inGlass && nextGlass && nextCode >= 3 && nextCode <= 18) {
                float[] dye = GLASS_DYES[nextCode - 3];
                boolean editor = c.editor != null;
                float nr = BeamProfile.glassChannel(cr, dye[0], editor, glassTinted);
                float ng = BeamProfile.glassChannel(cg, dye[1], editor, glassTinted);
                float nb = BeamProfile.glassChannel(cb, dye[2], editor, glassTinted);
                if (!glassTinted
                        || Math.abs(nr - cr) + Math.abs(ng - cg) + Math.abs(nb - cb) > 1.0e-4f) {
                    if (bounce > 0) {
                        emitSegment(c, ox, oy, oz, hx, hy, hz,
                                pathBase, pathBase + tNext,
                                cr, cg, cb, energy, s.weight,
                                inWater, inGlass, s.freeStart, false);
                        c.currentRaySegments++;
                    }
                    if (c.currentRaySegments >= MAX_SEGMENTS_PER_RAY
                            || segmentCount >= MAX_SEGMENTS) {
                        return;
                    }
                    RayState ns = makeState(hx + dx * 0.015, hy + dy * 0.015, hz + dz * 0.015,
                            dx, dy, dz, pathBase + tNext + 0.015, rem - tNext - 0.015,
                            nr, ng, nb, energy, bounce, inWater, inGlass,
                            glassNx, glassNy, glassNz, hadGlassTir, true,
                            s.rayIndex, s.weight, false);
                    ns.primaryShare = s.primaryShare;
                    stack.addLast(ns);
                    return;
                }
                cr = nr;
                cg = ng;
                cb = nb;
                glassTinted = true;
            }
            cellEnterT = tNext;
            entryNx = nx;
            entryNy = ny;
            entryNz = nz;
            code = nextCode;
        }
        // Max coarse steps exhausted: emit final range segment gracefully (secondary only).
        if (bounce > 0 && rem > 1.0e-4) {
            emitSegment(c, ox, oy, oz, ox + dx * rem, oy + dy * rem, oz + dz * rem,
                    pathBase, pathBase + rem,
                    cr, cg, cb, energy, s.weight,
                    inWater, inGlass, s.freeStart, true);
            c.currentRaySegments++;
        }
    }

    private void handleOpaqueHit(TraceContext c, RayState s, ArrayDeque<RayState> stack,
                                 double ox, double oy, double oz,
                                 double dx, double dy, double dz, double hitT,
                                 double nx, double ny, double nz,
                                 int cellX, int cellY, int cellZ, int code,
                                 float cr, float cg, float cb, float energy,
                                 double pathBase, int bounce, boolean inWater, boolean inGlass,
                                 float glassNx, float glassNy, float glassNz,
                                 boolean hadGlassTir, boolean glassTinted) {
        double nLen = Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (!(nLen > 1.0e-9)) {
            nx = -dx;
            ny = -dy;
            nz = -dz;
            nLen = 1.0;
        }
        nx /= nLen;
        ny /= nLen;
        nz /= nLen;
        if (nx * dx + ny * dy + nz * dz > 0.0) {
            nx = -nx;
            ny = -ny;
            nz = -nz;
        }
        double pHx = ox + dx * hitT;
        double pHy = oy + dy * hitT;
        double pHz = oz + dz * hitT;
        SpecularInfo spec = SpecularInfo.NONE;
        double surfaceX=nx, surfaceY=ny, surfaceZ=nz;
        boolean mirrors = c.editor == null ? IrisAddonConfig.reflection()
                : !s.diffuse && c.editor.reflection() > 0 && bounce < c.editor.bounces();
        if (mirrors && energy > .03f && bounce < MAX_BOUNCES) {
            BlockState state = c.level.getBlockState(tracePosSet(cellX,cellY,cellZ));
            if (!IrisAddonConfig.pbr() || IrisAddonConfig.fallback())
                spec = specularInfo(BeamRefractionHelper.specularProps(state.getBlock()));
            double footprint = Math.min(.125, (pathBase+hitT)*c.tanHalf * c.invSqrtRays);
            PbrOptics.Sample material = LabMaterials.sample(state,pHx-cellX,pHy-cellY,pHz-cellZ,
                    nx,ny,nz,dx,dy,dz,footprint,spec.reflectivity);
            if (material != null) {
                spec = new SpecularInfo(material.energy(),material.red(),material.green(),material.blue());
                nx=material.nx(); ny=material.ny(); nz=material.nz();
            }
        }
        boolean canReflect = spec.reflectivity > 0.0f && bounce < MAX_BOUNCES && energy > 0.03f;
        double pathEnd = pathBase + hitT;
        if (c.editor != null && bounce == 0 && c.editor.diffuse() > 0) {
            emitDiffuse(c, stack, s, cellX, cellY, cellZ, pHx, pHy, pHz, surfaceX, surfaceY, surfaceZ,
                    pathEnd, cr, cg, cb, energy * (1 - clamp01(spec.reflectivity)));
        }
        if (bounce > 0) {
            emitSegment(c, ox, oy, oz, pHx, pHy, pHz, pathBase, pathEnd,
                    cr, cg, cb, energy, s.weight,
                    inWater, inGlass, s.freeStart, !canReflect);
            c.currentRaySegments++;
            if (!canReflect) {
                if (spec.reflectivity > 0.0f) {
                    emitSplat(c, pHx, pHy, pHz, nx, ny, nz, dx, dy, dz,
                            cr, cg, cb, energy * 0.55f, s.weight, inWater, pathEnd);
                } else {
                    emitSplat(c, pHx, pHy, pHz, nx, ny, nz, dx, dy, dz,
                            cr, cg, cb, energy, s.weight, inWater, pathEnd);
                }
                return;
            }
            // Moderate surface spotlight splat on the specular face (secondary bounces only;
            // primary cone already illuminates the face at full 65,536-ray resolution).
            emitSplat(c, pHx, pHy, pHz, nx, ny, nz, dx, dy, dz,
                    cr, cg, cb, energy * 0.55f, s.weight, inWater, pathEnd);
        } else if (!canReflect) {
            return;
        }
        if (c.currentRaySegments >= MAX_SEGMENTS_PER_RAY || segmentCount >= MAX_SEGMENTS) {
            return;
        }
        double rdx = dx - 2.0 * (dx * nx + dy * ny + dz * nz) * nx;
        double rdy = dy - 2.0 * (dx * nx + dy * ny + dz * nz) * ny;
        double rdz = dz - 2.0 * (dx * nx + dy * ny + dz * nz) * nz;
        double rLen = Math.sqrt(rdx * rdx + rdy * rdy + rdz * rdz);
        if (!(rLen > 1.0e-9)) {
            return;
        }
        rdx /= rLen;
        rdy /= rLen;
        rdz /= rLen;
        float nr = clamp01(cr * spec.tintR);
        float ng = clamp01(cg * spec.tintG);
        float nb = clamp01(cb * spec.tintB);
        // A grazing bounce must start outside the struck face without jumping across
        // a nearby perpendicular riser. The previous 0.015 push could skip that second hit.
        double offset = code >= 20 ? 1.0e-5 : 0.015;
        double lift = code >= 20 ? 2.0e-6 : 0.0;
        double remaining = s.remainingRange - hitT - offset;
        if (remaining <= 0) return;
        RayState ns = makeState(pHx + rdx * offset + surfaceX * lift,
                pHy + rdy * offset + surfaceY * lift, pHz + rdz * offset + surfaceZ * lift,
                rdx, rdy, rdz, pathEnd + offset, remaining,
                nr, ng, nb, energy * spec.reflectivity * (inGlass ? 1.0f : 0.88f), bounce + 1,
                inWater, inGlass, inGlass ? glassNx : 0, inGlass ? glassNy : 0,
                inGlass ? glassNz : 0, inGlass && hadGlassTir, glassTinted,
                s.rayIndex, s.weight, false);
        if (c.editor != null && bounce == 0) ns.energy *= c.editor.reflection();
        stack.addLast(ns);
    }

    // One cosine-weighted bounce. Deposit radiance on the next surface only,
    // so the room gets colour bleed without a cloud of visible random beams.
    private void emitDiffuse(TraceContext c, ArrayDeque<RayState> stack, RayState s,
                             int bx, int by, int bz, double x, double y, double z,
                             double nx, double ny, double nz, double path, float r, float g, float b, float energy) {
        double remaining = Math.min(12, s.remainingRange - path);
        double cosine = -(s.dx*nx + s.dy*ny + s.dz*nz);
        if (remaining <= .05 || cosine <= 0 || energy <= .01) return;
        BlockPos pos = tracePosSet(bx, by, bz);
        int rgb = c.level.getBlockState(pos).getMapColor(c.level, pos).col;
        if (rgb == 0) rgb = 0x909090;
        double u = radicalInverse(s.rayIndex+1, 5);
        double phi = Math.PI * 2 * radicalInverse(s.rayIndex+1, 7);
        Vec3 n = new Vec3(nx, ny, nz);
        Vec3 t = n.cross(Math.abs(ny) < .95 ? new Vec3(0,1,0) : new Vec3(1,0,0)).normalize();
        Vec3 d = n.scale(Math.sqrt(1-u)).add(t.scale(Math.sqrt(u)*Math.cos(phi)))
                .add(n.cross(t).scale(Math.sqrt(u)*Math.sin(phi)));
        RayState ray = makeState(x + nx*.003, y + ny*.003, z + nz*.003, d.x, d.y, d.z,
                path, remaining, r*((rgb>>16)&255)/255f, g*((rgb>>8)&255)/255f, b*(rgb&255)/255f,
                energy * c.editor.diffuse() * (float)cosine, 1, s.inWater, s.inGlass,
                0,0,0,false,false,s.rayIndex,s.weight,false);
        ray.diffuse = true;
        stack.addLast(ray);
    }

    private boolean disperse(TraceContext c, ArrayDeque<RayState> stack, RayState s,
            double dx, double dy, double dz, double nx, double ny, double nz,
            double pHx, double pHy, double pHz, double pathNext, double newRemaining,
            float cr, float cg, float cb, float energy, int nextBounce, boolean glassTinted, double cosI) {
        int prismBounce = Math.max(1, nextBounce);
        // Editor panels can send 1024 rays through a single glass block.
        // Seven children each would exhaust the segment pool and discard the light.
        boolean narrow = c.rayCount <= 64 || (c.editor == null && c.tanHalf < OpticalRaySampling.PRISM_THRESHOLD);
        if (narrow) {
            final int bandCount = 7;
            boolean any = false;
            // Stratify within each band too. Identical band centres across
            // all incident samples otherwise resolve into seven thin lines.
            double phase = OpticalRaySampling.spectrum(s.rayIndex);
            for (int band = 0; band < bandCount; band++) {
                double tSpec = (band + phase) / bandCount;
                double ior = 1.42 + 0.16 * tSpec;
                double sinT2b = ior * ior * (1.0 - cosI * cosI);
                if (sinT2b >= 1.0) {
                    continue;
                }
                double cosTb = Math.sqrt(Math.max(0.0, 1.0 - sinT2b));
                double[] tb = refract(dx, dy, dz, nx, ny, nz, ior, cosI, cosTb);
                if (tb == null) {
                    continue;
                }
                float[] sc = continuousSpectrum(tSpec);
                RayState ray = makeState(
                        pHx + tb[0] * 0.015, pHy + tb[1] * 0.015, pHz + tb[2] * 0.015,
                        tb[0], tb[1], tb[2], pathNext + 0.015, newRemaining,
                        clamp01(cr * sc[0]), clamp01(cg * sc[1]), clamp01(cb * sc[2]),
                        energy * (1.85f / bandCount), prismBounce,
                        false, false, 0.0f, 0.0f, 0.0f,
                        false, glassTinted, s.rayIndex, s.weight, false);
                stack.addLast(ray);
                any = true;
            }
            return any;
        }
        double tSpec = OpticalRaySampling.spectrum(s.rayIndex);
        double ior = 1.42 + 0.16 * tSpec;
        double sinT2b = ior * ior * (1.0 - cosI * cosI);
        if (sinT2b >= 1.0) {
            return false;
        }
        double cosTb = Math.sqrt(Math.max(0.0, 1.0 - sinT2b));
        double[] tb = refract(dx, dy, dz, nx, ny, nz, ior, cosI, cosTb);
        if (tb == null) {
            return false;
        }
        float[] sc = continuousSpectrum(tSpec);
        RayState ray = makeState(
                pHx + tb[0] * 0.015, pHy + tb[1] * 0.015, pHz + tb[2] * 0.015,
                tb[0], tb[1], tb[2], pathNext + 0.015, newRemaining,
                clamp01(cr * sc[0]), clamp01(cg * sc[1]), clamp01(cb * sc[2]),
                energy * SPECTRAL_STRATIFIED_ENERGY, prismBounce,
                false, false, 0.0f, 0.0f, 0.0f,
                false, glassTinted, s.rayIndex, s.weight, false);
        stack.addLast(ray);
        return true;
    }

    private void editorBoundary(TraceContext c, RayState s, ArrayDeque<RayState> stack,
                                double nx, double ny, double nz, double x, double y, double z,
                                double path, double remaining, int code, float r, float g, float b) {
        if (remaining <= .004) return;
        boolean water = code == 19, glass = code >= 2 && code <= 18;
        double from = s.inWater ? IOR_WATER : s.inGlass ? IOR_GLASS : IOR_AIR;
        double to = water ? IOR_WATER : glass ? IOR_GLASS : IOR_AIR;
        double cos = clamp(-(s.dx*nx + s.dy*ny + s.dz*nz), 0, 1);
        double k = transmittedCosSquared(from, to, cos);
        boolean tir = k <= 0 && from > to;
        double ct = Math.sqrt(Math.max(0, k));
        double reflected = tir ? 1 : clamp(fresnel(from, to, cos, ct) * c.editor.reflection(), 0, 1);
        if (s.bounce == 0) crossedBoundary = true;
        // Keep total internal reflection even with ordinary mirror reflections disabled.
        if (s.energy*reflected > .025) {
            stack.addLast(makeState(x+nx*.002,y+ny*.002,z+nz*.002,
                    s.dx+2*cos*nx,s.dy+2*cos*ny,s.dz+2*cos*nz,path,remaining-.002,
                    r,g,b,(float)(s.energy*reflected),s.bounce+1,s.inWater,s.inGlass,
                    s.glassNx,s.glassNy,s.glassNz,s.hadGlassTir || (tir && s.inGlass),s.glassTinted,s.rayIndex,s.weight,false));
        }
        if (tir || s.energy*(1-reflected) < .008) return;
        if (c.editor.dispersion() && s.inGlass && !water && !glass && remaining > .015
                && prismExit(-(s.glassNx*nx + s.glassNy*ny + s.glassNz*nz), s.hadGlassTir, cos)) {
            disperse(c, stack, s, s.dx, s.dy, s.dz, nx, ny, nz, x, y, z, path, remaining-.015,
                    r, g, b, (float)(s.energy*(1-reflected)), s.bounce+1, s.glassTinted, cos);
            return;
        }
        // The editor maps the entire face through this surface, including the
        // underwater shadow ray. Do not superimpose sparse transmission splats.
        if (s.bounce == 0 && water && ny > .5 && c.editor.waterDrop() > 0
                && Math.abs(c.editor.beam().originY() - y - c.editor.waterDrop()) < .25) return;
        double[] d = refract(s.dx,s.dy,s.dz,nx,ny,nz,from/to,cos,ct);
        if (d == null) return;
        if (glass && code >= 3) {
            float[] dye = GLASS_DYES[code-3];
            r *= dye[0]; g *= dye[1]; b *= dye[2];
        }
        stack.addLast(makeState(x-nx*.002,y-ny*.002,z-nz*.002,d[0],d[1],d[2],path,remaining-.002,
                r,g,b,(float)(s.energy*(1-reflected)),s.bounce+1,water,glass,
                glass ? (float)nx : 0,glass ? (float)ny : 0,glass ? (float)nz : 0,
                false,glass && code >= 3,s.rayIndex,s.weight,false));
    }

    /**
     * Push Snell/Fresnel/TIR successor state(s) for a medium transition. Returns true if
     * at least one continuation state was produced.
     */
    private boolean pushTransition(TraceContext c, ArrayDeque<RayState> stack, RayState s,
                                   double dx, double dy, double dz,
                                   double nx, double ny, double nz,
                                   double pHx, double pHy, double pHz, double pathNext,
                                   double newRemaining,
                                   float cr, float cg, float cb, float energy, int nextBounce,
                                   boolean inWater, boolean inGlass,
                                   float glassNx, float glassNy, float glassNz,
                                   boolean hadGlassTir, boolean glassTinted,
                                   int nextCode, boolean nextWater, boolean nextGlass) {
        if (!(newRemaining > 0.0) || nextBounce > MAX_BOUNCES) {
            return false;
        }
        double cosI = clamp(-(dx * nx + dy * ny + dz * nz), 0.0, 1.0);
        if (nextGlass && !inGlass) {
            // Air/water -> Glass (n = 1.50).
            double n1 = inWater ? IOR_WATER : IOR_AIR;
            double n2 = IOR_GLASS;
            double eta = n1 / n2;
            double sinT2 = eta * eta * (1.0 - cosI * cosI);
            if (sinT2 >= 1.0) {
                return false;
            }
            double cosT = Math.sqrt(Math.max(0.0, 1.0 - sinT2));
            double[] t = refract(dx, dy, dz, nx, ny, nz, eta, cosI, cosT);
            if (t == null) {
                return false;
            }
            double fresnel = fresnel(n1, n2, cosI, cosT);
            float nr = cr;
            float ng = cg;
            float nb = cb;
            boolean newTinted = glassTinted;
            if (nextCode >= 3 && nextCode <= 18) {
                float[] dye = GLASS_DYES[nextCode - 3];
                if (!glassTinted) {
                    nr = dye[0];
                    ng = dye[1];
                    nb = dye[2];
                } else {
                    nr = 0.5f * (cr + dye[0]);
                    ng = 0.5f * (cg + dye[1]);
                    nb = 0.5f * (cb + dye[2]);
                }
                newTinted = true;
            }
            // Internal glass ray: nudge strictly into the glass cell along -normal.
            RayState inside = makeState(
                    pHx - nx * 0.015, pHy - ny * 0.015, pHz - nz * 0.015,
                    t[0], t[1], t[2], pathNext + 0.015, newRemaining,
                    nr, ng, nb, (float) (energy * (1.0 - fresnel)), nextBounce,
                    false, true, (float) nx, (float) ny, (float) nz,
                    false, newTinted, s.rayIndex, s.weight, false);
            if (!inWater && nextBounce > 0 && (s.bounce == 0 || s.primaryShare > 0)) {
                float share = (float) smoothstep01(0.955, 0.997, cosI);
                inside.primaryShare = s.bounce == 0 ? share : Math.min(s.primaryShare, share);
            }
            stack.addLast(inside);
            // Front-face Fresnel reflection (air side only): nudge strictly along +normal.
            double incidenceDeg = Math.toDegrees(Math.acos(clamp(cosI, 0.0, 1.0)));
            if (!inWater && incidenceDeg > 18.0 && energy * fresnel > 0.025) {
                double[] r = reflect(dx, dy, dz, nx, ny, nz);
                float reflEnergy = (float) (energy * clamp(fresnel * 1.15, 0.08, 0.55));
                RayState refl = makeState(
                        pHx + nx * 0.015, pHy + ny * 0.015, pHz + nz * 0.015,
                        r[0], r[1], r[2], pathNext + 0.015, newRemaining,
                        cr, cg, cb, reflEnergy, nextBounce,
                        false, false, 0.0f, 0.0f, 0.0f,
                        false, glassTinted, s.rayIndex, s.weight, false);
                stack.addLast(refl);
            }
            return true;
        }
        if (inGlass && nextWater) {
            // Glass -> Water (aquarium).
            double eta = IOR_GLASS / IOR_WATER;
            double sinT2 = eta * eta * (1.0 - cosI * cosI);
            if (sinT2 >= 1.0) {
                double[] r = reflect(dx, dy, dz, nx, ny, nz);
                RayState tir = makeState(
                        pHx + nx * 0.015, pHy + ny * 0.015, pHz + nz * 0.015,
                        r[0], r[1], r[2], pathNext + 0.015, newRemaining,
                        cr, cg, cb, energy * 0.95f, nextBounce,
                        inWater, true, glassNx, glassNy, glassNz,
                        true, glassTinted, s.rayIndex, s.weight, false);
                stack.addLast(tir);
                return true;
            }
            double cosT = Math.sqrt(Math.max(0.0, 1.0 - sinT2));
            double[] t = refract(dx, dy, dz, nx, ny, nz, eta, cosI, cosT);
            if (t == null) {
                return false;
            }
            double f = fresnel(IOR_GLASS, IOR_WATER, cosI, cosT);
            RayState underwater = makeState(
                    pHx + t[0] * 0.015, pHy + t[1] * 0.015, pHz + t[2] * 0.015,
                    t[0], t[1], t[2], pathNext + 0.015, newRemaining,
                    cr, cg, cb, energy * (float) Math.max(0.0, 1.0 - f), nextBounce,
                    true, false, 0.0f, 0.0f, 0.0f,
                    false, glassTinted, s.rayIndex, s.weight, false);
            stack.addLast(underwater);
            return true;
        }
        if (inGlass) {
            // Glass -> Air.
            double eta = IOR_GLASS / IOR_AIR;
            double sinT2 = eta * eta * (1.0 - cosI * cosI);
            if (sinT2 >= 1.0) {
                double[] r = reflect(dx, dy, dz, nx, ny, nz);
                // Nudge strictly inward along face normal `n` (never along grazing `r`!) so
                // 85-89 deg fiber-optic TIR rays NEVER slip out past a glass corner into air!
                RayState tir = makeState(
                        pHx + nx * 0.015, pHy + ny * 0.015, pHz + nz * 0.015,
                        r[0], r[1], r[2], pathNext + 0.015, newRemaining,
                        cr, cg, cb, energy * 0.95f, nextBounce,
                        inWater, true, glassNx, glassNy, glassNz,
                        true, glassTinted, s.rayIndex, s.weight, false);
                stack.addLast(tir);
                return true;
            }
            double cosT = Math.sqrt(Math.max(0.0, 1.0 - sinT2));
            double[] t = refract(dx, dy, dz, nx, ny, nz, eta, cosI, cosT);
            if (t == null) {
                return false;
            }
            double dotEntryExit = glassNx * (-nx) + glassNy * (-ny) + glassNz * (-nz);
            // Only disperse into a rainbow when exiting at a real prism angle (non-parallel exit,
            // or oblique exit cosI < 0.92 after TIR); straight-out optical fiber exits stay clean white!
            boolean nonParallel = prismExit(dotEntryExit, hadGlassTir, cosI);
            if (!nonParallel) {
                // If we entered straight-on glass at bounce==0, keep bounce==0 on parallel air exit
                // so straight windows never duplicate the 65,536-ray primary cone!
                int airBounce = (s.bounce == 0) ? 0 : nextBounce;
                RayState air = makeState(
                        pHx - nx * 0.015, pHy - ny * 0.015, pHz - nz * 0.015,
                        t[0], t[1], t[2], pathNext + 0.015, newRemaining,
                        cr, cg, cb, energy, airBounce,
                        false, false, 0.0f, 0.0f, 0.0f,
                        false, glassTinted, s.rayIndex, s.weight, false);
                air.primaryShare = s.primaryShare;
                stack.addLast(air);
                return true;
            }
            return disperse(c, stack, s, dx, dy, dz, nx, ny, nz, pHx, pHy, pHz,
                    pathNext, newRemaining, cr, cg, cb, energy, nextBounce, glassTinted, cosI);
        }
        if (nextWater) {
            // Air -> Water.
            double eta = IOR_AIR / IOR_WATER;
            double sinT2 = eta * eta * (1.0 - cosI * cosI);
            if (sinT2 >= 1.0) {
                return false;
            }
            double cosT = Math.sqrt(Math.max(0.0, 1.0 - sinT2));
            double[] t = refract(dx, dy, dz, nx, ny, nz, eta, cosI, cosT);
            if (t == null) {
                return false;
            }
            double f = fresnel(IOR_AIR, IOR_WATER, cosI, cosT);
            RayState underwater = makeState(
                    pHx + t[0] * 0.015, pHy + t[1] * 0.015, pHz + t[2] * 0.015,
                    t[0], t[1], t[2], pathNext + 0.015, newRemaining,
                    cr, cg, cb, energy * (float) Math.max(0.0, 1.0 - f), nextBounce,
                    true, false, 0.0f, 0.0f, 0.0f,
                    false, glassTinted, s.rayIndex, s.weight, false);
            stack.addLast(underwater);
            if (f > 0.035 && energy * f > 0.025) {
                double[] r = reflect(dx, dy, dz, nx, ny, nz);
                float reflEnergy = (float) (energy * clamp(f * 1.15, 0.06, 0.55));
                RayState refl = makeState(
                        pHx + r[0] * 0.015, pHy + r[1] * 0.015, pHz + r[2] * 0.015,
                        r[0], r[1], r[2], pathNext + 0.015, newRemaining,
                        cr, cg, cb, reflEnergy, nextBounce,
                        false, false, 0.0f, 0.0f, 0.0f,
                        false, glassTinted, s.rayIndex, s.weight, false);
                stack.addLast(refl);
            }
            return true;
        }
        if (inWater) {
            // Water -> Air.
            double eta = IOR_WATER / IOR_AIR;
            double sinT2 = eta * eta * (1.0 - cosI * cosI);
            if (sinT2 >= 1.0) {
                double[] r = reflect(dx, dy, dz, nx, ny, nz);
                RayState tir = makeState(
                        pHx + r[0] * 0.015, pHy + r[1] * 0.015, pHz + r[2] * 0.015,
                        r[0], r[1], r[2], pathNext + 0.015, newRemaining,
                        cr, cg, cb, energy * 0.88f, nextBounce,
                        true, false, 0.0f, 0.0f, 0.0f,
                        false, glassTinted, s.rayIndex, s.weight, false);
                stack.addLast(tir);
                return true;
            }
            double cosT = Math.sqrt(Math.max(0.0, 1.0 - sinT2));
            double[] t = refract(dx, dy, dz, nx, ny, nz, eta, cosI, cosT);
            if (t == null) {
                return false;
            }
            double f = fresnel(IOR_WATER, IOR_AIR, cosI, cosT);
            RayState air = makeState(
                    pHx + t[0] * 0.015, pHy + t[1] * 0.015, pHz + t[2] * 0.015,
                    t[0], t[1], t[2], pathNext + 0.015, newRemaining,
                    cr, cg, cb, energy * (float) Math.max(0.0, 1.0 - f), nextBounce,
                    false, false, 0.0f, 0.0f, 0.0f,
                    false, glassTinted, s.rayIndex, s.weight, false);
            stack.addLast(air);
            return true;
        }
        return false;
    }

    private static RayState makeState(double ox, double oy, double oz,
                                      double dx, double dy, double dz,
                                      double pathDist, double remainingRange,
                                      float r, float g, float b, float energy, int bounce,
                                      boolean inWater, boolean inGlass,
                                      float glassNx, float glassNy, float glassNz,
                                      boolean hadGlassTir, boolean glassTinted,
                                      int rayIndex, float weight, boolean freeStart) {
        RayState st = new RayState();
        st.ox = ox;
        st.oy = oy;
        st.oz = oz;
        st.dx = dx;
        st.dy = dy;
        st.dz = dz;
        st.pathDist = pathDist;
        st.remainingRange = Math.max(0.0, remainingRange);
        st.r = r;
        st.g = g;
        st.b = b;
        st.energy = energy;
        st.bounce = bounce;
        st.inWater = inWater;
        st.inGlass = inGlass;
        st.glassNx = glassNx;
        st.glassNy = glassNy;
        st.glassNz = glassNz;
        st.hadGlassTir = hadGlassTir;
        st.glassTinted = glassTinted;
        st.rayIndex = rayIndex;
        st.weight = weight;
        st.freeStart = freeStart;
        return st;
    }

    // ------------------------------------------------------------------
    // Segment / splat emission
    // ------------------------------------------------------------------

    private static float crossSectionRadius(TraceContext c, double pathDist) {
        float spread = c.tanHalf * (float)(pathDist - c.startOffset);
        if (c.editor != null && c.editor.kind() == EditorOptics.Kind.AREA) {
            spread = (float)Math.sqrt((spread + .5f*c.editor.width()) * (spread + .5f*c.editor.height()));
        }
        return Math.max(.16f, spread);
    }

    private float capsuleRadius(TraceContext c, double pathDist) {
        return Math.max(.11f * c.radiusScale, 2.45f * crossSectionRadius(c, pathDist) * c.invSqrtRays);
    }

    private float spreadNorm(TraceContext c, double pathDist) {
        float effR = crossSectionRadius(c, pathDist) * (float)Math.sqrt(Math.max(.25f, c.aspectY));
        return 1.0f / Math.max(.85f, .55f + effR * .55f);
    }

    private void emitSegment(TraceContext c,
                             double ax, double ay, double az, double bx, double by, double bz,
                             double pathStart, double pathEnd,
                             float cr, float cg, float cb, float energy, float weight,
                             boolean inWater, boolean inGlass,
                             boolean freeStart, boolean freeEnd) {
        if (segmentCount >= MAX_SEGMENTS || c.diffusePath || c.globalScale <= 0) return;
        double lenSq = (bx - ax) * (bx - ax) + (by - ay) * (by - ay) + (bz - az) * (bz - az);
        if (!(lenSq > 1.0e-10)) {
            return;
        }
        float spreadNorm = spreadNorm(c, .5 * (pathStart + pathEnd));
        float rCap0 = capsuleRadius(c, pathStart);
        float rCap1 = capsuleRadius(c, pathEnd);
        if (c.panel != null) {
            float spread = c.tanHalf * (float)(.5 * (pathStart + pathEnd));
            float w = c.editor.width(), h = c.editor.height();
            double r = BeamProfile.panelRadius(c.u, c.v, w*.5, h*.5, spread);
            weight *= (float)c.panel.weight(r) * BeamProfile.panelWeight(w, h, spread,
                    c.rayCount, .5f*(rCap0 + rCap1), false);
        }
        float scale = energy * weight * c.transmissionWeight * c.globalScale * spreadNorm;
        if (c.panel == null) scale /= KERNEL_NORM;
        float filtered = OpticalRaySampling.exitRadius(rCap1, (float)(pathEnd - pathStart),
                Math.min(.4f, c.tanHalf) * c.invSqrtRays, c.airBounce);
        float rr = clamp01(cr);
        float gg = clamp01(cg);
        float bb = clamp01(cb);
        int o = segmentCount * SEG_STRIDE;
        segments[o] = (float) (ax - eyeX);
        segments[o + 1] = (float) (ay - eyeY);
        segments[o + 2] = (float) (az - eyeZ);
        segments[o + 3] = rCap0;
        segments[o + 4] = (float) (bx - eyeX);
        segments[o + 5] = (float) (by - eyeY);
        segments[o + 6] = (float) (bz - eyeZ);
        segments[o + 7] = filtered;
        segments[o + 8] = rr;
        segments[o + 9] = gg;
        segments[o + 10] = bb;
        segments[o + 11] = scale;
        segments[o + 12] = clamp01((float) (pathStart / c.totalRange));
        segments[o + 13] = clamp01((float) (pathEnd / c.totalRange));
        int flags = (inWater ? 1 : 0) | (inGlass ? 2 : 0)
                | (freeStart ? 4 : 0) | (freeEnd ? 8 : 0) | (filtered > rCap1 ? 16 : 0);
        segments[o + 14] = (float) flags;
        // The water depth slot is free in air. Keep the unfiltered radius
        // there so the shader can conserve flux at each sample, not just at the end.
        segments[o + 15] = filtered > rCap1 ? rCap1 : (float)pathStart;
        segmentCount++;
    }

    private void emitSplat(TraceContext c, double pHx, double pHy, double pHz,
                           double nx, double ny, double nz,
                           double dx, double dy, double dz,
                           float cr, float cg, float cb, float energy, float weight,
                           boolean inWater, double pathEnd) {
        if (!c.surfaceLightEnabled || splatCount >= MAX_SPLATS) {
            return;
        }
        int normalIndex = normalIndex(nx, ny, nz);
        double cosI = clamp(-(dx * nx + dy * ny + dz * nz), 0.0, 1.0);
        float ndotl = (float) Math.max(0.05, cosI);
        float uSurf = clamp01((float) (pathEnd / c.totalRange));
        double atten = (1.0 - uSurf) / (1.0 + 0.0016 * pathEnd * pathEnd);
        float coneR = crossSectionRadius(c, pathEnd);
        float splatRadius = Math.max(0.14f * c.radiusScale, 2.35f * coneR * c.invSqrtRays);
        if (c.diffusePath) splatRadius = Math.max(splatRadius, Math.min(3f, (float)pathEnd * .18f));
        if (c.panel != null && !c.diffusePath) {
            float spread = c.tanHalf * (float)pathEnd;
            float w = c.editor.width(), h = c.editor.height();
            double r = BeamProfile.panelRadius(c.u, c.v, w*.5, h*.5, spread);
            double hot = Math.exp(-r*r * (2.0 + 2.2*c.panel.focus()));
            double rim = 1 - smoothstep01(.46*c.panel.inner(), 1, r);
            weight *= (float)((.46 + (.49 + .25*c.panel.focus()) * hot) * rim)
                    * BeamProfile.panelWeight(w, h, spread, c.rayCount, splatRadius, true);
            atten = (1 - smoothstep01(0, 1, uSurf)) / (1 + .0016 * pathEnd * pathEnd);
        }
        float filtered = OpticalRaySampling.exitRadius(splatRadius, (float)(pathEnd - c.legStart),
                Math.min(.4f, c.tanHalf) * c.invSqrtRays, c.airBounce);
        if (filtered > splatRadius) {
            weight *= (splatRadius * splatRadius) / (filtered * filtered);
            splatRadius = filtered;
        }
        float scale = energy * weight * c.transmissionWeight * c.surfaceBrightness
                * ndotl * (float) atten;
        if (c.panel == null || c.diffusePath) scale /= SPLAT_NORM;
        if (scale <= 0.0f) {
            return;
        }
        int o = splatCount * SPLAT_STRIDE;
        splats[o] = (float) (pHx - eyeX);
        splats[o + 1] = (float) (pHy - eyeY);
        splats[o + 2] = (float) (pHz - eyeZ);
        splats[o + 3] = splatRadius;
        splats[o + 4] = clamp01(cr) * scale;
        splats[o + 5] = clamp01(cg) * scale;
        splats[o + 6] = clamp01(cb) * scale;
        int enc = (normalIndex & 7) | (inWater ? 8 : 0);
        // A circular shaft projects to an ellipse on an oblique receiver.
        // Only the secondary editor spot path uses the extended RGBA32F flag.
        // Low four bits remain the face and medium. Short radius and flux
        // stay unchanged in the record, the shader normalizes per unit area.
        if (!inWater && !c.diffusePath && c.editor != null
                && c.editor.kind() == EditorOptics.Kind.SPOT) {
            double stretch = Math.min(3.5, 1.0 / Math.max(cosI, 0.05));
            int stretchCode = (int) Math.round((stretch - 1.0) * 256.0);
            if (stretchCode != 0) {
                // Local axes on X, Y and Z faces respectively: YZ, XZ, XY.
                double a = normalIndex < 2 ? dy : dx;
                double b = normalIndex < 4 ? dz : dy;
                int angleCode = (int) Math.round(Math.atan2(b, a) * 256.0 / Math.PI) & 255;
                enc |= (angleCode << 4) | (stretchCode << 12);
            }
        }
        splats[o + 7] = (float) enc;
        splatCount++;
        if (inWater) {
            debugWaterSplats++;
        }
    }

    private static int normalIndex(double nx, double ny, double nz) {
        double ax = Math.abs(nx);
        double ay = Math.abs(ny);
        double az = Math.abs(nz);
        if (ax >= ay && ax >= az) {
            return nx >= 0.0 ? 0 : 1;
        }
        if (ay >= az) {
            return ny >= 0.0 ? 2 : 3;
        }
        return nz >= 0.0 ? 4 : 5;
    }

    // ==================================================================
    // CPU block / micro-voxel helpers
    // ==================================================================

    private static int blockCode(ClientLevel level, GpuVoxelGrid grid,
                                 int x, int y, int z) {
        if (grid != null) {
            int value = grid.blockCodeAt(level, x, y, z);
            return value >= 2 && value <= 19 && !IrisAddonConfig.beamRefractionEnabled() ? 0 : value;
        }
        return 0;
    }

    private final BlockPos.MutableBlockPos scratchPos = new BlockPos.MutableBlockPos();

    private BlockPos.MutableBlockPos tracePosSet(int x, int y, int z) {
        scratchPos.set(x, y, z);
        return scratchPos;
    }

    private static boolean reflective(BlockState state) {
        return IrisAddonConfig.reflection() && (LabMaterials.candidate(state)
                || ((!IrisAddonConfig.pbr() || IrisAddonConfig.fallback())
                && BeamRefractionHelper.specularProps(state.getBlock()).reflectivity() > 0));
    }

    private static final class SpecularInfo {
        static final SpecularInfo NONE = new SpecularInfo(0.0f, 1.0f, 1.0f, 1.0f);
        final float reflectivity;
        final float tintR;
        final float tintG;
        final float tintB;

        SpecularInfo(float reflectivity, float tintR, float tintG, float tintB) {
            this.reflectivity = reflectivity;
            this.tintR = tintR;
            this.tintG = tintG;
            this.tintB = tintB;
        }
    }

    private static SpecularInfo specularInfo(BeamRefractionHelper.SpecularProps props) {
        if (props == null) {
            return SpecularInfo.NONE;
        }
        return new SpecularInfo(props.reflectivity(), props.tintR(), props.tintG(), props.tintB());
    }

    private static double waterSurfaceT(ClientLevel level, int x, int y, int z,
                                        double oy, double dy, double maxT) {
        if (Math.abs(dy) < 1.0e-9) {
            return -1.0;
        }
        try {
            BlockState state = level.getBlockState(new BlockPos(x, y, z));
            float fluidHeight = state.getFluidState().getOwnHeight();
            if (!(fluidHeight > 0.0f) || !Float.isFinite(fluidHeight)) {
                return -1.0;
            }
            fluidHeight = Math.max(0.125f, Math.min(1.0f, fluidHeight));
            double targetY = y + fluidHeight;
            double t = (targetY - oy) / dy;
            if (t > 0.0 && t <= maxT + 1.0e-6) {
                return t;
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return -1.0;
    }

    void reset() {
        probes.clear();
        beamCache.clear();
        cachedLevel = null;
        segmentCount = 0;
        splatCount = 0;
    }
}
