package dev.mcoo.irisaddon;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.joml.Vector3f;
import org.joml.Vector4f;

/**
 * v1.10.0 光束折射扩展器（零 Iris / 零外部模组依赖）。
 *
 * <p>在 {@link VolumetricBeamRenderer#render} 烘焙前对每个主光锥沿中心轴做一次 voxel DDA
 * （最多 {@value #MAX_AXIS_STEPS} 步），探测首个介质界面并严格按斯涅尔定律拆分：</p>
 * <ul>
 *   <li><b>空气 → 水</b>（n=1.00 → 1.333）：主光锥裁剪在水面空气侧，生成向法线压缩的
 *       水下次级光锥（标记 {@code underwater=true}）；掠射角再生成克制的菲涅尔反射光锥；</li>
 *   <li><b>水 → 空气</b>（n=1.333 → 1.00，水下灯）：小于临界角（48.6°）向外折射出水面，
 *       大于临界角发生全内反射（TIR）折回水下；</li>
 *   <li><b>空气 → 棱角玻璃 → 空气</b>（n=1.50）：入射面与出射面不平行时生成双折射偏转的
 *       次级光锥，并以红/蓝两组 IOR（1.488 / 1.512）给出极细腻的棱镜微色散。</li>
 * </ul>
 *
 * <p>主光锥与所有次级光锥都用世界空间裁剪平面（{@code dot(pWorld, n) + d >= 0}）在界面处
 * 精确拼接，并留 {@value #SURFACE_OVERLAP} 格重叠羽化避免缝隙；每个主光锥最多扩展为 3 束
 * （主 + 最多 2 个子光锥），总绘制数绝不超过 {@code candidates.size() * 3}。</p>
 */
public final class BeamRefractionHelper {
    private static final int MAX_AXIS_STEPS = 128;
    private static final float IOR_AIR = 1.0f;
    private static final float IOR_WATER = 1.333f;
    private static final float IOR_GLASS = 1.50f;
    private static final double DISPERSION_RED_IOR = 1.488;
    private static final double DISPERSION_BLUE_IOR = 1.512;
    private static final float SURFACE_OVERLAP = 0.03f;
    private static final double MIN_INCIDENCE_DEG = 20.0;
    private static final double MIN_FRESNEL = 0.04;
    private static final int CODE_AIR = 0;
    private static final int CODE_OPAQUE = 1;
    private static final int CODE_WATER = 19;

    private static final Map<Block, Byte> GLASS_CACHE = new ConcurrentHashMap<>();

    private enum TraceType {
        AIR_TO_WATER,
        WATER_TO_AIR,
        GLASS_PRISM
    }

    private record AxisTrace(TraceType type,
                             double hitDist,
                             double exitDist,
                             Vector3f point,
                             Vector3f exitPoint,
                             Vector3f normalIncident,
                             Vector3f exitNormal,
                             float tintR, float tintG, float tintB) {
    }

    private record PrismResult(Vector3f direction, float tanHalf, boolean tir) {
    }

    private BeamRefractionHelper() {
    }

    /**
     * 扩展本帧候选光束。关闭折射或世界为空时原样返回 {@code candidates}（零分配）。
     */
    public static List<VolumetricBeam> expandCandidates(List<VolumetricBeam> candidates,
                                                         ClientLevel level) {
        if (!IrisAddonConfig.beamRefractionEnabled() || level == null
                || candidates == null || candidates.isEmpty()) {
            return candidates;
        }
        int maxTotal = candidates.size() * 3;
        List<VolumetricBeam> expanded = new ArrayList<>(Math.min(maxTotal, candidates.size() + 8));
        for (VolumetricBeam beam : candidates) {
            if (beam == null) {
                continue;
            }
            float brightness = beam.brightness();
            if (!(brightness > 0.0f) || !Float.isFinite(brightness)) {
                addCapped(expanded, beam, maxTotal);
                continue;
            }
            expandBeam(beam, level, expanded, maxTotal);
        }
        return expanded;
    }

    private static void expandBeam(VolumetricBeam beam, ClientLevel level,
                                   List<VolumetricBeam> out, int maxTotal) {
        AxisTrace trace = traceAxis(beam, level);
        if (trace == null) {
            addCapped(out, beam, maxTotal);
            return;
        }
        switch (trace.type()) {
            case AIR_TO_WATER -> expandAirToWater(beam, trace, out, maxTotal);
            case WATER_TO_AIR -> expandWaterToAir(beam, trace, out, maxTotal);
            case GLASS_PRISM -> expandGlassPrism(beam, trace, out, maxTotal);
        }
    }

    // ------------------------------------------------------------------
    // Snell's Law expansion per medium transition
    // ------------------------------------------------------------------

    private static void expandAirToWater(VolumetricBeam beam, AxisTrace trace,
                                         List<VolumetricBeam> out, int maxTotal) {
        Vector3f incident = new Vector3f(beam.axis()).normalize();
        Vector3f normal = trace.normalIncident();
        double cosI = clamp(-incident.dot(normal), 0.0, 1.0);
        double eta = IOR_AIR / IOR_WATER;
        double sinT2 = eta * eta * (1.0 - cosI * cosI);
        if (sinT2 >= 1.0) {
            addCapped(out, beam, maxTotal);
            return;
        }
        double cosT = Math.sqrt(Math.max(0.0, 1.0 - sinT2));
        Vector3f refractedDir = refract(incident, normal, eta, cosI, cosT);
        double fresnel = fresnel(IOR_AIR, IOR_WATER, cosI, cosT);

        float tanHalf = beam.tanHalf();
        float mouthRadius = Math.max(0.001f, tanHalf * (float) (trace.hitDist() - beam.startOffset()));
        //
        float remainingRange = Math.max(1.0f, (float) (beam.range() - trace.hitDist()));
        double compression = cosI / ((double) (IOR_WATER / IOR_AIR) * cosT);
        float tanHalf2 = (float) clamp(tanHalf * compression, 0.03, 2.5);
        float startOffset2 = -mouthRadius / tanHalf2;
        float angleDeg2 = angleDegFromTanHalf(tanHalf2);
        float baseR = clamp01(beam.baseR() * trace.tintR());
        float baseG = clamp01(beam.baseG() * trace.tintG());
        float baseB = clamp01(beam.baseB() * trace.tintB());

        Vector4f airSide = clipPlane(trace.point(), normal, SURFACE_OVERLAP);
        addCapped(out, withClip(beam, airSide), maxTotal);

        VolumetricBeam refracted = new VolumetricBeam(
                trace.point().x, trace.point().y, trace.point().z,
                refractedDir, remainingRange, angleDeg2, startOffset2,
                baseR, baseG, baseB,
                beam.brightness() * (float) Math.max(0.0, 1.0 - fresnel),
                null, beam.ignoreRootEntityId(), true,
                clipPlane(trace.point(), new Vector3f(normal).negate(), SURFACE_OVERLAP));
        addCapped(out, refracted, maxTotal);

        double incidenceDeg = Math.toDegrees(Math.acos(clamp(cosI, 0.0, 1.0)));
        if (incidenceDeg > MIN_INCIDENCE_DEG && fresnel > MIN_FRESNEL) {
            Vector3f reflectDir = reflect(incident, normal);
            float reflectedRange = Math.min(remainingRange, 28.0f);
            float tanHalfRefl = Math.max(0.03f, Math.min(tanHalf, 2.5f));
            float startOffsetRefl = -mouthRadius / tanHalfRefl;
            float reflectedBrightness = beam.brightness()
                    * clamp((float) (fresnel * 0.85), 0.04f, 0.45f);
            VolumetricBeam reflected = new VolumetricBeam(
                    trace.point().x, trace.point().y, trace.point().z,
                    reflectDir, reflectedRange, angleDegFromTanHalf(tanHalfRefl), startOffsetRefl,
                    baseR, baseG, baseB, reflectedBrightness,
                    null, beam.ignoreRootEntityId(), false,
                    clipPlane(trace.point(), normal, SURFACE_OVERLAP));
            addCapped(out, reflected, maxTotal);
        }
    }

    private static void expandWaterToAir(VolumetricBeam beam, AxisTrace trace,
                                         List<VolumetricBeam> out, int maxTotal) {
        Vector3f incident = new Vector3f(beam.axis()).normalize();
        Vector3f normal = trace.normalIncident();
        double cosI = clamp(-incident.dot(normal), 0.0, 1.0);
        double eta = IOR_WATER / IOR_AIR;
        double sinT2 = eta * eta * (1.0 - cosI * cosI);

        float tanHalf = beam.tanHalf();
        float mouthRadius = Math.max(0.001f, tanHalf * (float) (trace.hitDist() - beam.startOffset()));
        float remainingRange = Math.max(1.0f, (float) (beam.range() - trace.hitDist()));
        float baseR = clamp01(beam.baseR() * trace.tintR());
        float baseG = clamp01(beam.baseG() * trace.tintG());
        float baseB = clamp01(beam.baseB() * trace.tintB());

        // Incident medium is water: keep the water side of the interface plane.
        Vector4f waterSide = clipPlane(trace.point(), normal, SURFACE_OVERLAP);
        addCapped(out, withClip(beam, waterSide), maxTotal);

        if (sinT2 >= 1.0) {
            // Total internal reflection: bounce back down into the water.
            Vector3f reflectDir = reflect(incident, normal);
            float tanHalfRefl = Math.max(0.03f, Math.min(tanHalf, 2.5f));
            float startOffsetRefl = -mouthRadius / tanHalfRefl;
            VolumetricBeam tir = new VolumetricBeam(
                    trace.point().x, trace.point().y, trace.point().z,
                    reflectDir, remainingRange, angleDegFromTanHalf(tanHalfRefl), startOffsetRefl,
                    baseR, baseG, baseB, beam.brightness() * 0.82f,
                    null, beam.ignoreRootEntityId(), true, waterSide);
            addCapped(out, tir, maxTotal);
            return;
        }

        double cosT = Math.sqrt(Math.max(0.0, 1.0 - sinT2));
        Vector3f refractedDir = refract(incident, normal, eta, cosI, cosT);
        double widening = cosI / ((double) (IOR_AIR / IOR_WATER) * cosT);
        float tanHalf2 = (float) clamp(tanHalf * widening, 0.03, 2.5);
        float startOffset2 = -mouthRadius / tanHalf2;
        float angleDeg2 = angleDegFromTanHalf(tanHalf2);
        double fresnel = fresnel(IOR_WATER, IOR_AIR, cosI, cosT);
        VolumetricBeam airCone = new VolumetricBeam(
                trace.point().x, trace.point().y, trace.point().z,
                refractedDir, remainingRange, angleDeg2, startOffset2,
                baseR, baseG, baseB,
                beam.brightness() * (float) Math.max(0.0, 1.0 - fresnel),
                null, beam.ignoreRootEntityId(), false,
                clipPlane(trace.point(), new Vector3f(normal).negate(), SURFACE_OVERLAP));
        addCapped(out, airCone, maxTotal);
    }

    private static void expandGlassPrism(VolumetricBeam beam, AxisTrace trace,
                                         List<VolumetricBeam> out, int maxTotal) {
        Vector3f incident = new Vector3f(beam.axis()).normalize();
        Vector3f normalIn = trace.normalIncident();
        Vector3f normalOut = trace.exitNormal();
        float tanHalf = beam.tanHalf();
        float mouthRadius = Math.max(0.001f, tanHalf * (float) (trace.exitDist() - beam.startOffset()));
        float remainingRange = Math.max(1.0f, (float) (beam.range() - trace.exitDist()));
        float baseR = clamp01(beam.baseR() * trace.tintR());
        float baseG = clamp01(beam.baseG() * trace.tintG());
        float baseB = clamp01(beam.baseB() * trace.tintB());

        // Primary stops cleanly at the glass entry face (air side).
        addCapped(out, withClip(beam, clipPlane(trace.point(), normalIn, SURFACE_OVERLAP)), maxTotal);

        // Two extremely close spectral cones give a fine prism micro-dispersion.
        addPrismChild(beam, trace, incident, normalIn, normalOut, tanHalf, mouthRadius, remainingRange,
                baseR, baseG, baseB, DISPERSION_RED_IOR, 1.00f, 0.86f, 0.78f, out, maxTotal);
        addPrismChild(beam, trace, incident, normalIn, normalOut, tanHalf, mouthRadius, remainingRange,
                baseR, baseG, baseB, DISPERSION_BLUE_IOR, 0.78f, 0.90f, 1.00f, out, maxTotal);
    }

    private static void addPrismChild(VolumetricBeam beam, AxisTrace trace,
                                      Vector3f incident, Vector3f normalIn, Vector3f normalOut,
                                      float tanHalf, float mouthRadius, float remainingRange,
                                      float baseR, float baseG, float baseB,
                                      double ior, float colorR, float colorG, float colorB,
                                      List<VolumetricBeam> out, int maxTotal) {
        PrismResult result = traceThroughGlass(incident, normalIn, normalOut, tanHalf, ior);
        float tanHalf2 = Math.max(0.03f, Math.min(result.tanHalf(), 2.5f));
        float startOffset2 = -mouthRadius / tanHalf2;
        Vector4f clip = result.tir()
                ? clipPlane(trace.exitPoint(), new Vector3f(normalOut).negate(), SURFACE_OVERLAP)
                : clipPlane(trace.exitPoint(), normalOut, SURFACE_OVERLAP);
        VolumetricBeam child = new VolumetricBeam(
                trace.exitPoint().x, trace.exitPoint().y, trace.exitPoint().z,
                result.direction(), remainingRange, angleDegFromTanHalf(tanHalf2), startOffset2,
                clamp01(baseR * colorR), clamp01(baseG * colorG), clamp01(baseB * colorB),
                beam.brightness() * 0.52f, null, beam.ignoreRootEntityId(), false, clip);
        addCapped(out, child, maxTotal);
    }

    private static PrismResult traceThroughGlass(Vector3f incident, Vector3f normalIn,
                                                 Vector3f normalOut, double tanHalf, double ior) {
        double cosI1 = clamp(-incident.dot(normalIn), 0.0, 1.0);
        double eta1 = 1.0 / ior;
        double k1 = 1.0 - eta1 * eta1 * (1.0 - cosI1 * cosI1);
        if (k1 < 0.0) {
            return new PrismResult(new Vector3f(incident), (float) tanHalf, true);
        }
        double cosT1 = Math.sqrt(k1);
        Vector3f inside = refract(incident, normalIn, eta1, cosI1, cosT1);
        double factor1 = cosI1 / (ior * cosT1);

        Vector3f exitIncidentNormal = new Vector3f(normalOut).negate();
        double cosI2 = clamp(-inside.dot(exitIncidentNormal), 0.0, 1.0);
        double eta2 = ior;
        double k2 = 1.0 - eta2 * eta2 * (1.0 - cosI2 * cosI2);
        if (k2 < 0.0) {
            Vector3f reflected = reflect(inside, exitIncidentNormal);
            double tanRefl = clamp(tanHalf * factor1, 0.03, 2.5);
            return new PrismResult(reflected, (float) tanRefl, true);
        }
        double cosT2 = Math.sqrt(k2);
        Vector3f exitDir = refract(inside, exitIncidentNormal, eta2, cosI2, cosT2);
        double factor2 = cosI2 / ((1.0 / ior) * cosT2);
        double tanFinal = clamp(tanHalf * factor1 * factor2, 0.03, 2.5);
        return new PrismResult(exitDir, (float) tanFinal, false);
    }

    // ------------------------------------------------------------------
    // Axis voxel DDA (exact face normals, max 128 steps)
    // ------------------------------------------------------------------

    private static AxisTrace traceAxis(VolumetricBeam beam, ClientLevel level) {
        Vector3f axis = new Vector3f(beam.axis()).normalize();
        double ox = beam.originX();
        double oy = beam.originY();
        double oz = beam.originZ();
        double dx = axis.x;
        double dy = axis.y;
        double dz = axis.z;
        double range = Math.max(0.0, beam.range());
        if (range <= 0.0 || !(Math.abs(dx) + Math.abs(dy) + Math.abs(dz) > 0.0)) {
            return null;
        }

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int cellX = floorInt(ox);
        int cellY = floorInt(oy);
        int cellZ = floorInt(oz);
        int currentCode = cellCode(level, cellX, cellY, cellZ, pos);
        if (currentCode == CODE_OPAQUE) {
            return null;
        }
        if (currentCode >= 2 && currentCode <= 18) {
            // Lamp embedded in glass: no clean entry face to measure.
            return null;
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

        float tintR = 1.0f;
        float tintG = 1.0f;
        float tintB = 1.0f;
        boolean hasTint = false;
        int lastTintCode = -1;
        boolean insideGlass = false;
        double glassEnterDist = 0.0;
        Vector3f glassEntryPoint = null;
        Vector3f glassEntryNormal = null;

        for (int step = 0; step < MAX_AXIS_STEPS; step++) {
            if (currentCode >= 3 && currentCode <= 18) {
                // Beacon-style stained-glass tint accumulation along the axis.
                float[] dye = dyeRgb(currentCode);
                if (!hasTint) {
                    tintR = dye[0];
                    tintG = dye[1];
                    tintB = dye[2];
                    hasTint = true;
                    lastTintCode = currentCode;
                } else if (currentCode != lastTintCode) {
                    tintR = 0.5f * (tintR + dye[0]);
                    tintG = 0.5f * (tintG + dye[1]);
                    tintB = 0.5f * (tintB + dye[2]);
                    lastTintCode = currentCode;
                }
            }

            double tNext = Math.min(tMaxX, Math.min(tMaxY, tMaxZ));
            if (Double.isNaN(tNext) || tNext > range) {
                break;
            }
            if (tNext < 0.0) {
                tNext = 0.0;
            }

            int axisIndex;
            double stepSign;
            if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
                axisIndex = 0;
                cellX += stepX;
                tMaxX += tDeltaX;
                stepSign = stepX;
            } else if (tMaxY <= tMaxZ) {
                axisIndex = 1;
                cellY += stepY;
                tMaxY += tDeltaY;
                stepSign = stepY;
            } else {
                axisIndex = 2;
                cellZ += stepZ;
                tMaxZ += tDeltaZ;
                stepSign = stepZ;
            }

            int nextCode = cellCode(level, cellX, cellY, cellZ, pos);
            double hx = ox + dx * tNext;
            double hy = oy + dy * tNext;
            double hz = oz + dz * tNext;
            Vector3f normalIncident;
            if (axisIndex == 0) {
                normalIncident = new Vector3f((float) -stepSign, 0.0f, 0.0f);
            } else if (axisIndex == 1) {
                normalIncident = new Vector3f(0.0f, (float) -stepSign, 0.0f);
            } else {
                normalIncident = new Vector3f(0.0f, 0.0f, (float) -stepSign);
            }
            Vector3f outwardNormal = new Vector3f(normalIncident).negate();
            Vector3f hitPoint = new Vector3f((float) hx, (float) hy, (float) hz);

            if (!insideGlass) {
                if (currentCode == CODE_AIR) {
                    if (nextCode == CODE_WATER) {
                        return new AxisTrace(TraceType.AIR_TO_WATER, tNext, 0.0,
                                hitPoint, null, normalIncident, null, tintR, tintG, tintB);
                    }
                    if (nextCode == CODE_AIR) {
                        continue;
                    }
                    if (nextCode == CODE_OPAQUE) {
                        break;
                    }
                    if (nextCode >= 2 && nextCode <= 18) {
                        insideGlass = true;
                        glassEnterDist = tNext;
                        glassEntryPoint = hitPoint;
                        glassEntryNormal = normalIncident;
                        currentCode = nextCode;
                        continue;
                    }
                    currentCode = nextCode;
                    continue;
                }
                if (currentCode == CODE_WATER) {
                    if (nextCode == CODE_AIR) {
                        return new AxisTrace(TraceType.WATER_TO_AIR, tNext, 0.0,
                                hitPoint, null, normalIncident, null, tintR, tintG, tintB);
                    }
                    if (nextCode == CODE_OPAQUE) {
                        break;
                    }
                    if (nextCode >= 2 && nextCode <= 18) {
                        // Water directly against glass: no clean water->air interface.
                        break;
                    }
                    currentCode = nextCode;
                    continue;
                }
            } else {
                // Currently inside glass; stay glass, exit into air, or stop.
                if (nextCode >= 2 && nextCode <= 18) {
                    currentCode = nextCode;
                    continue;
                }
                if (nextCode == CODE_AIR) {
                    double dot = glassEntryNormal != null ? glassEntryNormal.dot(outwardNormal) : -1.0;
                    if (dot > -0.5) {
                        return new AxisTrace(TraceType.GLASS_PRISM, glassEnterDist, tNext,
                                glassEntryPoint, hitPoint, glassEntryNormal, outwardNormal,
                                tintR, tintG, tintB);
                    }
                    // Parallel faces (thick glass wall): primary continues; GPU DDA handles
                    // the lateral shift while stained tint stays accumulated for later water.
                    insideGlass = false;
                    currentCode = CODE_AIR;
                    continue;
                }
                break;
            }
        }
        return null;
    }

    private static int cellCode(ClientLevel level, int x, int y, int z, BlockPos.MutableBlockPos pos) {
        pos.set(x, y, z);
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) {
            return CODE_AIR;
        }
        byte glass = glassCode(state.getBlock());
        if (glass != 0) {
            return glass & 0xFF;
        }
        VoxelShape shape = state.getCollisionShape(level, pos);
        if (shape.isEmpty()) {
            if (!state.getFluidState().isEmpty()) {
                return state.getFluidState().is(FluidTags.WATER) ? CODE_WATER : CODE_OPAQUE;
            }
            return CODE_AIR;
        }
        return CODE_OPAQUE;
    }

    /** 与 {@link GpuVoxelGrid} 完全一致的玻璃分类：0 非玻璃、2 无色、3..18 染色。 */
    private static byte glassCode(Block block) {
        Byte cached = GLASS_CACHE.get(block);
        if (cached != null) {
            return cached;
        }
        byte code = classifyGlass(block);
        GLASS_CACHE.put(block, code);
        return code;
    }

    private static byte classifyGlass(Block block) {
        Identifier id = BuiltInRegistries.BLOCK.getKey(block);
        if (id == null || !Identifier.DEFAULT_NAMESPACE.equals(id.getNamespace())) {
            return 0;
        }
        String path = id.getPath();
        if (path.equals("tinted_glass")) {
            return 0;
        }
        if (path.equals("glass") || path.equals("glass_pane")) {
            return 2;
        }
        if (path.endsWith("_stained_glass") || path.endsWith("_stained_glass_pane")) {
            int split = path.indexOf("_stained_");
            DyeColor dye = DyeColor.byName(path.substring(0, split), DyeColor.WHITE);
            return (byte) (3 + (dye.getId() & 0x0F));
        }
        return 0;
    }

    private static float[] dyeRgb(int code) {
        DyeColor dye = DyeColor.byId(code - 3);
        if (dye == null) {
            return new float[]{1.0f, 1.0f, 1.0f};
        }
        int color = dye.getTextureDiffuseColor();
        return new float[]{
                ((color >> 16) & 0xFF) / 255.0f,
                ((color >> 8) & 0xFF) / 255.0f,
                (color & 0xFF) / 255.0f
        };
    }

    // ------------------------------------------------------------------
    // Optics math & beam construction helpers
    // ------------------------------------------------------------------

    private static Vector3f refract(Vector3f incident, Vector3f normalFacingIncident,
                                    double eta, double cosI, double cosT) {
        double scalar = eta * cosI - cosT;
        Vector3f out = new Vector3f(incident).mul((float) eta);
        out.x += (float) (scalar * normalFacingIncident.x);
        out.y += (float) (scalar * normalFacingIncident.y);
        out.z += (float) (scalar * normalFacingIncident.z);
        if (!finite(out) || out.lengthSquared() < 1.0e-12f) {
            return new Vector3f(incident);
        }
        return out.normalize();
    }

    private static Vector3f reflect(Vector3f incident, Vector3f normal) {
        float d = 2.0f * incident.dot(normal);
        Vector3f out = new Vector3f(
                incident.x - d * normal.x,
                incident.y - d * normal.y,
                incident.z - d * normal.z);
        if (!finite(out) || out.lengthSquared() < 1.0e-12f) {
            return new Vector3f(incident);
        }
        return out.normalize();
    }

    private static double fresnel(double n1, double n2, double cosI, double cosT) {
        double rsDen = n1 * cosI + n2 * cosT;
        double rpDen = n2 * cosI + n1 * cosT;
        double rs = rsDen > 1.0e-9 ? (n1 * cosI - n2 * cosT) / rsDen : 0.0;
        double rp = rpDen > 1.0e-9 ? (n2 * cosI - n1 * cosT) / rpDen : 0.0;
        return Math.max(0.0, Math.min(1.0, 0.5 * (rs * rs + rp * rp)));
    }

    /**
     * 世界空间裁剪平面：{@code dot(pWorld, n) + d >= 0}，即保留法线 {@code n} 指向的一侧，
     * 并向另一侧多留 {@code overlap} 格羽化重叠。
     */
    private static Vector4f clipPlane(Vector3f point, Vector3f normalIntoKeptSide, float overlap) {
        float d = -(point.x * normalIntoKeptSide.x
                + point.y * normalIntoKeptSide.y
                + point.z * normalIntoKeptSide.z) + overlap;
        return new Vector4f(normalIntoKeptSide.x, normalIntoKeptSide.y,
                normalIntoKeptSide.z, d);
    }

    private static VolumetricBeam withClip(VolumetricBeam beam, Vector4f clip) {
        return new VolumetricBeam(
                beam.originX(), beam.originY(), beam.originZ(),
                beam.axis(), beam.range(), beam.angleDeg(), beam.startOffset(),
                beam.baseR(), beam.baseG(), beam.baseB(), beam.brightness(),
                beam.occlusion(), beam.ignoreRootEntityId(), beam.underwater(), clip);
    }

    private static boolean addCapped(List<VolumetricBeam> out, VolumetricBeam beam, int maxTotal) {
        if (out.size() >= maxTotal) {
            return false;
        }
        out.add(beam);
        return true;
    }

    private static float angleDegFromTanHalf(float tanHalf) {
        return (float) Math.toDegrees(2.0 * Math.atan(Math.max(0.001f, tanHalf)));
    }

    private static float clamp01(float value) {
        if (!Float.isFinite(value)) {
            return 0.0f;
        }
        return Math.max(0.0f, Math.min(1.0f, value));
    }

    private static double clamp(double value, double min, double max) {
        if (Double.isNaN(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }

    private static float clamp(float value, float min, float max) {
        if (Float.isNaN(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }

    private static boolean finite(Vector3f v) {
        return Float.isFinite(v.x) && Float.isFinite(v.y) && Float.isFinite(v.z);
    }

    private static int floorInt(double value) {
        int truncated = (int) value;
        return value < truncated ? truncated - 1 : truncated;
    }
}
