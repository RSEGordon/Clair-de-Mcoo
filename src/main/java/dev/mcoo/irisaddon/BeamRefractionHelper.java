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
 * 精确拼接，并留 {@value #SURFACE_OVERLAP} 格重叠羽化避免缝隙；每个主光锥最多扩展为 10 束，
 * 总绘制数绝不超过 {@code candidates.size() * 10}。所有次级光锥携带原始灯程
 * {@code axialPathOffset/totalRange/normOverride/aspectY/sideHint}，跨界面亮度零跳变。</p>
 *
 * <p>v1.10.2：水面交叉点对齐实际渲染液面高度 {@code cellY + fluidState.getOwnHeight()}；
 * 玻璃内部折射光束（平行厚玻璃壁、棱镜初始段与每次 TIR 弹射段、玻璃→水）都会显式发射
 * {@code glassInterior=true} 且带第二裁剪平面 {@code clipPlane2} 的内部光锥，使光在玻璃
 * 内部 100% 连续可见。</p>
 *
 * <p>v1.10.3：按真实斜截椭圆（入射面中心偏移 {@code P_center = P_hit + tHat*(dFar-dNear)/2}）
 * 对齐每一次折射/反射/TIR 与玻璃内部段；有限大小玻璃块不再被无限平面切割主光束，玻璃子束
 * 严格限制在实际暴露玻璃面内；棱镜出射升级为 5 条连续物理色散光谱带。</p>
 *
 * <p>v1.10.4：原版镜面方块白名单（金属块 / 石英方块 / 平滑与磨制方块，其余方块反射率为 0）。
 * 空气→镜面方块输出真实镜像反射光锥（最多 2 次镜面弹射）；紧贴玻璃背后的非反射墙不再产生
 * 墙面反射，而由玻璃内部段的 surfaceLight 直接照亮（支持染色玻璃色调）；镜面墙则形成真实
 * 镀银玻璃镜：精确镜像光锥反射回玻璃内部并按斯涅尔定律再次折射出射。</p>
 */
public final class BeamRefractionHelper {
    private static final int MAX_AXIS_STEPS = 128;
    private static final int MAX_GLASS_STEPS = 32;
    private static final float IOR_AIR = 1.0f;
    private static final float IOR_WATER = 1.333f;
    private static final float IOR_GLASS = 1.50f;
    private static final double[] SPECTRAL_IORS = {1.41, 1.455, 1.50, 1.55, 1.60};
    private static final float[][] SPECTRAL_COLORS = {
            {1.00f, 0.12f, 0.04f},
            {1.00f, 0.78f, 0.06f},
            {0.18f, 0.96f, 0.22f},
            {0.06f, 0.68f, 1.00f},
            {0.56f, 0.12f, 1.00f}
    };
    private static final float SPECTRAL_BRIGHTNESS = 0.36f;
    private static final float SURFACE_OVERLAP = 0.015f;
    private static final double MIN_INCIDENCE_DEG = 20.0;
    private static final double MIN_FRESNEL = 0.035;
    private static final double GLASS_MIN_INCIDENCE_DEG = 8.0;
    private static final double GLASS_MIN_REFLECT_INCIDENCE_DEG = 18.0;
    private static final int CODE_AIR = 0;
    private static final int CODE_OPAQUE = 1;
    private static final int CODE_WATER = 19;

    private static final Map<Block, Byte> GLASS_CACHE = new ConcurrentHashMap<>();
    private static final Map<Block, SpecularProps> SPECULAR_CACHE = new ConcurrentHashMap<>();
    private static final SpecularProps SPECULAR_NONE =
            new SpecularProps(0.0f, 1.0f, 1.0f, 1.0f);

    private enum TraceType {
        AIR_TO_WATER,
        WATER_TO_AIR,
        GLASS_TRANSITION,
        AIR_TO_MIRROR
    }

    /** v1.10.4: vanilla-only mirror material (metallic / quartz / smooth-polished blocks). */
    public record SpecularProps(float reflectivity, float tintR, float tintG, float tintB) {
    }

    /** Bounding rectangle of the connected exposed specular block face containing the hit cell. */
    private record SpecularFace(float uMin, float uMax, float vMin, float vMax,
                                float halfU, float halfV, Vector3f center,
                                Vector3f uAxis, Vector3f vAxis) {
    }

    private record AxisTrace(TraceType type,
                             double hitDist,
                             double exitDist,
                             Vector3f point,
                             Vector3f exitPoint,
                             Vector3f normalIncident,
                             Vector3f exitNormal,
                             float tintR, float tintG, float tintB,
                             int exitCode,
                             int entryCellX, int entryCellY, int entryCellZ,
                             int exitCellX, int exitCellY, int exitCellZ,
                             SpecularProps specular) {
    }

    /** Exact ellipse where a cone cuts an interface plane, plus the incidence-plane axes. */
    private record InterfaceEllipse(Vector3f center, Vector3f tHat, Vector3f side,
                                    double a, double b, double cosI, double sinI) {
    }

    /** Generic cone-plane intersection ellipse expressed by its principal axes. */
    private record PlaneEllipse(Vector3f center, Vector3f majorDir, Vector3f minorDir,
                                double a, double b) {
    }

    /** Complete parametric description of one conical beam segment. */
    private record ConeState(Vector3f origin, Vector3f axis, float startOffset,
                             float tanHalf, float aspectY, Vector3f sideHint) {
        Vector3f apex() {
            return new Vector3f(origin).fma(startOffset, axis);
        }

        float angleDeg() {
            return angleDegFromTanHalf(tanHalf);
        }
    }

    /** Bounding rectangle of the connected exposed glass face containing the hit cell. */
    private record GlassFace(float uMin, float uMax, float vMin, float vMax,
                             float halfU, float halfV, Vector3f center,
                             Vector3f uAxis, Vector3f vAxis) {
    }

    /** Aperture-limited virtual incoming cone used when the glass face is smaller than the beam. */
    private record VirtualAperture(ConeState cone, PlaneEllipse ellipse, float apertureR,
                                   Vector3f originOnPlane) {
    }

    private record GlassPath(float distFromStart,
                             Vector3f exitPoint,
                             Vector3f exitNormal,
                             int nextCode,
                             float tintR, float tintG, float tintB,
                             int exitCellX, int exitCellY, int exitCellZ) {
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
        int maxTotal = candidates.size() * 10;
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
            case AIR_TO_MIRROR -> expandAirToMirror(beam, trace, level, primaryNorm, out, maxTotal);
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
        float remainingRange = Math.max(1.0f, (float) (beam.range() - hitDist));
        float baseR = clamp01(beam.baseR() * trace.tintR());
        float baseG = clamp01(beam.baseG() * trace.tintG());
        float baseB = clamp01(beam.baseB() * trace.tintB());

        Vector4f airSide = clipPlane(trace.point(), normal, SURFACE_OVERLAP);
        addCapped(out, withClip(beam, airSide), maxTotal);

        InterfaceEllipse incidentEllipse = circularIncomingEllipse(incident, tanHalf,
                beam.startOffset(), hitDist, trace.point(), normal, sideHint);
        ConeState refractedCone = buildRefractedCone(toPlaneEllipse(incidentEllipse),
                trace.point(), normal, refractedDir, cosT, tanHalf, eta);
        if (refractedCone != null) {
            VolumetricBeam refracted = new VolumetricBeam(
                    refractedCone.origin.x, refractedCone.origin.y, refractedCone.origin.z,
                    refractedCone.axis, remainingRange, refractedCone.angleDeg(),
                    refractedCone.startOffset, baseR, baseG, baseB,
                    beam.brightness() * (float) Math.max(0.0, 1.0 - fresnel),
                    null, beam.ignoreRootEntityId(), true,
                    clipPlane(trace.point(), new Vector3f(normal).negate(), SURFACE_OVERLAP),
                    (float) hitDist, beam.range(), primaryNorm,
                    refractedCone.aspectY, refractedCone.sideHint);
            addCapped(out, refracted, maxTotal);
        }

        double incidenceDeg = Math.toDegrees(Math.acos(clamp(cosI, 0.0, 1.0)));
        if (incidenceDeg > MIN_INCIDENCE_DEG && fresnel > MIN_FRESNEL) {
            Vector3f reflectDir = reflect(incident, normal);
            // Exact mirror of the incident cone: the reflected apex is the mirror image
            // of the real apex, so startOffset must use the exact vertex distance D.
            float startOffsetRefl = (float) (-(hitDist - beam.startOffset()));
            float reflectedBrightness = beam.brightness()
                    * clamp((float) (fresnel * 1.15), 0.08f, 0.55f);
            VolumetricBeam reflected = new VolumetricBeam(
                    trace.point().x, trace.point().y, trace.point().z,
                    reflectDir, remainingRange, angleDegFromTanHalf(tanHalf), startOffsetRefl,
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
        float remainingRange = Math.max(1.0f, (float) (beam.range() - hitDist));
        float baseR = clamp01(beam.baseR() * trace.tintR());
        float baseG = clamp01(beam.baseG() * trace.tintG());
        float baseB = clamp01(beam.baseB() * trace.tintB());

        // Incident medium is water: keep the water side of the interface plane.
        Vector4f waterSide = clipPlane(trace.point(), normal, SURFACE_OVERLAP);
        addCapped(out, withClip(beam, waterSide), maxTotal);

        if (sinT2 >= 1.0) {
            // Exact mirror TIR: bounce back down into the water with the true mirror apex.
            Vector3f reflectDir = reflect(incident, normal);
            float startOffsetRefl = (float) (-(hitDist - beam.startOffset()));
            VolumetricBeam tir = new VolumetricBeam(
                    trace.point().x, trace.point().y, trace.point().z,
                    reflectDir, remainingRange, angleDegFromTanHalf(tanHalf), startOffsetRefl,
                    baseR, baseG, baseB, beam.brightness() * 0.85f,
                    null, beam.ignoreRootEntityId(), true, waterSide,
                    (float) hitDist, beam.range(), primaryNorm, 1.0f, sideHint);
            addCapped(out, tir, maxTotal);
            return;
        }

        double cosT = Math.sqrt(Math.max(0.0, 1.0 - sinT2));
        Vector3f refractedDir = refract(incident, normal, eta, cosI, cosT);
        double fresnel = fresnel(IOR_WATER, IOR_AIR, cosI, cosT);
        InterfaceEllipse incidentEllipse = circularIncomingEllipse(incident, tanHalf,
                beam.startOffset(), hitDist, trace.point(), normal, sideHint);
        ConeState airCone = buildRefractedCone(toPlaneEllipse(incidentEllipse),
                trace.point(), normal, refractedDir, cosT, tanHalf, eta);
        if (airCone != null) {
            VolumetricBeam airBeam = new VolumetricBeam(
                    airCone.origin.x, airCone.origin.y, airCone.origin.z,
                    airCone.axis, remainingRange, airCone.angleDeg(), airCone.startOffset,
                    baseR, baseG, baseB,
                    beam.brightness() * (float) Math.max(0.0, 1.0 - fresnel),
                    null, beam.ignoreRootEntityId(), false,
                    clipPlane(trace.point(), new Vector3f(normal).negate(), SURFACE_OVERLAP),
                    (float) hitDist, beam.range(), primaryNorm,
                    airCone.aspectY, airCone.sideHint);
            addCapped(out, airBeam, maxTotal);
        }
    }

    // ------------------------------------------------------------------
    // Air -> vanilla specular block mirror (metallic / quartz / smooth-polished)
    // ------------------------------------------------------------------

    private static void expandAirToMirror(VolumetricBeam beam, AxisTrace trace, ClientLevel level,
                                          float primaryNorm, List<VolumetricBeam> out,
                                          int maxTotal) {
        // Keep the primary beam unclipped: GPU occlusion cuts it cleanly at the opaque
        // face and casts surfaceLight onto the metal / quartz wall, and finite 1x1
        // blocks never slice an infinite plane through surrounding air.
        addCapped(out, beam, maxTotal);
        VolumetricBeam first = emitMirrorReflection(beam, trace, level, primaryNorm, out, maxTotal);
        if (first != null) {
            followMirrorBounces(first, level, primaryNorm, out, maxTotal, 1);
        }
    }

    private static VolumetricBeam emitMirrorReflection(VolumetricBeam beam, AxisTrace trace,
                                                        ClientLevel level, float primaryNorm,
                                                        List<VolumetricBeam> out, int maxTotal) {
        SpecularProps spec = trace.specular();
        if (spec == null || !(spec.reflectivity() > 0.0f)) {
            return null;
        }
        Vector3f incident = new Vector3f(beam.axis()).normalize();
        Vector3f normal = new Vector3f(trace.normalIncident()).normalize();
        Vector3f sideHint = safeCross(incident, normal, beam);
        float tanHalf = beam.tanHalf();
        double hitDist = trace.hitDist();
        float remainingRange = Math.max(1.0f, (float) (beam.range() - hitDist));
        float baseR = clamp01(beam.baseR() * spec.tintR());
        float baseG = clamp01(beam.baseG() * spec.tintG());
        float baseB = clamp01(beam.baseB() * spec.tintB());
        float reflBrightness = beam.brightness() * spec.reflectivity() * 0.85f;

        SpecularFace face = scanSpecularFace(level, trace.entryCellX(), trace.entryCellY(),
                trace.entryCellZ(), normal, trace.point());
        InterfaceEllipse incomingEllipse = circularIncomingEllipse(incident, tanHalf,
                beam.startOffset(), hitDist, trace.point(), normal, sideHint);
        double footprintU = support(incomingEllipse, face.uAxis);
        double footprintV = support(incomingEllipse, face.vAxis);
        float hitU = trace.point().dot(face.uAxis);
        float hitV = trace.point().dot(face.vAxis);
        boolean fullMirrorWall = (face.uMin <= hitU - footprintU + 0.20)
                && (face.uMax >= hitU + footprintU - 0.20)
                && (face.vMin <= hitV - footprintV + 0.20)
                && (face.vMax >= hitV + footprintV - 0.20);

        Vector3f reflectDir = reflect(incident, normal);
        Vector3f originPoint;
        float startOffsetRefl;
        if (fullMirrorWall) {
            originPoint = new Vector3f(trace.point());
            startOffsetRefl = (float) (-(hitDist - beam.startOffset()));
        } else {
            float mouthRadius = Math.max(0.001f,
                    tanHalf * (float) (hitDist - beam.startOffset()));
            float apertureR = Math.max(0.02f,
                    Math.min(mouthRadius, Math.min(face.halfU, face.halfV) * 0.92f));
            float centerU = clamp(hitU, face.uMin + apertureR, face.uMax - apertureR);
            float centerV = clamp(hitV, face.vMin + apertureR, face.vMax - apertureR);
            originPoint = new Vector3f(trace.point())
                    .fma(centerU - hitU, face.uAxis)
                    .fma(centerV - hitV, face.vAxis);
            startOffsetRefl = -apertureR / Math.max(tanHalf, 1.0e-4f);
        }
        Vector4f mirrorAirSide = clipPlane(originPoint, normal, SURFACE_OVERLAP);
        VolumetricBeam reflected = new VolumetricBeam(
                originPoint.x, originPoint.y, originPoint.z,
                reflectDir, remainingRange, angleDegFromTanHalf(tanHalf), startOffsetRefl,
                baseR, baseG, baseB, reflBrightness,
                null, beam.ignoreRootEntityId(), false, mirrorAirSide,
                (float) (beam.axialPathOffset() + hitDist), beam.totalRange(), primaryNorm,
                1.0f, sideHint);
        if (!addCapped(out, reflected, maxTotal)) {
            return null;
        }
        return reflected;
    }

    /** Follow the emitted mirror beam for up to two specular bounces in total. */
    private static void followMirrorBounces(VolumetricBeam reflected, ClientLevel level,
                                            float primaryNorm, List<VolumetricBeam> out,
                                            int maxTotal, int bouncesLeft) {
        if (bouncesLeft <= 0) {
            return;
        }
        VolumetricBeam probe = shiftedForTrace(reflected, 1.0e-3f);
        if (probe == null) {
            return;
        }
        AxisTrace next = traceAxis(probe, level);
        if (next == null || next.type() != TraceType.AIR_TO_MIRROR) {
            return;
        }
        VolumetricBeam bounce = emitMirrorReflection(probe, next, level, primaryNorm,
                out, maxTotal);
        if (bounce != null) {
            followMirrorBounces(bounce, level, primaryNorm, out, maxTotal, bouncesLeft - 1);
        }
    }

    private static VolumetricBeam shiftedForTrace(VolumetricBeam beam, float shift) {
        if (!(beam.range() > shift)) {
            return null;
        }
        Vector3f axis = new Vector3f(beam.axis()).normalize();
        return new VolumetricBeam(
                beam.originX() + axis.x * shift,
                beam.originY() + axis.y * shift,
                beam.originZ() + axis.z * shift,
                axis, beam.range() - shift, beam.angleDeg(), beam.startOffset() - shift,
                beam.baseR(), beam.baseG(), beam.baseB(), beam.brightness(),
                beam.occlusion(), beam.ignoreRootEntityId(), beam.underwater(),
                beam.clipPlane(), beam.axialPathOffset() + shift, beam.totalRange(),
                beam.normOverride(), beam.aspectY(), beam.sideHint(),
                beam.clipPlane2(), beam.glassInterior());
    }

    /**
     * v1.10.4: vanilla-only specular block whitelist. Only minecraft: metallic blocks,
     * quartz blocks, and smooth / polished blocks reflect; every other block returns
     * reflectivity 0 (normal matte wall, illuminated only by surfaceLight).
     */
    private static SpecularProps specularProps(ClientLevel level, int x, int y, int z,
                                               BlockPos.MutableBlockPos pos) {
        pos.set(x, y, z);
        return specularProps(level.getBlockState(pos).getBlock());
    }

    /** v1.12.0: shared public specular material lookup for the dynamic per-ray optical tracer. */
    public static SpecularProps specularProps(Block block) {
        if (block == null) {
            return SPECULAR_NONE;
        }
        SpecularProps cached = SPECULAR_CACHE.get(block);
        if (cached != null) {
            return cached;
        }
        SpecularProps props = classifySpecular(block);
        SPECULAR_CACHE.put(block, props);
        return props;
    }

    /** v1.12.0: shared public specular material classifier (vanilla metallic / quartz / smooth-polished). */
    public static SpecularProps classifySpecular(Block block) {
        Identifier id = BuiltInRegistries.BLOCK.getKey(block);
        if (id == null || !Identifier.DEFAULT_NAMESPACE.equals(id.getNamespace())) {
            return SPECULAR_NONE;
        }
        String path = id.getPath();
        // Raw ore blocks stay rough.
        if (path.startsWith("raw_")) {
            return SPECULAR_NONE;
        }
        // 1. Metallic blocks (raw / weathered / oxidized are rough -> 0.0).
        switch (path) {
            case "iron_block":
                return new SpecularProps(0.86f, 0.96f, 0.98f, 1.00f);
            case "gold_block":
                return new SpecularProps(0.88f, 1.00f, 0.88f, 0.56f);
            case "diamond_block":
                return new SpecularProps(0.90f, 0.76f, 0.96f, 1.00f);
            case "emerald_block":
                return new SpecularProps(0.82f, 0.68f, 1.00f, 0.78f);
            case "netherite_block":
                return new SpecularProps(0.62f, 0.78f, 0.76f, 0.80f);
            default:
                break;
        }
        // Copper family including cut/chiseled slabs & stairs (unoxidized & exposed only).
        String base = path;
        if (base.endsWith("_slab")) {
            base = base.substring(0, base.length() - "_slab".length());
        } else if (base.endsWith("_stairs")) {
            base = base.substring(0, base.length() - "_stairs".length());
        }
        switch (base) {
            case "copper_block":
            case "waxed_copper_block":
            case "cut_copper":
            case "waxed_cut_copper":
            case "chiseled_copper":
            case "waxed_chiseled_copper":
                return new SpecularProps(0.78f, 1.00f, 0.76f, 0.62f);
            case "exposed_copper":
            case "waxed_exposed_copper":
            case "exposed_cut_copper":
            case "waxed_exposed_cut_copper":
            case "exposed_chiseled_copper":
            case "waxed_exposed_chiseled_copper":
                return new SpecularProps(0.48f, 0.92f, 0.78f, 0.68f);
            default:
                break;
        }
        // 2. Quartz family (blocks + slabs + stairs) and smooth quartz.
        if (path.startsWith("smooth_quartz")) {
            return new SpecularProps(0.74f, 1.00f, 0.99f, 0.96f);
        }
        if (path.startsWith("quartz")) {
            return new SpecularProps(0.68f, 1.00f, 0.99f, 0.96f);
        }
        // 3. Smooth family (smooth_stone / sandstone / basalt / quartz slabs & stairs, ...).
        if (path.startsWith("smooth_")) {
            return new SpecularProps(0.60f, 0.98f, 0.98f, 0.98f);
        }
        // 4. Polished family (auto prefix; excludes buttons / pressure plates / cracked variants).
        if (path.startsWith("polished_")) {
            if (path.contains("button") || path.contains("pressure_plate")
                    || path.contains("cracked")) {
                return SPECULAR_NONE;
            }
            if (path.startsWith("polished_sulfur")) {
                return new SpecularProps(0.62f, 1.00f, 0.96f, 0.78f);
            }
            if (path.startsWith("polished_cinnabar")) {
                return new SpecularProps(0.62f, 1.00f, 0.78f, 0.72f);
            }
            return new SpecularProps(0.58f, 0.96f, 0.97f, 0.98f);
        }
        return SPECULAR_NONE;
    }

    /** Scan up to ±8 blocks of the connected exposed specular face containing the hit cell. */
    private static SpecularFace scanSpecularFace(ClientLevel level, int entryCellX,
                                                 int entryCellY, int entryCellZ,
                                                 Vector3f normalOut, Vector3f point) {
        Vector3f uAxis;
        Vector3f vAxis;
        if (Math.abs(normalOut.x) > 0.5f) {
            uAxis = new Vector3f(0.0f, 1.0f, 0.0f);
            vAxis = new Vector3f(0.0f, 0.0f, 1.0f);
        } else if (Math.abs(normalOut.y) > 0.5f) {
            uAxis = new Vector3f(1.0f, 0.0f, 0.0f);
            vAxis = new Vector3f(0.0f, 0.0f, 1.0f);
        } else {
            uAxis = new Vector3f(1.0f, 0.0f, 0.0f);
            vAxis = new Vector3f(0.0f, 1.0f, 0.0f);
        }
        int ux = Math.round(uAxis.x);
        int uy = Math.round(uAxis.y);
        int uz = Math.round(uAxis.z);
        int vx = Math.round(vAxis.x);
        int vy = Math.round(vAxis.y);
        int vz = Math.round(vAxis.z);
        int nx = Math.round(normalOut.x);
        int ny = Math.round(normalOut.y);
        int nz = Math.round(normalOut.z);
        int baseU = entryCellX * ux + entryCellY * uy + entryCellZ * uz;
        int baseV = entryCellX * vx + entryCellY * vy + entryCellZ * vz;

        int minDu = 0;
        int maxDu = 0;
        int minDv = 0;
        int maxDv = 0;
        boolean[] seen = new boolean[17 * 17];
        int[] queueDu = new int[17 * 17];
        int[] queueDv = new int[17 * 17];
        int head = 0;
        int tail = 0;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        if (isExposedSpecularFace(level, entryCellX, entryCellY, entryCellZ,
                nx, ny, nz, pos)) {
            int idx = 8 * 17 + 8;
            seen[idx] = true;
            queueDu[tail] = 0;
            queueDv[tail] = 0;
            tail++;
        } else {
            minDu = maxDu = minDv = maxDv = 0;
        }
        int[] stepU = {1, -1, 0, 0};
        int[] stepV = {0, 0, 1, -1};
        while (head < tail) {
            int du = queueDu[head];
            int dv = queueDv[head];
            head++;
            minDu = Math.min(minDu, du);
            maxDu = Math.max(maxDu, du);
            minDv = Math.min(minDv, dv);
            maxDv = Math.max(maxDv, dv);
            for (int dir = 0; dir < 4; dir++) {
                int ndu = du + stepU[dir];
                int ndv = dv + stepV[dir];
                if (ndu < -8 || ndu > 8 || ndv < -8 || ndv > 8) {
                    continue;
                }
                int nidx = (ndu + 8) * 17 + (ndv + 8);
                if (seen[nidx]) {
                    continue;
                }
                int cx = entryCellX + ndu * ux + ndv * vx;
                int cy = entryCellY + ndu * uy + ndv * vy;
                int cz = entryCellZ + ndu * uz + ndv * vz;
                if (!isExposedSpecularFace(level, cx, cy, cz, nx, ny, nz, pos)) {
                    continue;
                }
                seen[nidx] = true;
                queueDu[tail] = ndu;
                queueDv[tail] = ndv;
                tail++;
            }
        }
        float uMin = baseU + minDu;
        float uMax = baseU + maxDu + 1.0f;
        float vMin = baseV + minDv;
        float vMax = baseV + maxDv + 1.0f;
        float halfU = 0.5f * (uMax - uMin);
        float halfV = 0.5f * (vMax - vMin);
        float hitU = point.dot(uAxis);
        float hitV = point.dot(vAxis);
        float centerU = 0.5f * (uMin + uMax);
        float centerV = 0.5f * (vMin + vMax);
        Vector3f center = new Vector3f(point)
                .fma(centerU - hitU, uAxis)
                .fma(centerV - hitV, vAxis);
        return new SpecularFace(uMin, uMax, vMin, vMax, halfU, halfV, center, uAxis, vAxis);
    }

    private static boolean isExposedSpecularFace(ClientLevel level, int x, int y, int z,
                                                 int nx, int ny, int nz,
                                                 BlockPos.MutableBlockPos pos) {
        SpecularProps props = specularProps(level, x, y, z, pos);
        if (!(props.reflectivity() > 0.0f)) {
            return false;
        }
        int neighbor = cellCode(level, x + nx, y + ny, z + nz, pos);
        return neighbor == CODE_AIR || neighbor == CODE_WATER;
    }

    // ------------------------------------------------------------------
    // Glass (n = 1.50): real internal DDA path, lateral shift, Fresnel & prisms
    // ------------------------------------------------------------------

    private static void expandGlassTransition(VolumetricBeam beam, AxisTrace trace, ClientLevel level,
                                              float primaryNorm, List<VolumetricBeam> out, int maxTotal) {
        Vector3f incident = new Vector3f(beam.axis()).normalize();
        Vector3f normalIn = trace.normalIncident();   // outward from glass into incident air
        Vector3f normalOutTrace = trace.exitNormal(); // outward from glass into next medium
        float tanHalf = beam.tanHalf();
        double entryDist = trace.hitDist();
        double exitDistTrace = trace.exitDist();
        double cosI1 = clamp(-incident.dot(normalIn), 0.0, 1.0);
        double incidenceDeg = Math.toDegrees(Math.acos(clamp(cosI1, 0.0, 1.0)));
        boolean parallel = normalIn.dot(normalOutTrace) < -0.5f;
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

        Vector3f sideHint = safeCross(incident, normalIn, beam);
        float remainingFromEntry = Math.max(1.0f, (float) (beam.range() - entryDist));
        float mouthRadiusEntry = Math.max(0.001f, tanHalf * (float) (entryDist - beam.startOffset()));
        Vector4f entryAirSide = clipPlane(trace.point(), normalIn, SURFACE_OVERLAP);

        GlassFace face = scanGlassFace(level, trace.entryCellX(), trace.entryCellY(),
                trace.entryCellZ(), normalIn, trace.point());
        InterfaceEllipse incomingEllipse = circularIncomingEllipse(incident, tanHalf,
                beam.startOffset(), entryDist, trace.point(), normalIn, sideHint);
        double footprintU = support(incomingEllipse, face.uAxis);
        double footprintV = support(incomingEllipse, face.vAxis);
        float hitU = trace.point().dot(face.uAxis);
        float hitV = trace.point().dot(face.vAxis);
        boolean fullGlassWall = (face.uMin <= hitU - footprintU + 0.20)
                && (face.uMax >= hitU + footprintU - 0.20)
                && (face.vMin <= hitV - footprintV + 0.20)
                && (face.vMax >= hitV + footprintV - 0.20);

        Vector3f exitPoint = new Vector3f(trace.exitPoint());
        Vector3f normalOut = new Vector3f(normalOutTrace);
        int exitCode = trace.exitCode();
        float tintR = trace.tintR();
        float tintG = trace.tintG();
        float tintB = trace.tintB();
        double exitDist = exitDistTrace;
        int exitCellX = trace.exitCellX();
        int exitCellY = trace.exitCellY();
        int exitCellZ = trace.exitCellZ();
        Vector3f entryFacePoint = new Vector3f(trace.point());
        PlaneEllipse entryPlaneEllipse;
        Vector3f reflectionOrigin;
        float reflectionStartOffset;
        float apertureScale = 1.0f;
        float apertureLimit = -1.0f;

        if (fullGlassWall) {
            // 1. Primary stops cleanly at the glass entry face (air side).
            addCapped(out, withClip(beam, entryAirSide), maxTotal);
            entryPlaneEllipse = toPlaneEllipse(incomingEllipse);
            reflectionOrigin = new Vector3f(trace.point());
            reflectionStartOffset = (float) (-(entryDist - beam.startOffset()));
        } else {
            // Finite / small glass block: keep the primary beam completely unclipped so air
            // light around the block is never sliced by an infinite plane.
            addCapped(out, beam, maxTotal);
            float clampedU = clamp(hitU, face.uMin + 0.22f, face.uMax - 0.22f);
            float clampedV = clamp(hitV, face.vMin + 0.22f, face.vMax - 0.22f);
            Vector3f clampedEntry = new Vector3f(trace.point())
                    .fma(clampedU - hitU, face.uAxis)
                    .fma(clampedV - hitV, face.vAxis);
            // Re-trace inside the actual glass block from the safely clamped entry point.
            GlassPath retrace = traceInsideGlass(level, clampedEntry, insideDir,
                    Math.max(0.1, beam.range() - entryDist));
            if (retrace != null) {
                exitPoint = new Vector3f(retrace.exitPoint());
                normalOut = new Vector3f(retrace.exitNormal());
                exitCode = retrace.nextCode();
                tintR = retrace.tintR();
                tintG = retrace.tintG();
                tintB = retrace.tintB();
                exitCellX = retrace.exitCellX();
                exitCellY = retrace.exitCellY();
                exitCellZ = retrace.exitCellZ();
                exitDist = entryDist + retrace.distFromStart();
                parallel = normalIn.dot(normalOut) < -0.5f;
            }
            float initialAperture = Math.min(mouthRadiusEntry,
                    (float) Math.min(face.halfU, face.halfV) * 0.92f);
            initialAperture = Math.max(0.02f, initialAperture);
            VirtualAperture aperture = buildVirtualAperture(incident, tanHalf, sideHint,
                    entryFacePoint, normalIn, clampedEntry, hitU, hitV, initialAperture, face);
            entryPlaneEllipse = aperture.ellipse;
            apertureLimit = aperture.apertureR;
            reflectionOrigin = new Vector3f(aperture.originOnPlane);
            reflectionStartOffset = -aperture.apertureR / Math.max(tanHalf, 0.001f);
            apertureScale = apertureBrightnessScale(aperture.apertureR, mouthRadiusEntry);
        }

        float baseR = clamp01(beam.baseR() * tintR);
        float baseG = clamp01(beam.baseG() * tintG);
        float baseB = clamp01(beam.baseB() * tintB);
        float remainingFromExit = Math.max(1.0f, (float) (beam.range() - exitDist));
        float mouthRadiusExit = Math.max(0.001f,
                tanHalf * (float) (exitDist - beam.startOffset()));

        // 2. Glass front-face Fresnel reflection (exact mirror cone).
        if (incidenceDeg > GLASS_MIN_REFLECT_INCIDENCE_DEG) {
            Vector3f reflectDir = reflect(incident, normalIn);
            float reflBrightness = beam.brightness()
                    * clamp((float) (glassFresnel * 1.35), 0.12f, 0.58f) * apertureScale;
            VolumetricBeam reflected = new VolumetricBeam(
                    reflectionOrigin.x, reflectionOrigin.y, reflectionOrigin.z,
                    reflectDir, remainingFromEntry, angleDegFromTanHalf(tanHalf),
                    reflectionStartOffset,
                    beam.baseR(), beam.baseG(), beam.baseB(), reflBrightness,
                    null, beam.ignoreRootEntityId(), false, entryAirSide,
                    (float) entryDist, beam.range(), primaryNorm, 1.0f, sideHint);
            addCapped(out, reflected, maxTotal);
        }

        // Exact air -> glass refracted cone whose footprint matches the incoming ellipse.
        ConeState insideCone = buildRefractedCone(entryPlaneEllipse, entryFacePoint, normalIn,
                insideDir, cosT1, tanHalf, eta1);
        if (insideCone == null) {
            float tanHalfIn = clamp(tanHalf / IOR_GLASS, 0.03f, 2.0f);
            insideCone = new ConeState(new Vector3f(entryFacePoint), new Vector3f(insideDir),
                    -Math.max(0.001f, (float) incomingEllipse.b) / tanHalfIn, tanHalfIn,
                    clamp((float) (cosT1 / Math.max(cosI1, 0.22)), 0.45f, 3.0f),
                    new Vector3f(sideHint));
        }
        float internalBrightness = (float) Math.max(0.0, 1.0 - glassFresnel)
                * 0.88f * apertureScale;

        if (exitCode == CODE_OPAQUE) {
            handleGlassOpaqueExit(beam, level, insideCone, entryFacePoint, normalIn,
                    exitPoint, normalOut, exitCellX, exitCellY, exitCellZ,
                    primaryNorm, baseR, baseG, baseB, internalBrightness,
                    entryDist, exitDist, glassFresnel, apertureScale, sideHint,
                    false, out, maxTotal);
            return;
        }
        if (exitCode >= 20) {
            emitGlassInternal(beam, insideCone, entryFacePoint, normalIn,
                    exitPoint, normalOut, primaryNorm, baseR, baseG, baseB,
                    internalBrightness, entryDist, out, maxTotal);
            return;
        }

        // 3. Case C — glass directly into water (aquarium).
        if (exitCode == CODE_WATER) {
            emitGlassInternal(beam, insideCone, entryFacePoint, normalIn,
                    exitPoint, normalOut, primaryNorm, baseR, baseG, baseB,
                    internalBrightness, entryDist, out, maxTotal);
            emitGlassToWater(beam, insideCone, exitPoint, normalOut, remainingFromExit,
                    exitDist, primaryNorm, baseR, baseG, baseB, glassFresnel,
                    apertureScale, safeCrossDir(insideDir, normalOut, sideHint),
                    out, maxTotal, 1.0f);
            return;
        }

        // 4. Case A — parallel exit face (flat / thick glass wall): real lateral Snell shift.
        if (parallel) {
            emitGlassInternal(beam, insideCone, entryFacePoint, normalIn,
                    exitPoint, normalOut, primaryNorm, baseR, baseG, baseB,
                    internalBrightness, entryDist, out, maxTotal);
            PlaneEllipse exitEllipse = conePlaneEllipse(insideCone, exitPoint,
                    new Vector3f(normalOut).negate());
            Vector3f exitIncidentNormal = new Vector3f(normalOut).negate();
            double cosIExit = clamp(-insideCone.axis.dot(exitIncidentNormal), 0.0, 1.0);
            double etaOut = IOR_GLASS / IOR_AIR;
            double sinTExitSq = etaOut * etaOut * (1.0 - cosIExit * cosIExit);
            Vector3f exitDir = null;
            double cosTExit = cosIExit;
            if (exitEllipse != null && sinTExitSq < 1.0) {
                cosTExit = Math.sqrt(Math.max(0.0, 1.0 - sinTExitSq));
                exitDir = refract(insideCone.axis, exitIncidentNormal, etaOut, cosIExit, cosTExit);
            }
            ConeState exitCone = (exitEllipse != null && exitDir != null)
                    ? buildRefractedCone(exitEllipse, exitPoint, exitIncidentNormal, exitDir,
                    cosTExit, insideCone.tanHalf, etaOut)
                    : null;
            if (exitCone != null) {
                Vector4f exitAirSide = clipPlane(exitPoint, normalOut, SURFACE_OVERLAP);
                VolumetricBeam exitBeam = new VolumetricBeam(
                        exitCone.origin.x, exitCone.origin.y, exitCone.origin.z,
                        exitCone.axis, remainingFromExit, exitCone.angleDeg(),
                        exitCone.startOffset, baseR, baseG, baseB,
                        beam.brightness() * (float) Math.max(0.0, 1.0 - glassFresnel)
                                * apertureScale,
                        null, beam.ignoreRootEntityId(), false, exitAirSide,
                        (float) exitDist, beam.range(), primaryNorm,
                        exitCone.aspectY, exitCone.sideHint);
                addCapped(out, exitBeam, maxTotal);
            }
            return;
        }

        // 5. Case B — non-parallel exit face (glass corner / prism): sharp bend, TIR & dispersion.
        emitGlassInternal(beam, insideCone, entryFacePoint, normalIn,
                exitPoint, normalOut, primaryNorm, baseR, baseG, baseB,
                internalBrightness, entryDist, out, maxTotal);
        emitPrismExit(beam, trace, level, incident, normalIn, normalOut, insideCone, tanHalf,
                internalBrightness, primaryNorm, baseR, baseG, baseB, glassFresnel,
                exitDist, remainingFromExit, mouthRadiusExit, apertureScale, apertureLimit,
                sideHint, out, maxTotal);
    }

    private static void emitPrismExit(VolumetricBeam beam, AxisTrace trace, ClientLevel level,
                                      Vector3f incident, Vector3f normalIn, Vector3f normalOut,
                                      ConeState initialCone, float tanHalf,
                                      float internalBrightness, float primaryNorm,
                                      float baseR, float baseG, float baseB, double glassFresnel,
                                      double exitDist, float remaining, float mouthRadius,
                                      float apertureScale, float apertureLimit,
                                      Vector3f sideHint, List<VolumetricBeam> out, int maxTotal) {
        ConeState curCone = initialCone;
        Vector3f curInside = new Vector3f(initialCone.axis);
        Vector3f curPoint = new Vector3f(trace.exitPoint());
        Vector3f curNormalOut = new Vector3f(normalOut);
        double curDist = exitDist;
        float curRemaining = remaining;
        float curMouthRadius = mouthRadius;
        float tintR = 1.0f;
        float tintG = 1.0f;
        float tintB = 1.0f;
        boolean hadTir = false;

        for (int bounce = 0; bounce <= 3; bounce++) {
            double cosI2 = clamp(curInside.dot(curNormalOut), 0.0, 1.0);
            double etaOut = IOR_GLASS / IOR_AIR;
            double sinT2Sq = etaOut * etaOut * (1.0 - cosI2 * cosI2);
            if (sinT2Sq >= 1.0) {
                // Glass TIR: exact mirror cone reflected across the bounce face.
                hadTir = true;
                Vector3f tirDir = reflect(curInside, curNormalOut);
                Vector3f prevPoint = new Vector3f(curPoint);
                Vector3f prevNormalOut = new Vector3f(curNormalOut);
                double prevDist = curDist;
                ConeState tirCone = reflectConeState(curCone, prevPoint, prevNormalOut);
                GlassPath next = traceInsideGlass(level, curPoint, tirDir,
                        Math.max(0.1, beam.range() - curDist));
                if (next == null) {
                    emitFallbackTir(beam, curPoint, tirDir, curNormalOut, tanHalf, primaryNorm,
                            clamp01(baseR * tintR), clamp01(baseG * tintG),
                            clamp01(baseB * tintB), curDist, curRemaining, curMouthRadius,
                            0.55f * apertureScale, sideHint, out, maxTotal);
                    return;
                }
                if (tirCone == null) {
                    float tanHalfIn = clamp(tanHalf / IOR_GLASS, 0.03f, 2.0f);
                    tirCone = new ConeState(new Vector3f(prevPoint), new Vector3f(tirDir),
                            -curMouthRadius / tanHalfIn, tanHalfIn, 1.0f,
                            safeCrossDir(tirDir, prevNormalOut, sideHint));
                }
                emitGlassInternal(beam, tirCone, prevPoint, prevNormalOut,
                        next.exitPoint(), next.exitNormal(), primaryNorm,
                        clamp01(baseR * tintR * next.tintR()),
                        clamp01(baseG * tintG * next.tintG()),
                        clamp01(baseB * tintB * next.tintB()), internalBrightness,
                        prevDist, out, maxTotal);
                curCone = tirCone;
                curInside = new Vector3f(tirCone.axis);
                curPoint = new Vector3f(next.exitPoint());
                curNormalOut = new Vector3f(next.exitNormal());
                curDist += next.distFromStart();
                curRemaining = Math.max(1.0f, (float) (beam.range() - curDist));
                curMouthRadius = Math.max(0.001f,
                        tanHalf * (float) (curDist - beam.startOffset()));
                tintR = clamp01(tintR * next.tintR());
                tintG = clamp01(tintG * next.tintG());
                tintB = clamp01(tintB * next.tintB());
                if (next.nextCode() == CODE_OPAQUE) {
                    handleGlassOpaqueExit(beam, level, curCone, prevPoint, prevNormalOut,
                            curPoint, curNormalOut,
                            next.exitCellX(), next.exitCellY(), next.exitCellZ(),
                            primaryNorm, clamp01(baseR * tintR), clamp01(baseG * tintG),
                            clamp01(baseB * tintB), internalBrightness, prevDist, curDist,
                            glassFresnel, apertureScale, sideHint, true, out, maxTotal);
                    return;
                }
                if (next.nextCode() >= 20) {
                    return;
                }
                if (next.nextCode() == CODE_WATER) {
                    emitGlassToWater(beam, curCone, curPoint, curNormalOut, curRemaining,
                            curDist, primaryNorm, clamp01(baseR * tintR),
                            clamp01(baseG * tintG), clamp01(baseB * tintB),
                            glassFresnel, apertureScale,
                            safeCrossDir(curInside, curNormalOut, sideHint), out, maxTotal, 1.0f);
                    return;
                }
                if (next.nextCode() != CODE_AIR) {
                    return;
                }
                continue;
            }

            // Refracts out of the prism face: emit 5 physically dispersed spectral cones.
            Vector3f exitSideHint = safeCrossDir(curInside, curNormalOut, sideHint);
            float r = clamp01(baseR * tintR);
            float g = clamp01(baseG * tintG);
            float b = clamp01(baseB * tintB);
            float spectralMouth = (apertureLimit > 0.0f)
                    ? Math.max(0.001f, Math.min(curMouthRadius, apertureLimit))
                    : curMouthRadius;
            for (int band = 0; band < SPECTRAL_IORS.length; band++) {
                double ior = SPECTRAL_IORS[band];
                PrismResult res = !hadTir
                        ? traceThroughGlass(incident, normalIn, curNormalOut, tanHalf, ior)
                        : exitRefractFromInside(curInside, curNormalOut, tanHalf, ior);
                float[] color = SPECTRAL_COLORS[band];
                emitSpectralCone(beam, curPoint, curNormalOut, res,
                        color[0], color[1], color[2], r, g, b, primaryNorm,
                        curDist, curRemaining, spectralMouth, exitSideHint,
                        SPECTRAL_BRIGHTNESS * apertureScale, out, maxTotal);
            }
            return;
        }

        // Too many bounces: emit the current internal direction as a visible deflected beam.
        emitFallbackTir(beam, curPoint, curInside, curNormalOut, tanHalf, primaryNorm,
                clamp01(baseR * tintR), clamp01(baseG * tintG), clamp01(baseB * tintB),
                curDist, curRemaining,
                (apertureLimit > 0.0f)
                        ? Math.min(curMouthRadius, apertureLimit) : curMouthRadius,
                0.55f * apertureScale, sideHint, out, maxTotal);
    }

    private static void emitGlassToWater(VolumetricBeam beam, ConeState glassCone,
                                         Vector3f point, Vector3f normalOut,
                                         float remaining, double exitDist, float primaryNorm,
                                         float baseR, float baseG, float baseB,
                                         double glassFresnel, float apertureScale,
                                         Vector3f sideHint,
                                         List<VolumetricBeam> out, int maxTotal,
                                         float brightnessFactor) {
        Vector3f exitIncidentNormal = new Vector3f(normalOut).negate();
        double cosI2 = clamp(-glassCone.axis.dot(exitIncidentNormal), 0.0, 1.0);
        double eta = IOR_GLASS / IOR_WATER;
        double sinT2Sq = eta * eta * (1.0 - cosI2 * cosI2);
        Vector3f refractedDir;
        double cosT2;
        if (sinT2Sq >= 1.0) {
            // Physically unreachable for air-entered glass, but keep a safe fallback.
            refractedDir = reflect(glassCone.axis, exitIncidentNormal);
            cosT2 = cosI2;
        } else {
            cosT2 = Math.sqrt(Math.max(0.0, 1.0 - sinT2Sq));
            refractedDir = refract(glassCone.axis, exitIncidentNormal, eta, cosI2, cosT2);
        }
        PlaneEllipse exitEllipse = conePlaneEllipse(glassCone, point, exitIncidentNormal);
        ConeState waterCone = exitEllipse == null ? null
                : buildRefractedCone(exitEllipse, point, exitIncidentNormal, refractedDir,
                cosT2, glassCone.tanHalf, eta);
        if (waterCone == null) {
            float tanHalf2 = clamp((float) (glassCone.tanHalf * eta), 0.04f, 2.0f);
            float mouth = Math.max(0.001f, glassCone.tanHalf
                    * Math.max(0.001f, -glassCone.startOffset));
            waterCone = new ConeState(new Vector3f(point), new Vector3f(refractedDir),
                    -mouth / tanHalf2, tanHalf2,
                    clamp((float) (cosT2 / Math.max(cosI2, 0.22)), 0.45f, 3.2f),
                    safeCrossDir(glassCone.axis, normalOut, sideHint));
        }
        Vector4f waterSide = clipPlane(point, normalOut, SURFACE_OVERLAP);
        VolumetricBeam underwater = new VolumetricBeam(
                waterCone.origin.x, waterCone.origin.y, waterCone.origin.z,
                waterCone.axis, remaining, waterCone.angleDeg(), waterCone.startOffset,
                baseR, baseG, baseB,
                beam.brightness() * (float) Math.max(0.0, 1.0 - glassFresnel)
                        * apertureScale * Math.max(0.0f, brightnessFactor),
                null, beam.ignoreRootEntityId(), true, waterSide,
                (float) exitDist, beam.range(), primaryNorm,
                waterCone.aspectY, waterCone.sideHint);
        addCapped(out, underwater, maxTotal);
    }

    /**
     * v1.10.4: glass interior ray ends on an opaque block flush behind the glass.
     * Non-reflective walls (stone / wood / concrete / deepslate ...) simply absorb the
     * beam: no wall reflection is generated, and the internal segment's deferred
     * surfaceLight now illuminates the wall directly behind the glass.
     * Specular vanilla walls (metal / quartz / smooth-polished) act as a true silvered
     * glass mirror: the exact cone is reflected off the wall face, traced back through
     * the glass and refracted back out into air / water by Snell's law.
     */
    private static void handleGlassOpaqueExit(VolumetricBeam beam, ClientLevel level,
                                              ConeState insideCone,
                                              Vector3f startPoint, Vector3f startNormalOut,
                                              Vector3f endPoint, Vector3f endNormalOut,
                                              int exitCellX, int exitCellY, int exitCellZ,
                                              float primaryNorm,
                                              float baseR, float baseG, float baseB,
                                              float internalBrightness,
                                              double startPathOffset, double wallPathOffset,
                                              double glassFresnel, float apertureScale,
                                              Vector3f sideHint, boolean incomingAlreadyEmitted,
                                              List<VolumetricBeam> out, int maxTotal) {
        if (!incomingAlreadyEmitted) {
            emitGlassInternal(beam, insideCone, startPoint, startNormalOut,
                    endPoint, endNormalOut, primaryNorm, baseR, baseG, baseB,
                    internalBrightness, startPathOffset, out, maxTotal);
        }
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        SpecularProps wallSpec = specularProps(level, exitCellX, exitCellY, exitCellZ, pos);
        if (!(wallSpec.reflectivity() > 0.0f)) {
            return;
        }
        Vector3f wallNormal = new Vector3f(endNormalOut).negate();
        ConeState reflCone = reflectConeState(insideCone, endPoint, wallNormal);
        if (reflCone == null) {
            Vector3f reflDir = reflect(new Vector3f(insideCone.axis).normalize(), wallNormal);
            float tanHalfIn = clamp(insideCone.tanHalf, 0.03f, 2.0f);
            float mouth = Math.max(0.001f,
                    tanHalfIn * Math.max(0.001f, -insideCone.startOffset));
            reflCone = new ConeState(new Vector3f(endPoint), reflDir,
                    -mouth / tanHalfIn, tanHalfIn, 1.0f,
                    safeCrossDir(reflDir, wallNormal, sideHint));
        }
        GlassPath back = traceInsideGlass(level, new Vector3f(endPoint),
                new Vector3f(reflCone.axis),
                Math.max(0.1, beam.range() - wallPathOffset));
        if (back == null) {
            return;
        }
        float reflR = clamp01(baseR * wallSpec.tintR() * back.tintR());
        float reflG = clamp01(baseG * wallSpec.tintG() * back.tintG());
        float reflB = clamp01(baseB * wallSpec.tintB() * back.tintB());
        float reflBrightness = internalBrightness * wallSpec.reflectivity();
        Vector3f wallPoint = new Vector3f(endPoint);
        Vector3f glassOutwardAtWall = new Vector3f(endNormalOut);
        Vector3f backExitPoint = new Vector3f(back.exitPoint());
        Vector3f backExitNormal = new Vector3f(back.exitNormal());
        emitGlassInternal(beam, reflCone, wallPoint, glassOutwardAtWall,
                backExitPoint, backExitNormal, primaryNorm, reflR, reflG, reflB,
                reflBrightness, wallPathOffset, out, maxTotal);

        double exitDist = wallPathOffset + back.distFromStart();
        float remaining = Math.max(1.0f, (float) (beam.range() - exitDist));
        Vector3f backSideHint = safeCrossDir(reflCone.axis, backExitNormal, sideHint);
        if (back.nextCode() == CODE_AIR) {
            Vector3f exitIncidentNormal = new Vector3f(backExitNormal).negate();
            double cosI2 = clamp(-reflCone.axis.dot(exitIncidentNormal), 0.0, 1.0);
            double etaOut = IOR_GLASS / IOR_AIR;
            double sinT2Sq = etaOut * etaOut * (1.0 - cosI2 * cosI2);
            if (sinT2Sq >= 1.0) {
                return;
            }
            double cosT2 = Math.sqrt(Math.max(0.0, 1.0 - sinT2Sq));
            Vector3f exitDir = refract(reflCone.axis, exitIncidentNormal, etaOut, cosI2, cosT2);
            PlaneEllipse exitEllipse = conePlaneEllipse(reflCone, backExitPoint,
                    exitIncidentNormal);
            ConeState outCone = exitEllipse == null ? null
                    : buildRefractedCone(exitEllipse, backExitPoint, exitIncidentNormal,
                    exitDir, cosT2, reflCone.tanHalf, etaOut);
            if (outCone == null) {
                float tanHalf2 = clamp((float) (reflCone.tanHalf * etaOut), 0.04f, 2.0f);
                float mouth = Math.max(0.001f, reflCone.tanHalf
                        * Math.max(0.001f, -reflCone.startOffset));
                outCone = new ConeState(new Vector3f(backExitPoint), new Vector3f(exitDir),
                        -mouth / tanHalf2, tanHalf2,
                        clamp((float) (cosT2 / Math.max(cosI2, 0.22)), 0.45f, 3.2f),
                        backSideHint);
            }
            Vector4f airSide = clipPlane(backExitPoint, backExitNormal, SURFACE_OVERLAP);
            VolumetricBeam outgoing = new VolumetricBeam(
                    outCone.origin.x, outCone.origin.y, outCone.origin.z,
                    outCone.axis, remaining, outCone.angleDeg(), outCone.startOffset,
                    reflR, reflG, reflB,
                    beam.brightness() * (float) Math.max(0.0, 1.0 - glassFresnel)
                            * apertureScale * wallSpec.reflectivity(),
                    null, beam.ignoreRootEntityId(), false, airSide,
                    (float) exitDist, beam.totalRange(), primaryNorm,
                    outCone.aspectY, outCone.sideHint);
            addCapped(out, outgoing, maxTotal);
        } else if (back.nextCode() == CODE_WATER) {
            emitGlassToWater(beam, reflCone, backExitPoint, backExitNormal, remaining,
                    exitDist, primaryNorm, reflR, reflG, reflB, glassFresnel,
                    apertureScale, backSideHint, out, maxTotal, wallSpec.reflectivity());
        }
    }

    /**
     * Emit one visible refracted beam segment travelling INSIDE glass, clipped between
     * its start face and end face. Both clip planes keep the glass side of the interface.
     */
    private static void emitGlassInternal(VolumetricBeam beam, ConeState cone,
                                          Vector3f startPoint, Vector3f startNormalOut,
                                          Vector3f endPoint, Vector3f endNormalOut,
                                          float primaryNorm, float baseR, float baseG, float baseB,
                                          float brightnessScale, double pathOffset,
                                          List<VolumetricBeam> out, int maxTotal) {
        if (cone == null || !(cone.tanHalf > 0.0f)) {
            return;
        }
        Vector3f startOut = new Vector3f(startNormalOut).normalize();
        Vector3f endOut = new Vector3f(endNormalOut).normalize();
        Vector3f dir = new Vector3f(cone.axis).normalize();
        double denom = dir.dot(endOut);
        double lambdaEnd = 1.0;
        if (Math.abs(denom) > 1.0e-4) {
            double endOffset = (endPoint.x - cone.origin.x) * endOut.x
                    + (endPoint.y - cone.origin.y) * endOut.y
                    + (endPoint.z - cone.origin.z) * endOut.z;
            lambdaEnd = endOffset / denom;
        }
        if (!(lambdaEnd > 0.0) || !Double.isFinite(lambdaEnd)) {
            lambdaEnd = 1.0;
        }
        float mouthSide = Math.max(0.001f,
                cone.tanHalf * Math.max(0.001f, -cone.startOffset));
        float range = (float) Math.max(0.5,
                lambdaEnd + 1.0 + mouthSide * Math.max(1.0f, cone.aspectY) * 2.5);
        Vector4f clipStart = clipPlane(startPoint, new Vector3f(startOut).negate(), SURFACE_OVERLAP);
        Vector4f clipEnd = clipPlane(endPoint, new Vector3f(endOut).negate(), SURFACE_OVERLAP);
        VolumetricBeam internal = new VolumetricBeam(
                cone.origin.x, cone.origin.y, cone.origin.z,
                dir, range, angleDegFromTanHalf(cone.tanHalf), cone.startOffset,
                clamp01(baseR), clamp01(baseG), clamp01(baseB),
                beam.brightness() * Math.max(0.0f, brightnessScale),
                null, beam.ignoreRootEntityId(), false, clipStart,
                (float) Math.max(0.0, pathOffset), beam.range(), primaryNorm,
                clamp(cone.aspectY, 0.25f, 3.5f), cone.sideHint, clipEnd, true);
        addCapped(out, internal, maxTotal);
    }

    private static void emitSpectralCone(VolumetricBeam beam, Vector3f point, Vector3f normalOut,
                                         PrismResult res, float colorR, float colorG, float colorB,
                                         float baseR, float baseG, float baseB, float primaryNorm,
                                         double exitDist, float remaining, float mouthRadius,
                                         Vector3f sideHint, float brightnessFactor,
                                         List<VolumetricBeam> out, int maxTotal) {
        float tanHalf2 = clamp(res.tanHalf(), 0.03f, 2.5f);
        float startOffset2 = -mouthRadius / tanHalf2;
        Vector4f clip = res.tir()
                ? clipPlane(point, new Vector3f(normalOut).negate(), SURFACE_OVERLAP)
                : clipPlane(point, normalOut, SURFACE_OVERLAP);
        VolumetricBeam child = new VolumetricBeam(
                point.x, point.y, point.z, res.direction(), remaining,
                angleDegFromTanHalf(tanHalf2), startOffset2,
                clamp01(baseR * colorR), clamp01(baseG * colorG), clamp01(baseB * colorB),
                beam.brightness() * brightnessFactor,
                null, beam.ignoreRootEntityId(), false, clip,
                (float) exitDist, beam.range(), primaryNorm,
                clamp(res.aspectY(), 0.25f, 3.2f), sideHint);
        addCapped(out, child, maxTotal);
    }

    private static void emitFallbackTir(VolumetricBeam beam, Vector3f point, Vector3f dir,
                                        Vector3f normalOut, float tanHalf, float primaryNorm,
                                        float baseR, float baseG, float baseB,
                                        double exitDist, float remaining, float mouthRadius,
                                        float brightnessFactor, Vector3f sideHint,
                                        List<VolumetricBeam> out, int maxTotal) {
        float tanHalf2 = Math.max(0.03f, Math.min(tanHalf, 2.5f));
        float startOffset2 = -mouthRadius / tanHalf2;
        Vector4f clip = clipPlane(point, new Vector3f(normalOut).negate(), SURFACE_OVERLAP);
        VolumetricBeam child = new VolumetricBeam(
                point.x, point.y, point.z, dir, remaining,
                angleDegFromTanHalf(tanHalf2), startOffset2,
                clamp01(baseR), clamp01(baseG), clamp01(baseB),
                beam.brightness() * brightnessFactor, null, beam.ignoreRootEntityId(),
                false, clip, (float) exitDist, beam.range(), primaryNorm, 1.0f, sideHint);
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
                            hitPoint, null, normalIncident, null, tintR, tintG, tintB, CODE_WATER,
                            0, 0, 0, 0, 0, 0, null);
                }
                if (nextCode == CODE_AIR) {
                    continue;
                }
                if (nextCode == CODE_OPAQUE) {
                    SpecularProps spec = specularProps(level, cellX, cellY, cellZ, pos);
                    if (spec.reflectivity() > 0.0f) {
                        return new AxisTrace(TraceType.AIR_TO_MIRROR, tNext, 0.0,
                                hitPoint, null, normalIncident, null, tintR, tintG, tintB,
                                CODE_OPAQUE, cellX, cellY, cellZ, cellX, cellY, cellZ, spec);
                    }
                    break;
                }
                if (nextCode >= 20) {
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
                            glassPath.nextCode(), cellX, cellY, cellZ,
                            glassPath.exitCellX(), glassPath.exitCellY(), glassPath.exitCellZ(),
                            null);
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
                            hitPoint, null, normalIncident, null, tintR, tintG, tintB, CODE_AIR,
                            0, 0, 0, 0, 0, 0, null);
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
                    hasTint[0] ? tint[2] : 1.0f,
                    cellX, cellY, cellZ);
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
    /** v1.12.0: shared glass classifier (0 = not glass, 2 clear, 3..18 stained). */
    public static byte glassCode(Block block) {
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

    /** v1.12.0: shared stained-glass DyeColor lookup (code 3..18 -> id code-3). */
    public static float[] dyeRgb(int code) {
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
    // Exact interface ellipse / cone-plane alignment helpers
    // ------------------------------------------------------------------

    /**
     * Exact footprint ellipse of a diverging circular cone on a flat interface plane
     * (see the v1.10.3 ellipse-center correction). {@code normalIncident} faces the
     * incident medium, so {@code axis · normalIncident = -cosI}.
     */
    private static InterfaceEllipse circularIncomingEllipse(Vector3f axis, float tanHalf,
                                                            float startOffset, double hitDist,
                                                            Vector3f hitPoint,
                                                            Vector3f normalIncident,
                                                            Vector3f sideHint) {
        Vector3f incident = new Vector3f(axis).normalize();
        Vector3f normal = new Vector3f(normalIncident).normalize();
        double cosI = clamp(-incident.dot(normal), 1.0e-4, 1.0);
        double sinI = Math.sqrt(Math.max(0.0, 1.0 - cosI * cosI));
        Vector3f side = sideHint != null && finite(sideHint) && sideHint.lengthSquared() > 1.0e-10f
                ? new Vector3f(sideHint).normalize()
                : new Vector3f(incident).cross(normal);
        if (!finite(side) || side.lengthSquared() < 1.0e-10f) {
            side = VolumetricBeam.basis(incident)[0];
        }
        side.normalize();
        Vector3f tHat = planeTangent(incident, normal, side);
        double D = Math.max(1.0e-4, hitDist - startOffset);
        double R = D * Math.max(0.0, tanHalf);
        double dNear = R / Math.max(cosI + tanHalf * sinI, 1.0e-4);
        double dFar = R / Math.max(cosI - tanHalf * sinI, 0.18 * cosI);
        double centerShift = 0.5 * (dFar - dNear);
        Vector3f center = new Vector3f(hitPoint).fma((float) centerShift, tHat);
        double a = 0.5 * (dFar + dNear);
        double b = Math.sqrt(Math.max(0.0, dNear * dFar)) * cosI;
        if (!(a > 1.0e-6) || !Double.isFinite(a)) {
            a = Math.max(0.001, R);
        }
        if (!(b > 1.0e-6) || !Double.isFinite(b)) {
            b = Math.max(0.001, R * cosI);
        }
        return new InterfaceEllipse(center, tHat, side, a, b, cosI, sinI);
    }

    private static Vector3f planeTangent(Vector3f axis, Vector3f normal, Vector3f side) {
        Vector3f t = new Vector3f(axis).fma(-axis.dot(normal), normal);
        if (!finite(t) || t.lengthSquared() < 1.0e-8f) {
            t = new Vector3f(normal).cross(side);
        }
        if (!finite(t) || t.lengthSquared() < 1.0e-8f) {
            t = new Vector3f(normal).cross(new Vector3f(1.0f, 0.0f, 0.0f));
        }
        if (!finite(t) || t.lengthSquared() < 1.0e-8f) {
            t = new Vector3f(normal).cross(new Vector3f(0.0f, 1.0f, 0.0f));
        }
        t.normalize();
        return t;
    }

    private static double support(InterfaceEllipse ellipse, Vector3f axis) {
        double c1 = ellipse.tHat.dot(axis);
        double c2 = ellipse.side.dot(axis);
        return Math.sqrt(ellipse.a * ellipse.a * c1 * c1
                + ellipse.b * ellipse.b * c2 * c2);
    }

    private static double support(PlaneEllipse ellipse, Vector3f axis) {
        double c1 = ellipse.majorDir.dot(axis);
        double c2 = ellipse.minorDir.dot(axis);
        return Math.sqrt(ellipse.a * ellipse.a * c1 * c1
                + ellipse.b * ellipse.b * c2 * c2);
    }

    private static PlaneEllipse toPlaneEllipse(InterfaceEllipse ellipse) {
        return new PlaneEllipse(ellipse.center, ellipse.tHat, ellipse.side,
                ellipse.a, ellipse.b);
    }

    /**
     * Build the refracted cone whose footprint on the interface plane matches the
     * incoming ellipse exactly (same center, semi-major axis and semi-minor axis).
     *
     * @param eta refractive index ratio {@code n_incident / n_out} (so the small-angle
     *            half-angle becomes {@code tanHalfIncoming * eta})
     */
    private static ConeState buildRefractedCone(PlaneEllipse incoming, Vector3f planePoint,
                                                Vector3f normalFacingIncident,
                                                Vector3f outDir, double cosT,
                                                double tanHalfIncoming, double eta) {
        if (incoming == null || outDir == null) {
            return null;
        }
        Vector3f normal = new Vector3f(normalFacingIncident).normalize();
        Vector3f axis = new Vector3f(outDir).normalize();
        double cosOut = -axis.dot(normal);
        if (!(cosOut > 1.0e-4) || !Double.isFinite(cosOut)) {
            cosOut = cosT;
        }
        cosOut = clamp(cosOut, 1.0e-4, 1.0);
        double sinT = Math.sqrt(Math.max(0.0, 1.0 - cosOut * cosOut));
        Vector3f tHat = planeTangent(axis, normal, incoming.minorDir);
        Vector3f side = new Vector3f(axis).cross(normal);
        if (!finite(side) || side.lengthSquared() < 1.0e-10f) {
            side = new Vector3f(incoming.minorDir);
        }
        side.normalize();
        double targetA = support(incoming, tHat);
        double targetB = Math.max(support(incoming, side), 1.0e-4);
        if (!(targetA > 0.0) || !Double.isFinite(targetA)) {
            targetA = Math.max(targetB, 0.001);
        }
        float tanHalf2 = clamp((float) (tanHalfIncoming * eta), 0.04f, 2.0f);
        double aspectY = clamp((targetA * cosOut) / targetB, 0.35, 3.5);
        for (int iter = 0; iter < 2; iter++) {
            double tanY = tanHalf2 * aspectY;
            double denom = Math.max(cosOut * cosOut - (tanY * sinT) * (tanY * sinT),
                    0.12 * cosOut * cosOut);
            aspectY = clamp((targetA * denom) / Math.max(targetB * cosOut, 1.0e-4),
                    0.35, 3.5);
        }
        double tanYFinal = tanHalf2 * aspectY;
        double denomFinal = Math.max(cosOut * cosOut
                        - (tanYFinal * sinT) * (tanYFinal * sinT),
                0.12 * cosOut * cosOut);
        double cOut = (aspectY * targetB * tanYFinal * sinT) / denomFinal;
        Vector3f origin = new Vector3f(incoming.center).fma((float) (-cOut), tHat);
        double off = (origin.x - planePoint.x) * normal.x
                + (origin.y - planePoint.y) * normal.y
                + (origin.z - planePoint.z) * normal.z;
        origin.fma((float) (-off), normal);
        float startOffset = (float) (-targetB / Math.max(tanHalf2, 1.0e-4));
        if (!finite(origin) || !Float.isFinite(startOffset) || !Float.isFinite((float) aspectY)) {
            return null;
        }
        return new ConeState(origin, axis, startOffset, tanHalf2, (float) aspectY, side);
    }

    private static VirtualAperture buildVirtualAperture(Vector3f incident, float tanHalf,
                                                        Vector3f sideHint, Vector3f planePoint,
                                                        Vector3f normalIn, Vector3f clampedEntry,
                                                        float hitU, float hitV,
                                                        float initialApertureR, GlassFace face) {
        float apertureR = Math.max(0.02f, initialApertureR);
        ConeState probe = null;
        PlaneEllipse probeEllipse = null;
        for (int iter = 0; iter < 4; iter++) {
            float startOffset = -apertureR / Math.max(tanHalf, 1.0e-4f);
            probe = new ConeState(new Vector3f(clampedEntry), new Vector3f(incident),
                    startOffset, tanHalf, 1.0f, new Vector3f(sideHint));
            probeEllipse = conePlaneEllipse(probe, planePoint, normalIn);
            if (probeEllipse == null) {
                break;
            }
            float extU = (float) support(probeEllipse, face.uAxis);
            float extV = (float) support(probeEllipse, face.vAxis);
            float fit = Math.min(1.0f, Math.min(face.halfU * 0.98f / Math.max(extU, 1.0e-4f),
                    face.halfV * 0.98f / Math.max(extV, 1.0e-4f)));
            if (fit < 0.999f) {
                apertureR = Math.max(0.02f, apertureR * Math.max(0.1f, fit));
                continue;
            }
            break;
        }
        if (probeEllipse == null || probe == null) {
            Vector3f side = new Vector3f(sideHint);
            side.fma(-side.dot(incident), incident);
            if (!finite(side) || side.lengthSquared() < 1.0e-10f) {
                side = new Vector3f(incident).cross(normalIn);
            }
            side.normalize();
            Vector3f tHat = planeTangent(incident, normalIn, side);
            probeEllipse = new PlaneEllipse(new Vector3f(clampedEntry), tHat, side,
                    apertureR, apertureR);
            probe = new ConeState(new Vector3f(clampedEntry), new Vector3f(incident),
                    -apertureR / Math.max(tanHalf, 1.0e-4f), tanHalf, 1.0f,
                    new Vector3f(sideHint));
        }
        Vector3f shift = new Vector3f(probeEllipse.center).sub(clampedEntry);
        float extU = (float) support(probeEllipse, face.uAxis);
        float extV = (float) support(probeEllipse, face.vAxis);
        float cU = clamp(hitU, face.uMin + extU, face.uMax - extU);
        float cV = clamp(hitV, face.vMin + extV, face.vMax - extV);
        Vector3f centerPoint = new Vector3f(planePoint)
                .fma(cU - planePoint.dot(face.uAxis), face.uAxis)
                .fma(cV - planePoint.dot(face.vAxis), face.vAxis);
        Vector3f originOnPlane = new Vector3f(centerPoint).sub(shift);
        double off = (originOnPlane.x - planePoint.x) * normalIn.x
                + (originOnPlane.y - planePoint.y) * normalIn.y
                + (originOnPlane.z - planePoint.z) * normalIn.z;
        originOnPlane.fma((float) (-off), normalIn);
        float startOffset = -apertureR / Math.max(tanHalf, 1.0e-4f);
        ConeState cone = new ConeState(originOnPlane, new Vector3f(incident), startOffset,
                tanHalf, 1.0f, new Vector3f(sideHint));
        PlaneEllipse ellipse = new PlaneEllipse(centerPoint, probeEllipse.majorDir,
                probeEllipse.minorDir, probeEllipse.a, probeEllipse.b);
        return new VirtualAperture(cone, ellipse, apertureR, originOnPlane);
    }

    private static float apertureBrightnessScale(float apertureR, float mouthRadiusEntry) {
        float ratio = clamp(apertureR / Math.max(mouthRadiusEntry, 1.0e-3f), 0.0f, 1.0f);
        return clamp(0.55f + 0.45f * ratio, 0.55f, 1.0f);
    }

    /**
     * Scan up to ±8 blocks around the entry cell along the two cardinal tangent axes
     * of the glass face and return the bounding rectangle of the connected exposed
     * glass face (glass 2..18 with a non-solid neighbor on the outward face side).
     */
    private static GlassFace scanGlassFace(ClientLevel level, int entryCellX, int entryCellY,
                                           int entryCellZ, Vector3f normalIn, Vector3f point) {
        Vector3f uAxis;
        Vector3f vAxis;
        if (Math.abs(normalIn.x) > 0.5f) {
            uAxis = new Vector3f(0.0f, 1.0f, 0.0f);
            vAxis = new Vector3f(0.0f, 0.0f, 1.0f);
        } else if (Math.abs(normalIn.y) > 0.5f) {
            uAxis = new Vector3f(1.0f, 0.0f, 0.0f);
            vAxis = new Vector3f(0.0f, 0.0f, 1.0f);
        } else {
            uAxis = new Vector3f(1.0f, 0.0f, 0.0f);
            vAxis = new Vector3f(0.0f, 1.0f, 0.0f);
        }
        int ux = Math.round(uAxis.x);
        int uy = Math.round(uAxis.y);
        int uz = Math.round(uAxis.z);
        int vx = Math.round(vAxis.x);
        int vy = Math.round(vAxis.y);
        int vz = Math.round(vAxis.z);
        int nx = Math.round(normalIn.x);
        int ny = Math.round(normalIn.y);
        int nz = Math.round(normalIn.z);
        int baseU = entryCellX * ux + entryCellY * uy + entryCellZ * uz;
        int baseV = entryCellX * vx + entryCellY * vy + entryCellZ * vz;

        int minDu = 0;
        int maxDu = 0;
        int minDv = 0;
        int maxDv = 0;
        boolean[] seen = new boolean[17 * 17];
        int[] queueDu = new int[17 * 17];
        int[] queueDv = new int[17 * 17];
        int head = 0;
        int tail = 0;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        if (isExposedGlassFace(level, entryCellX, entryCellY, entryCellZ, nx, ny, nz, pos)) {
            int idx = 8 * 17 + 8;
            seen[idx] = true;
            queueDu[tail] = 0;
            queueDv[tail] = 0;
            tail++;
        } else {
            minDu = maxDu = minDv = maxDv = 0;
        }
        int[] stepU = {1, -1, 0, 0};
        int[] stepV = {0, 0, 1, -1};
        while (head < tail) {
            int du = queueDu[head];
            int dv = queueDv[head];
            head++;
            minDu = Math.min(minDu, du);
            maxDu = Math.max(maxDu, du);
            minDv = Math.min(minDv, dv);
            maxDv = Math.max(maxDv, dv);
            for (int dir = 0; dir < 4; dir++) {
                int ndu = du + stepU[dir];
                int ndv = dv + stepV[dir];
                if (ndu < -8 || ndu > 8 || ndv < -8 || ndv > 8) {
                    continue;
                }
                int nidx = (ndu + 8) * 17 + (ndv + 8);
                if (seen[nidx]) {
                    continue;
                }
                int cx = entryCellX + ndu * ux + ndv * vx;
                int cy = entryCellY + ndu * uy + ndv * vy;
                int cz = entryCellZ + ndu * uz + ndv * vz;
                if (!isExposedGlassFace(level, cx, cy, cz, nx, ny, nz, pos)) {
                    continue;
                }
                seen[nidx] = true;
                queueDu[tail] = ndu;
                queueDv[tail] = ndv;
                tail++;
            }
        }
        float uMin = baseU + minDu;
        float uMax = baseU + maxDu + 1.0f;
        float vMin = baseV + minDv;
        float vMax = baseV + maxDv + 1.0f;
        float halfU = 0.5f * (uMax - uMin);
        float halfV = 0.5f * (vMax - vMin);
        float hitU = point.dot(uAxis);
        float hitV = point.dot(vAxis);
        float centerU = 0.5f * (uMin + uMax);
        float centerV = 0.5f * (vMin + vMax);
        Vector3f center = new Vector3f(point)
                .fma(centerU - hitU, uAxis)
                .fma(centerV - hitV, vAxis);
        return new GlassFace(uMin, uMax, vMin, vMax, halfU, halfV, center, uAxis, vAxis);
    }

    private static boolean isExposedGlassFace(ClientLevel level, int x, int y, int z,
                                              int nx, int ny, int nz,
                                              BlockPos.MutableBlockPos pos) {
        int code = cellCode(level, x, y, z, pos);
        if (code < 2 || code > 18) {
            return false;
        }
        int neighbor = cellCode(level, x + nx, y + ny, z + nz, pos);
        return neighbor == CODE_AIR || neighbor == CODE_WATER;
    }

    /**
     * Generic exact cone-plane intersection ellipse for an elliptical cone (used for
     * glass-interior / exit-face ellipses where the incoming cone is already stretched).
     */
    private static PlaneEllipse conePlaneEllipse(ConeState cone, Vector3f planePoint,
                                                 Vector3f planeNormal) {
        if (cone == null || planePoint == null || planeNormal == null) {
            return null;
        }
        Vector3f u = new Vector3f(cone.axis).normalize();
        Vector3f side = null;
        if (cone.sideHint != null && finite(cone.sideHint)) {
            side = new Vector3f(cone.sideHint);
            side.fma(-side.dot(u), u);
            if (!finite(side) || side.lengthSquared() < 1.0e-10f) {
                side = null;
            } else {
                side.normalize();
            }
        }
        if (side == null) {
            side = VolumetricBeam.basis(u)[0];
        }
        Vector3f side2 = new Vector3f(u).cross(side);
        if (!finite(side2) || side2.lengthSquared() < 1.0e-10f) {
            return null;
        }
        side2.normalize();
        Vector3f normal = new Vector3f(planeNormal);
        if (normal.lengthSquared() < 1.0e-10f) {
            return null;
        }
        normal.normalize();
        Vector3f ref = Math.abs(normal.y) < 0.9f
                ? new Vector3f(0.0f, 1.0f, 0.0f) : new Vector3f(1.0f, 0.0f, 0.0f);
        Vector3f e1 = new Vector3f(normal).cross(ref).normalize();
        Vector3f e2 = new Vector3f(normal).cross(e1).normalize();
        Vector3f w = new Vector3f(planePoint).sub(cone.apex());
        double t = Math.max(1.0e-4, cone.tanHalf);
        double k = Math.max(0.05, cone.aspectY);
        double invT2 = 1.0 / (t * t);
        double invKt2 = 1.0 / (k * k * t * t);
        double q11 = coneBilinear(e1, e1, u, side, side2, invT2, invKt2);
        double q12 = coneBilinear(e1, e2, u, side, side2, invT2, invKt2);
        double q22 = coneBilinear(e2, e2, u, side, side2, invT2, invKt2);
        double q1 = coneBilinear(w, e1, u, side, side2, invT2, invKt2);
        double q2 = coneBilinear(w, e2, u, side, side2, invT2, invKt2);
        double q0 = coneBilinear(w, w, u, side, side2, invT2, invKt2);
        double det = q11 * q22 - q12 * q12;
        if (!(Math.abs(det) > 1.0e-12) || !Double.isFinite(det)) {
            return null;
        }
        double xiC = (-q22 * q1 + q12 * q2) / det;
        double etaC = (q12 * q1 - q11 * q2) / det;
        double K = -(q0 + q1 * xiC + q2 * etaC);
        double trace = q11 + q22;
        double halfDiff = 0.5 * (q11 - q22);
        double disc = Math.sqrt(Math.max(0.0, halfDiff * halfDiff + q12 * q12));
        double lam1 = 0.5 * trace + disc;
        double lam2 = 0.5 * trace - disc;
        if (!(Math.abs(lam1) > 1.0e-12) || !(Math.abs(lam2) > 1.0e-12)) {
            return null;
        }
        double r1sq = K / lam1;
        double r2sq = K / lam2;
        if (!(r1sq > 0.0) || !(r2sq > 0.0) || !Double.isFinite(r1sq) || !Double.isFinite(r2sq)) {
            return null;
        }
        double r1 = Math.sqrt(r1sq);
        double r2 = Math.sqrt(r2sq);
        double vx;
        double vy;
        if (Math.abs(q12) > 1.0e-12) {
            vx = q12;
            vy = lam1 - q11;
        } else if (q11 >= q22) {
            vx = 1.0;
            vy = 0.0;
        } else {
            vx = 0.0;
            vy = 1.0;
        }
        double vlen = Math.hypot(vx, vy);
        if (!(vlen > 1.0e-12)) {
            vx = 1.0;
            vy = 0.0;
            vlen = 1.0;
        }
        vx /= vlen;
        vy /= vlen;
        Vector3f dir1 = new Vector3f(e1).mul((float) vx).fma((float) vy, e2);
        Vector3f dir2 = new Vector3f(e1).mul((float) (-vy)).fma((float) vx, e2);
        Vector3f center = new Vector3f(planePoint)
                .fma((float) xiC, e1)
                .fma((float) etaC, e2);
        if (!finite(center) || !finite(dir1) || !finite(dir2)) {
            return null;
        }
        if (r1 >= r2) {
            return new PlaneEllipse(center, dir1, dir2, r1, r2);
        }
        return new PlaneEllipse(center, dir2, dir1, r2, r1);
    }

    private static double coneBilinear(Vector3f a, Vector3f b, Vector3f u, Vector3f side,
                                       Vector3f side2, double invT2, double invKt2) {
        double au = a.dot(u);
        double bu = b.dot(u);
        double as = a.dot(side);
        double bs = b.dot(side);
        double a2 = a.dot(side2);
        double b2 = b.dot(side2);
        return au * bu - as * bs * invT2 - a2 * b2 * invKt2;
    }

    /** Exact mirror of a cone across a plane through {@code planePoint} with {@code normal}. */
    private static ConeState reflectConeState(ConeState cone, Vector3f planePoint, Vector3f normal) {
        if (cone == null) {
            return null;
        }
        Vector3f n = new Vector3f(normal).normalize();
        Vector3f axis = new Vector3f(cone.axis).normalize();
        Vector3f apex = cone.apex();
        float apexDist = (apex.x - planePoint.x) * n.x
                + (apex.y - planePoint.y) * n.y
                + (apex.z - planePoint.z) * n.z;
        Vector3f apex2 = new Vector3f(apex).fma(-2.0f * apexDist, n);
        Vector3f axis2 = reflect(axis, n);
        Vector3f side;
        if (cone.sideHint != null && finite(cone.sideHint)) {
            side = new Vector3f(cone.sideHint).fma(-2.0f * cone.sideHint.dot(n), n);
            side.fma(-side.dot(axis2), axis2);
            if (!finite(side) || side.lengthSquared() < 1.0e-10f) {
                side = safeCrossDir(axis2, n, new Vector3f(1.0f, 0.0f, 0.0f));
            } else {
                side.normalize();
            }
        } else {
            side = safeCrossDir(axis2, n, new Vector3f(1.0f, 0.0f, 0.0f));
        }
        double denom = axis2.dot(n);
        Vector3f origin;
        float startOffset;
        if (Math.abs(denom) > 1.0e-4) {
            double lambda = ((planePoint.x - apex2.x) * n.x
                    + (planePoint.y - apex2.y) * n.y
                    + (planePoint.z - apex2.z) * n.z) / denom;
            if (lambda > 1.0e-4 && Double.isFinite(lambda)) {
                origin = new Vector3f(apex2).fma((float) lambda, axis2);
                startOffset = (float) (-lambda);
            } else {
                origin = new Vector3f(planePoint);
                startOffset = -Math.max(0.01f, Math.abs(cone.startOffset));
            }
        } else {
            origin = new Vector3f(apex2).fma(-cone.startOffset, axis2);
            startOffset = cone.startOffset;
        }
        if (!finite(origin) || !Float.isFinite(startOffset)) {
            return null;
        }
        return new ConeState(origin, axis2, startOffset, cone.tanHalf, cone.aspectY, side);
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
