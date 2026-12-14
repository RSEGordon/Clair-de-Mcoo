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
 * v1.10.1 光束折射扩展器（零 Iris / 零外部模组依赖）。
 *
 * <p>在 {@link VolumetricBeamRenderer#render} 烘焙前对每个主光锥沿中心轴做一次 voxel DDA
 * （最多 {@value #MAX_AXIS_STEPS} 步），探测首个介质界面并严格按斯涅尔定律拆分：</p>
 * <ul>
 *   <li><b>空气 → 水</b>（n=1.00 → 1.333）：主光锥裁剪在水面空气侧，生成自然收束、
 *       在入射面拉伸成椭圆截面的水下次级光锥（标记 {@code underwater=true}），掠射角再生成
 *       可见的菲涅尔反射光锥；</li>
 *   <li><b>水 → 空气</b>（n=1.333 → 1.00，水下灯）：小于临界角（48.6°）向外折射出水面，
 *       大于临界角发生全内反射（TIR）折回水下；</li>
 *   <li><b>空气 → 玻璃 → 空气 / 水</b>（n=1.50）：沿真实斯涅尔折射后的内部光线逐格 DDA
 *       穿过玻璃（累计染色玻璃 Beacon 混色），平行厚玻璃壁输出横向斯涅尔位移的出射光束、
 *       玻璃前表面输出菲涅尔反射光锥；非平行棱镜 / 拐角输出真实偏折（含 TIR 弹射）与
 *       可见的红/蓝棱镜色散。</li>
 * </ul>
 *
 * <p>主光锥与所有次级光锥都用世界空间裁剪平面（{@code dot(pWorld, n) + d >= 0}）在界面处
 * 精确拼接，并留 {@value #SURFACE_OVERLAP} 格重叠羽化避免缝隙；每个主光锥最多扩展为 6 束，
 * 总绘制数绝不超过 {@code candidates.size() * 6}。所有次级光锥携带原始灯程
 * {@code axialPathOffset/totalRange/normOverride/aspectY/sideHint}，跨界面亮度零跳变。</p>
 *
 * <p>v1.10.2：水面交叉点对齐实际渲染液面高度 {@code cellY + fluidState.getOwnHeight()}；
 * 玻璃内部折射光束（平行厚玻璃壁、棱镜初始段与每次 TIR 弹射段、玻璃→水）都会显式发射
 * {@code glassInterior=true} 且带第二裁剪平面 {@code clipPlane2} 的内部光锥，使光在玻璃
 * 内部 100% 连续可见。</p>
 */
public final class BeamRefractionHelper {
    private static final int MAX_AXIS_STEPS = 128;
    private static final int MAX_GLASS_STEPS = 32;
    private static final float IOR_AIR = 1.0f;
    private static final float IOR_WATER = 1.333f;
    private static final float IOR_GLASS = 1.50f;
    private static final float DISPERSION_RED_IOR = 1.43f;
    private static final float DISPERSION_BLUE_IOR = 1.58f;
    private static final float SURFACE_OVERLAP = 0.03f;
    private static final double MIN_INCIDENCE_DEG = 20.0;
    private static final double MIN_FRESNEL = 0.035;
    private static final double GLASS_MIN_INCIDENCE_DEG = 8.0;
    private static final double GLASS_MIN_REFLECT_INCIDENCE_DEG = 18.0;
    private static final int CODE_AIR = 0;
    private static final int CODE_OPAQUE = 1;
    private static final int CODE_WATER = 19;

    private static final Map<Block, Byte> GLASS_CACHE = new ConcurrentHashMap<>();

    private enum TraceType {
        AIR_TO_WATER,
        WATER_TO_AIR,
        GLASS_TRANSITION
    }

    private record AxisTrace(TraceType type,
                             double hitDist,
                             double exitDist,
                             Vector3f point,
                             Vector3f exitPoint,
                             Vector3f normalIncident,
                             Vector3f exitNormal,
                             float tintR, float tintG, float tintB,
                             int exitCode) {
    }

    private record GlassPath(float distFromStart,
                             Vector3f exitPoint,
                             Vector3f exitNormal,
                             int nextCode,
                             float tintR, float tintG, float tintB) {
    }

    private record PrismResult(Vector3f direction, float tanHalf, boolean tir, float aspectY) {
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
        int maxTotal = candidates.size() * 6;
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
        float tanHalf = beam.tanHalf();
        float primaryNorm = Math.max(0.45f, tanHalf * 2.5f + 0.35f);
        switch (trace.type()) {
            case AIR_TO_WATER -> expandAirToWater(beam, trace, primaryNorm, out, maxTotal);
            case WATER_TO_AIR -> expandWaterToAir(beam, trace, primaryNorm, out, maxTotal);
            case GLASS_TRANSITION -> expandGlassTransition(beam, trace, level, primaryNorm, out, maxTotal);
        }
    }

    // ------------------------------------------------------------------
    // Snell's Law expansion per medium transition
    // ------------------------------------------------------------------

    private static void expandAirToWater(VolumetricBeam beam, AxisTrace trace, float primaryNorm,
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
        Vector3f sideHint = safeCross(incident, normal, beam);

        float tanHalf = beam.tanHalf();
        double hitDist = trace.hitDist();
        float mouthRadius = Math.max(0.001f, tanHalf * (float) (hitDist - beam.startOffset()));
        float remainingRange = Math.max(1.0f, (float) (beam.range() - hitDist));
        float tanHalf2 = clamp(tanHalf / IOR_WATER, 0.04f, 2.0f);
        float startOffset2 = -mouthRadius / tanHalf2;
        float angleDeg2 = angleDegFromTanHalf(tanHalf2);
        float aspectY = clamp((float) (cosT / Math.max(cosI, 0.22)), 0.45f, 3.2f);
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
                clipPlane(trace.point(), new Vector3f(normal).negate(), SURFACE_OVERLAP),
                (float) hitDist, beam.range(), primaryNorm, aspectY, sideHint);
        addCapped(out, refracted, maxTotal);

        double incidenceDeg = Math.toDegrees(Math.acos(clamp(cosI, 0.0, 1.0)));
        if (incidenceDeg > MIN_INCIDENCE_DEG && fresnel > MIN_FRESNEL) {
            Vector3f reflectDir = reflect(incident, normal);
            float tanHalfRefl = Math.max(0.03f, Math.min(tanHalf, 2.5f));
            float startOffsetRefl = -mouthRadius / tanHalfRefl;
            float reflectedBrightness = beam.brightness()
                    * clamp((float) (fresnel * 1.15), 0.08f, 0.55f);
            VolumetricBeam reflected = new VolumetricBeam(
                    trace.point().x, trace.point().y, trace.point().z,
                    reflectDir, remainingRange, angleDegFromTanHalf(tanHalfRefl), startOffsetRefl,
                    baseR, baseG, baseB, reflectedBrightness,
                    null, beam.ignoreRootEntityId(), false, airSide,
                    (float) hitDist, beam.range(), primaryNorm, 1.0f, sideHint);
            addCapped(out, reflected, maxTotal);
        }
    }

    private static void expandWaterToAir(VolumetricBeam beam, AxisTrace trace, float primaryNorm,
                                         List<VolumetricBeam> out, int maxTotal) {
        Vector3f incident = new Vector3f(beam.axis()).normalize();
        Vector3f normal = trace.normalIncident();
        double cosI = clamp(-incident.dot(normal), 0.0, 1.0);
        double eta = IOR_WATER / IOR_AIR;
        double sinT2 = eta * eta * (1.0 - cosI * cosI);
        Vector3f sideHint = safeCross(incident, normal, beam);

        float tanHalf = beam.tanHalf();
        double hitDist = trace.hitDist();
        float mouthRadius = Math.max(0.001f, tanHalf * (float) (hitDist - beam.startOffset()));
        float remainingRange = Math.max(1.0f, (float) (beam.range() - hitDist));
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
                    baseR, baseG, baseB, beam.brightness() * 0.85f,
                    null, beam.ignoreRootEntityId(), true, waterSide,
                    (float) hitDist, beam.range(), primaryNorm, 1.0f, sideHint);
            addCapped(out, tir, maxTotal);
            return;
        }

        double cosT = Math.sqrt(Math.max(0.0, 1.0 - sinT2));
        Vector3f refractedDir = refract(incident, normal, eta, cosI, cosT);
        float tanHalf2 = clamp(tanHalf * IOR_WATER, 0.04f, 2.2f);
        float startOffset2 = -mouthRadius / tanHalf2;
        float angleDeg2 = angleDegFromTanHalf(tanHalf2);
        float aspectY = clamp((float) (cosT / Math.max(cosI, 0.22)), 0.35f, 1.5f);
        double fresnel = fresnel(IOR_WATER, IOR_AIR, cosI, cosT);
        VolumetricBeam airCone = new VolumetricBeam(
                trace.point().x, trace.point().y, trace.point().z,
                refractedDir, remainingRange, angleDeg2, startOffset2,
                baseR, baseG, baseB,
                beam.brightness() * (float) Math.max(0.0, 1.0 - fresnel),
                null, beam.ignoreRootEntityId(), false,
                clipPlane(trace.point(), new Vector3f(normal).negate(), SURFACE_OVERLAP),
                (float) hitDist, beam.range(), primaryNorm, aspectY, sideHint);
        addCapped(out, airCone, maxTotal);
    }

    // ------------------------------------------------------------------
    // Glass (n = 1.50): real internal DDA path, lateral shift, Fresnel & prisms
    // ------------------------------------------------------------------

    private static void expandGlassTransition(VolumetricBeam beam, AxisTrace trace, ClientLevel level,
                                              float primaryNorm, List<VolumetricBeam> out, int maxTotal) {
        Vector3f incident = new Vector3f(beam.axis()).normalize();
        Vector3f normalIn = trace.normalIncident();   // points toward entry air side
        Vector3f normalOut = trace.exitNormal();      // points into medium after exit
        float tanHalf = beam.tanHalf();
        double entryDist = trace.hitDist();
        double exitDist = trace.exitDist();
        double cosI1 = clamp(-incident.dot(normalIn), 0.0, 1.0);
        double incidenceDeg = Math.toDegrees(Math.acos(clamp(cosI1, 0.0, 1.0)));
        boolean parallel = normalIn.dot(normalOut) < -0.5f;
        if (incidenceDeg < GLASS_MIN_INCIDENCE_DEG && parallel) {
            // Normal incidence through a flat wall has zero refraction / shift.
            addCapped(out, beam, maxTotal);
            return;
        }
        double eta1 = IOR_AIR / IOR_GLASS;
        double sinT1Sq = eta1 * eta1 * (1.0 - cosI1 * cosI1);
        double cosT1 = Math.sqrt(Math.max(0.0, 1.0 - sinT1Sq));
        Vector3f insideDir = refract(incident, normalIn, eta1, cosI1, cosT1);
        double glassFresnel = fresnel(IOR_AIR, IOR_GLASS, cosI1, cosT1);

        float baseR = clamp01(beam.baseR() * trace.tintR());
        float baseG = clamp01(beam.baseG() * trace.tintG());
        float baseB = clamp01(beam.baseB() * trace.tintB());
        Vector3f sideHint = safeCross(incident, normalIn, beam);
        float remainingFromEntry = Math.max(1.0f, (float) (beam.range() - entryDist));
        float remainingFromExit = Math.max(1.0f, (float) (beam.range() - exitDist));
        float mouthRadiusEntry = Math.max(0.001f, tanHalf * (float) (entryDist - beam.startOffset()));
        float mouthRadiusExit = Math.max(0.001f, tanHalf * (float) (exitDist - beam.startOffset()));
        Vector4f entryAirSide = clipPlane(trace.point(), normalIn, SURFACE_OVERLAP);

        // 1. Primary stops cleanly at the glass entry face (air side).
        addCapped(out, withClip(beam, entryAirSide), maxTotal);

        // 2. Glass front-face Fresnel reflection (immediately visible on any oblique glass wall).
        if (incidenceDeg > GLASS_MIN_REFLECT_INCIDENCE_DEG) {
            Vector3f reflectDir = reflect(incident, normalIn);
            float startOffsetRefl = -mouthRadiusEntry / tanHalf;
            float reflBrightness = beam.brightness()
                    * clamp((float) (glassFresnel * 1.35), 0.12f, 0.58f);
            VolumetricBeam reflected = new VolumetricBeam(
                    trace.point().x, trace.point().y, trace.point().z,
                    reflectDir, remainingFromEntry, beam.angleDeg(), startOffsetRefl,
                    beam.baseR(), beam.baseG(), beam.baseB(), reflBrightness,
                    null, beam.ignoreRootEntityId(), false, entryAirSide,
                    (float) entryDist, beam.range(), primaryNorm, 1.0f, sideHint);
            addCapped(out, reflected, maxTotal);
        }

        int exitCode = trace.exitCode();
        // v1.10.2: internal refracted beam parameters shared by all glass paths. The beam
        // travels continuously inside the glass between its entry and exit faces.
        float tanHalfIn = clamp(tanHalf / IOR_GLASS, 0.03f, 2.0f);
        float aspectYIn = clamp((float) (cosT1 / Math.max(cosI1, 0.22)), 0.45f, 3.0f);
        float internalBrightness = (float) Math.max(0.0, 1.0 - glassFresnel) * 0.88f;
        float internalLength = (float) Math.max(0.0, exitDist - entryDist);
        if (exitCode == CODE_OPAQUE || exitCode >= 20) {
            emitGlassInternal(beam, trace.point(), insideDir, normalIn, trace.exitPoint(), normalOut,
                    tanHalfIn, aspectYIn, primaryNorm, baseR, baseG, baseB, internalBrightness,
                    internalLength, entryDist, mouthRadiusEntry, sideHint, out, maxTotal);
            return;
        }

        // 3. Case C — glass directly into water (aquarium).
        if (exitCode == CODE_WATER) {
            emitGlassInternal(beam, trace.point(), insideDir, normalIn, trace.exitPoint(), normalOut,
                    tanHalfIn, aspectYIn, primaryNorm, baseR, baseG, baseB, internalBrightness,
                    internalLength, entryDist, mouthRadiusEntry, sideHint, out, maxTotal);
            emitGlassToWater(beam, trace.exitPoint(), insideDir, normalOut, tanHalf, primaryNorm,
                    baseR, baseG, baseB, glassFresnel, exitDist, remainingFromExit,
                    mouthRadiusExit, sideHint, out, maxTotal);
            return;
        }

        // 4. Case A — parallel exit face (flat / thick glass wall): real lateral Snell shift.
        if (parallel) {
            emitGlassInternal(beam, trace.point(), insideDir, normalIn, trace.exitPoint(), normalOut,
                    tanHalfIn, aspectYIn, primaryNorm, baseR, baseG, baseB, internalBrightness,
                    internalLength, entryDist, mouthRadiusEntry, sideHint, out, maxTotal);
            float startOffsetExit = -mouthRadiusExit / tanHalf;
            Vector4f exitAirSide = clipPlane(trace.exitPoint(), normalOut, SURFACE_OVERLAP);
            VolumetricBeam exitBeam = new VolumetricBeam(
                    trace.exitPoint().x, trace.exitPoint().y, trace.exitPoint().z,
                    incident, remainingFromExit, beam.angleDeg(), startOffsetExit,
                    baseR, baseG, baseB,
                    beam.brightness() * (float) Math.max(0.0, 1.0 - glassFresnel),
                    null, beam.ignoreRootEntityId(), false, exitAirSide,
                    (float) exitDist, beam.range(), primaryNorm, 1.0f, sideHint);
            addCapped(out, exitBeam, maxTotal);
            return;
        }

        // 5. Case B — non-parallel exit face (glass corner / prism): sharp bend, TIR & dispersion.
        // The initial internal segment runs from the entry face to the first exit face; each
        // internal TIR bounce emits another internal segment from the bounce point to the next face.
        emitGlassInternal(beam, trace.point(), insideDir, normalIn, trace.exitPoint(), normalOut,
                tanHalfIn, aspectYIn, primaryNorm, baseR, baseG, baseB, internalBrightness,
                internalLength, entryDist, mouthRadiusEntry, sideHint, out, maxTotal);
        emitPrismExit(beam, trace, level, incident, insideDir, normalIn, normalOut, tanHalf,
                tanHalfIn, aspectYIn, internalBrightness,
                primaryNorm, baseR, baseG, baseB, glassFresnel, exitDist, remainingFromExit,
                mouthRadiusExit, sideHint, out, maxTotal);
    }

    private static void emitPrismExit(VolumetricBeam beam, AxisTrace trace, ClientLevel level,
                                      Vector3f incident, Vector3f insideDir, Vector3f normalIn,
                                      Vector3f normalOut, float tanHalf,
                                      float tanHalfIn, float aspectYIn, float internalBrightness,
                                      float primaryNorm,
                                      float baseR, float baseG, float baseB, double glassFresnel,
                                      double exitDist, float remaining, float mouthRadius,
                                      Vector3f sideHint, List<VolumetricBeam> out, int maxTotal) {
        Vector3f curInside = new Vector3f(insideDir);
        Vector3f curPoint = new Vector3f(trace.exitPoint());
        Vector3f curNormalOut = new Vector3f(normalOut);
        double curDist = exitDist;
        float curRemaining = remaining;
        float curMouthRadius = mouthRadius;
        float tintR = trace.tintR();
        float tintG = trace.tintG();
        float tintB = trace.tintB();
        boolean hadTir = false;

        for (int bounce = 0; bounce <= 3; bounce++) {
            double cosI2 = clamp(curInside.dot(curNormalOut), 0.0, 1.0);
            double etaOut = IOR_GLASS / IOR_AIR;
            double sinT2Sq = etaOut * etaOut * (1.0 - cosI2 * cosI2);
            if (sinT2Sq >= 1.0) {
                // Glass TIR: bounce off the exit face and step to the next face inside glass.
                hadTir = true;
                Vector3f tirDir = reflect(curInside, curNormalOut);
                Vector3f prevPoint = new Vector3f(curPoint);
                Vector3f prevNormalOut = new Vector3f(curNormalOut);
                float prevMouthRadius = curMouthRadius;
                double prevDist = curDist;
                GlassPath next = traceInsideGlass(level, curPoint, tirDir,
                        Math.max(0.1, beam.range() - curDist));
                if (next == null) {
                    emitFallbackTir(beam, curPoint, tirDir, curNormalOut, tanHalf, primaryNorm,
                            baseR, baseG, baseB, curDist, curRemaining, curMouthRadius,
                            sideHint, out, maxTotal);
                    return;
                }
                // v1.10.2: emit the visible internal beam segment for this TIR leg,
                // clipped between the bounce face and the next exit face (both glass sides).
                emitGlassInternal(beam, prevPoint, tirDir, prevNormalOut,
                        next.exitPoint(), next.exitNormal(),
                        tanHalfIn, aspectYIn, primaryNorm,
                        clamp01(baseR * next.tintR()), clamp01(baseG * next.tintG()),
                        clamp01(baseB * next.tintB()), internalBrightness,
                        next.distFromStart(), prevDist, prevMouthRadius,
                        safeCrossDir(tirDir, prevNormalOut, sideHint), out, maxTotal);
                curInside = tirDir;
                curPoint = next.exitPoint();
                curNormalOut = next.exitNormal();
                curDist += next.distFromStart();
                curRemaining = Math.max(1.0f, (float) (beam.range() - curDist));
                curMouthRadius = Math.max(0.001f, tanHalf * (float) (curDist - beam.startOffset()));
                tintR = clamp01(tintR * next.tintR());
                tintG = clamp01(tintG * next.tintG());
                tintB = clamp01(tintB * next.tintB());
                if (next.nextCode() == CODE_OPAQUE || next.nextCode() >= 20) {
                    return;
                }
                if (next.nextCode() == CODE_WATER) {
                    emitGlassToWater(beam, curPoint, curInside, curNormalOut, tanHalf, primaryNorm,
                            clamp01(baseR * tintR), clamp01(baseG * tintG), clamp01(baseB * tintB),
                            glassFresnel, curDist, curRemaining, curMouthRadius,
                            safeCrossDir(curInside, curNormalOut, sideHint), out, maxTotal);
                    return;
                }
                if (next.nextCode() != CODE_AIR) {
                    return;
                }
                continue;
            }

            // Refracts out of the prism face: emit two clean spectral dispersion cones.
            Vector3f exitSideHint = safeCrossDir(curInside, curNormalOut, sideHint);
            float r = clamp01(baseR * tintR);
            float g = clamp01(baseG * tintG);
            float b = clamp01(baseB * tintB);
            PrismResult red;
            PrismResult blue;
            if (!hadTir) {
                red = traceThroughGlass(incident, normalIn, curNormalOut, tanHalf, DISPERSION_RED_IOR);
                blue = traceThroughGlass(incident, normalIn, curNormalOut, tanHalf, DISPERSION_BLUE_IOR);
            } else {
                red = exitRefractFromInside(curInside, curNormalOut, tanHalf, DISPERSION_RED_IOR);
                blue = exitRefractFromInside(curInside, curNormalOut, tanHalf, DISPERSION_BLUE_IOR);
            }
            emitSpectralCone(beam, curPoint, curNormalOut, red, 1.00f, 0.72f, 0.55f,
                    r, g, b, primaryNorm, curDist, curRemaining, curMouthRadius,
                    exitSideHint, out, maxTotal);
            emitSpectralCone(beam, curPoint, curNormalOut, blue, 0.55f, 0.80f, 1.00f,
                    r, g, b, primaryNorm, curDist, curRemaining, curMouthRadius,
                    exitSideHint, out, maxTotal);
            return;
        }

        // Too many bounces: emit the current internal direction as a visible deflected beam.
        emitFallbackTir(beam, curPoint, curInside, curNormalOut, tanHalf, primaryNorm,
                baseR * tintR, baseG * tintG, baseB * tintB, curDist, curRemaining,
                curMouthRadius, sideHint, out, maxTotal);
    }

    private static void emitGlassToWater(VolumetricBeam beam, Vector3f point, Vector3f insideDir,
                                         Vector3f normalOut, float tanHalf, float primaryNorm,
                                         float baseR, float baseG, float baseB,
                                         double glassFresnel, double exitDist, float remaining,
                                         float mouthRadius, Vector3f sideHint,
                                         List<VolumetricBeam> out, int maxTotal) {
        Vector4f waterSide = clipPlane(point, normalOut, SURFACE_OVERLAP);
        Vector3f exitIncidentNormal = new Vector3f(normalOut).negate();
        double cosI2 = clamp(-insideDir.dot(exitIncidentNormal), 0.0, 1.0);
        double eta = IOR_GLASS / IOR_WATER;
        double sinT2Sq = eta * eta * (1.0 - cosI2 * cosI2);
        float tanHalf2 = clamp(tanHalf / IOR_WATER, 0.04f, 2.0f);
        Vector3f refractedDir;
        double cosT2;
        if (sinT2Sq >= 1.0) {
            // Physically unreachable for air-entered glass, but keep a safe fallback.
            refractedDir = reflect(insideDir, normalOut);
            cosT2 = cosI2;
        } else {
            cosT2 = Math.sqrt(Math.max(0.0, 1.0 - sinT2Sq));
            refractedDir = refract(insideDir, exitIncidentNormal, eta, cosI2, cosT2);
        }
        float aspectY = clamp((float) (cosT2 / Math.max(cosI2, 0.22)), 0.45f, 3.2f);
        float startOffset2 = -mouthRadius / tanHalf2;
        VolumetricBeam underwater = new VolumetricBeam(
                point.x, point.y, point.z, refractedDir, remaining,
                angleDegFromTanHalf(tanHalf2), startOffset2,
                baseR, baseG, baseB,
                beam.brightness() * (float) Math.max(0.0, 1.0 - glassFresnel),
                null, beam.ignoreRootEntityId(), true, waterSide,
                (float) exitDist, beam.range(), primaryNorm, aspectY,
                safeCrossDir(insideDir, normalOut, sideHint));
        addCapped(out, underwater, maxTotal);
    }

    /**
     * v1.10.2: Emit one visible refracted beam segment travelling INSIDE glass, clipped
     * between its start face (glass side of {@code startNormalOut}) and end face (glass
     * side of {@code endNormalOut}). Both planes keep the glass side of the interface.
     */
    private static void emitGlassInternal(VolumetricBeam beam,
                                          Vector3f startPoint, Vector3f direction,
                                          Vector3f startNormalOut, Vector3f endPoint,
                                          Vector3f endNormalOut,
                                          float tanHalfIn, float aspectYIn, float primaryNorm,
                                          float baseR, float baseG, float baseB,
                                          float brightnessScale, float pathLength,
                                          double pathOffset, float mouthRadius,
                                          Vector3f sideHint,
                                          List<VolumetricBeam> out, int maxTotal) {
        if (!(pathLength > 0.0f) || !(mouthRadius > 0.0f)) {
            return;
        }
        float tanIn = clamp(tanHalfIn, 0.03f, 2.0f);
        float aspectIn = clamp(aspectYIn, 0.45f, 3.0f);
        float startOffsetIn = -mouthRadius / tanIn;
        float range = Math.max(0.5f, pathLength + mouthRadius * aspectIn * 2.5f + 1.0f);
        Vector4f clipStart = clipPlane(startPoint,
                new Vector3f(startNormalOut).negate(), SURFACE_OVERLAP);
        Vector4f clipEnd = clipPlane(endPoint,
                new Vector3f(endNormalOut).negate(), SURFACE_OVERLAP);
        VolumetricBeam internal = new VolumetricBeam(
                startPoint.x, startPoint.y, startPoint.z,
                direction, range, angleDegFromTanHalf(tanIn), startOffsetIn,
                clamp01(baseR), clamp01(baseG), clamp01(baseB),
                beam.brightness() * Math.max(0.0f, brightnessScale),
                null, beam.ignoreRootEntityId(), false, clipStart,
                (float) Math.max(0.0, pathOffset), beam.range(), primaryNorm,
                aspectIn, sideHint, clipEnd, true);
        addCapped(out, internal, maxTotal);
    }

    private static void emitSpectralCone(VolumetricBeam beam, Vector3f point, Vector3f normalOut,
                                         PrismResult res, float colorR, float colorG, float colorB,
                                         float baseR, float baseG, float baseB, float primaryNorm,
                                         double exitDist, float remaining, float mouthRadius,
                                         Vector3f sideHint, List<VolumetricBeam> out, int maxTotal) {
        float tanHalf2 = clamp(res.tanHalf(), 0.03f, 2.5f);
        float startOffset2 = -mouthRadius / tanHalf2;
        Vector4f clip = res.tir()
                ? clipPlane(point, new Vector3f(normalOut).negate(), SURFACE_OVERLAP)
                : clipPlane(point, normalOut, SURFACE_OVERLAP);
        VolumetricBeam child = new VolumetricBeam(
                point.x, point.y, point.z, res.direction(), remaining,
                angleDegFromTanHalf(tanHalf2), startOffset2,
                clamp01(baseR * colorR), clamp01(baseG * colorG), clamp01(baseB * colorB),
                beam.brightness() * 0.62f, null, beam.ignoreRootEntityId(), false, clip,
                (float) exitDist, beam.range(), primaryNorm,
                clamp(res.aspectY(), 0.25f, 3.2f), sideHint);
        addCapped(out, child, maxTotal);
    }

    private static void emitFallbackTir(VolumetricBeam beam, Vector3f point, Vector3f dir,
                                        Vector3f normalOut, float tanHalf, float primaryNorm,
                                        float baseR, float baseG, float baseB,
                                        double exitDist, float remaining, float mouthRadius,
                                        Vector3f sideHint, List<VolumetricBeam> out, int maxTotal) {
        float tanHalf2 = Math.max(0.03f, Math.min(tanHalf, 2.5f));
        float startOffset2 = -mouthRadius / tanHalf2;
        Vector4f clip = clipPlane(point, new Vector3f(normalOut).negate(), SURFACE_OVERLAP);
        VolumetricBeam child = new VolumetricBeam(
                point.x, point.y, point.z, dir, remaining,
                angleDegFromTanHalf(tanHalf2), startOffset2,
                clamp01(baseR), clamp01(baseG), clamp01(baseB),
                beam.brightness() * 0.55f, null, beam.ignoreRootEntityId(), false, clip,
                (float) exitDist, beam.range(), primaryNorm, 1.0f, sideHint);
        addCapped(out, child, maxTotal);
    }

    private static PrismResult traceThroughGlass(Vector3f incident, Vector3f normalIn,
                                                 Vector3f normalOut, double tanHalf, double ior) {
        double cosI1 = clamp(-incident.dot(normalIn), 0.0, 1.0);
        double eta1 = 1.0 / ior;
        double k1 = 1.0 - eta1 * eta1 * (1.0 - cosI1 * cosI1);
        if (k1 < 0.0) {
            return new PrismResult(new Vector3f(incident), (float) tanHalf, true, 1.0f);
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
            return new PrismResult(reflected, (float) tanRefl, true, 1.0f);
        }
        double cosT2 = Math.sqrt(k2);
        Vector3f exitDir = refract(inside, exitIncidentNormal, eta2, cosI2, cosT2);
        double factor2 = cosI2 / ((1.0 / ior) * cosT2);
        double tanFinal = clamp(tanHalf * factor1 * factor2, 0.03, 2.5);
        float aspectY = clamp((float) (cosT2 / Math.max(cosI2, 0.22)), 0.45f, 3.2f);
        return new PrismResult(exitDir, (float) tanFinal, false, aspectY);
    }

    private static PrismResult exitRefractFromInside(Vector3f insideDir, Vector3f normalOut,
                                                     double tanHalf, double ior) {
        Vector3f exitIncidentNormal = new Vector3f(normalOut).negate();
        double cosI2 = clamp(-insideDir.dot(exitIncidentNormal), 0.0, 1.0);
        double eta = ior;
        double k = 1.0 - eta * eta * (1.0 - cosI2 * cosI2);
        if (k < 0.0) {
            Vector3f reflected = reflect(insideDir, exitIncidentNormal);
            return new PrismResult(reflected, (float) tanHalf, true, 1.0f);
        }
        double cosT2 = Math.sqrt(k);
        Vector3f exitDir = refract(insideDir, exitIncidentNormal, eta, cosI2, cosT2);
        double factor = cosI2 / ((1.0 / ior) * cosT2);
        double tanFinal = clamp(tanHalf * factor, 0.03, 2.5);
        float aspectY = clamp((float) (cosT2 / Math.max(cosI2, 0.22)), 0.45f, 3.2f);
        return new PrismResult(exitDir, (float) tanFinal, false, aspectY);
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

        for (int step = 0; step < MAX_AXIS_STEPS; step++) {
            double tNext = Math.min(tMaxX, Math.min(tMaxY, tMaxZ));
            if (Double.isNaN(tNext) || tNext > range) {
                break;
            }
            if (tNext < 0.0) {
                tNext = 0.0;
            }

            int prevCellX = cellX;
            int prevCellY = cellY;
            int prevCellZ = cellZ;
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
            Vector3f hitPoint = new Vector3f((float) hx, (float) hy, (float) hz);

            if (currentCode == CODE_AIR) {
                if (nextCode == CODE_WATER) {
                    double hitT = tNext;
                    if (normalIncident.y > 0.5f) {
                        // v1.10.2: a full water source block renders its top surface at
                        // cellY + fluidState.getOwnHeight() (~cellY + 8/9), not cellY + 1.
                        // Snap the interface point to that visible surface.
                        double surfaceT = waterSurfaceT(level, pos, cellX, cellY, cellZ,
                                oy, dy, Math.min(range, tNext));
                        if (surfaceT > 0.0) {
                            hitT = surfaceT;
                            hitPoint = new Vector3f(
                                    (float) (ox + dx * hitT),
                                    (float) (oy + dy * hitT),
                                    (float) (oz + dz * hitT));
                        }
                    }
                    return new AxisTrace(TraceType.AIR_TO_WATER, hitT, 0.0,
                            hitPoint, null, normalIncident, null, tintR, tintG, tintB, CODE_WATER);
                }
                if (nextCode == CODE_AIR) {
                    continue;
                }
                if (nextCode == CODE_OPAQUE || nextCode >= 20) {
                    break;
                }
                if (nextCode >= 2 && nextCode <= 18) {
                    // Air -> glass: trace the ACTUAL Snell-refracted internal ray through the
                    // glass blocks (max 32 DDA steps) until it exits into air/water/opaque.
                    double cosI = clamp(-axis.x * normalIncident.x
                            - axis.y * normalIncident.y - axis.z * normalIncident.z, 0.0, 1.0);
                    double eta = IOR_AIR / IOR_GLASS;
                    double k = 1.0 - eta * eta * (1.0 - cosI * cosI);
                    double cosT = Math.sqrt(Math.max(0.0, k));
                    Vector3f insideDir = refract(axis, normalIncident, eta, cosI, cosT);
                    GlassPath glassPath = traceInsideGlass(level, hitPoint, insideDir,
                            range - tNext);
                    if (glassPath == null) {
                        return null;
                    }
                    double exitDist = tNext + glassPath.distFromStart();
                    return new AxisTrace(TraceType.GLASS_TRANSITION, tNext, exitDist,
                            hitPoint, glassPath.exitPoint(), normalIncident, glassPath.exitNormal(),
                            glassPath.tintR(), glassPath.tintG(), glassPath.tintB(),
                            glassPath.nextCode());
                }
                currentCode = nextCode;
                continue;
            }
            if (currentCode == CODE_WATER) {
                if (nextCode == CODE_AIR) {
                    double hitT = tNext;
                    if (normalIncident.y < -0.5f) {
                        // v1.10.2: upward crossing out of the water block's rendered top
                        // surface (previous cell is the water block we just left).
                        double surfaceT = waterSurfaceT(level, pos, prevCellX, prevCellY, prevCellZ,
                                oy, dy, Math.min(range, tNext));
                        if (surfaceT > 0.0) {
                            hitT = surfaceT;
                            hitPoint = new Vector3f(
                                    (float) (ox + dx * hitT),
                                    (float) (oy + dy * hitT),
                                    (float) (oz + dz * hitT));
                        }
                    }
                    return new AxisTrace(TraceType.WATER_TO_AIR, hitT, 0.0,
                            hitPoint, null, normalIncident, null, tintR, tintG, tintB, CODE_AIR);
                }
                if (nextCode == CODE_OPAQUE || nextCode >= 20) {
                    break;
                }
                if (nextCode >= 2 && nextCode <= 18) {
                    // Water directly against glass: no clean water->air interface.
                    break;
                }
                currentCode = nextCode;
                continue;
            }
            break;
        }
        return null;
    }

    /**
     * v1.10.2: Exact ray distance to the rendered top surface of a water block at cell
     * {@code (x, y, z)}, i.e. {@code y + fluidState.getOwnHeight()} clamped to 0.125..1.
     * Returns {@code -1} when there is no usable horizontal intersection within {@code maxT}.
     */
    private static double waterSurfaceT(ClientLevel level, BlockPos.MutableBlockPos pos,
                                        int x, int y, int z,
                                        double oy, double dy, double maxT) {
        if (Math.abs(dy) < 1.0e-9) {
            return -1.0;
        }
        BlockState state = level.getBlockState(pos.set(x, y, z));
        if (state.isAir()) {
            return -1.0;
        }
        float fluidHeight = state.getFluidState().getOwnHeight();
        if (!(fluidHeight > 0.0f) || !Float.isFinite(fluidHeight)) {
            return -1.0;
        }
        fluidHeight = clamp(fluidHeight, 0.125f, 1.0f);
        double targetY = y + fluidHeight;
        double t = (targetY - oy) / dy;
        if (t > 0.0 && t <= maxT + 1.0e-6) {
            return t;
        }
        return -1.0;
    }

    /**
     * Trace a ray already inside glass along {@code dir} with Amanatides & Woo DDA (max
     * {@value #MAX_GLASS_STEPS} steps). Accumulates stained-glass Beacon color mixing along the
     * REAL bent path and returns the exit point with the outward face normal into the next medium.
     */
    private static GlassPath traceInsideGlass(ClientLevel level, Vector3f startPoint,
                                              Vector3f dir, double maxDist) {
        if (!(maxDist > 0.0) || dir == null || !finite(dir) || dir.lengthSquared() < 1.0e-12f) {
            return null;
        }
        Vector3f d = new Vector3f(dir).normalize();
        double ox = startPoint.x + d.x * 1.0e-3;
        double oy = startPoint.y + d.y * 1.0e-3;
        double oz = startPoint.z + d.z * 1.0e-3;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int cellX = floorInt(ox);
        int cellY = floorInt(oy);
        int cellZ = floorInt(oz);
        int currentCode = cellCode(level, cellX, cellY, cellZ, pos);
        if (!(currentCode >= 2 && currentCode <= 18)) {
            return null;
        }
        float[] tint = {1.0f, 1.0f, 1.0f};
        boolean[] hasTint = {false};
        mixStainedTint(currentCode, tint, hasTint);

        int stepX = d.x > 0.0 ? 1 : (d.x < 0.0 ? -1 : 0);
        int stepY = d.y > 0.0 ? 1 : (d.y < 0.0 ? -1 : 0);
        int stepZ = d.z > 0.0 ? 1 : (d.z < 0.0 ? -1 : 0);
        double tDeltaX = d.x != 0.0 ? Math.abs(1.0 / d.x) : Double.POSITIVE_INFINITY;
        double tDeltaY = d.y != 0.0 ? Math.abs(1.0 / d.y) : Double.POSITIVE_INFINITY;
        double tDeltaZ = d.z != 0.0 ? Math.abs(1.0 / d.z) : Double.POSITIVE_INFINITY;
        double tMaxX = d.x != 0.0
                ? ((d.x > 0.0 ? cellX + 1.0 : (double) cellX) - ox) / d.x
                : Double.POSITIVE_INFINITY;
        double tMaxY = d.y != 0.0
                ? ((d.y > 0.0 ? cellY + 1.0 : (double) cellY) - oy) / d.y
                : Double.POSITIVE_INFINITY;
        double tMaxZ = d.z != 0.0
                ? ((d.z > 0.0 ? cellZ + 1.0 : (double) cellZ) - oz) / d.z
                : Double.POSITIVE_INFINITY;

        for (int step = 0; step < MAX_GLASS_STEPS; step++) {
            double tNext = Math.min(tMaxX, Math.min(tMaxY, tMaxZ));
            if (Double.isNaN(tNext) || tNext < 0.0) {
                return null;
            }
            double dist = 1.0e-3 + tNext;
            if (dist > maxDist) {
                return null;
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
            if (nextCode >= 2 && nextCode <= 18) {
                mixStainedTint(nextCode, tint, hasTint);
                currentCode = nextCode;
                continue;
            }
            Vector3f exitNormal;
            if (axisIndex == 0) {
                exitNormal = new Vector3f((float) stepSign, 0.0f, 0.0f);
            } else if (axisIndex == 1) {
                exitNormal = new Vector3f(0.0f, (float) stepSign, 0.0f);
            } else {
                exitNormal = new Vector3f(0.0f, 0.0f, (float) stepSign);
            }
            double hx = ox + d.x * tNext;
            double hy = oy + d.y * tNext;
            double hz = oz + d.z * tNext;
            return new GlassPath((float) dist, new Vector3f((float) hx, (float) hy, (float) hz),
                    exitNormal, nextCode,
                    hasTint[0] ? tint[0] : 1.0f,
                    hasTint[0] ? tint[1] : 1.0f,
                    hasTint[0] ? tint[2] : 1.0f);
        }
        return null;
    }

    private static void mixStainedTint(int code, float[] tint, boolean[] hasTint) {
        if (code < 3 || code > 18) {
            return;
        }
        float[] dye = dyeRgb(code);
        if (!hasTint[0]) {
            tint[0] = dye[0];
            tint[1] = dye[1];
            tint[2] = dye[2];
            hasTint[0] = true;
        } else {
            // Beacon-style 50/50 mixing (repeating the same color is a no-op).
            tint[0] = 0.5f * (tint[0] + dye[0]);
            tint[1] = 0.5f * (tint[1] + dye[1]);
            tint[2] = 0.5f * (tint[2] + dye[2]);
        }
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

    /** Incidence-plane side axis: perpendicular to the incidence plane, fallback to beam basis. */
    private static Vector3f safeCross(Vector3f a, Vector3f b, VolumetricBeam beam) {
        Vector3f n = new Vector3f(a).cross(b);
        if (finite(n) && n.lengthSquared() > 1.0e-8f) {
            return n.normalize();
        }
        return new Vector3f(beam.basis()[0]);
    }

    private static Vector3f safeCrossDir(Vector3f a, Vector3f b, Vector3f fallback) {
        Vector3f n = new Vector3f(a).cross(b);
        if (finite(n) && n.lengthSquared() > 1.0e-8f) {
            return n.normalize();
        }
        return fallback != null ? new Vector3f(fallback) : new Vector3f(1.0f, 0.0f, 0.0f);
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
                beam.occlusion(), beam.ignoreRootEntityId(), beam.underwater(), clip,
                beam.axialPathOffset(), beam.totalRange(), beam.normOverride(),
                beam.aspectY(), beam.sideHint(), beam.clipPlane2(), beam.glassInterior());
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
