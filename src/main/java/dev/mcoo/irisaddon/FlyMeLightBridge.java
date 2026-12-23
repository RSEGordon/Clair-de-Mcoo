package dev.mcoo.irisaddon;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import dev.flymetothemcoo.adapter262.client.render.ProxyModelRenderer;
import dev.flymetothemcoo.adapter262.client.render.bbmodel.BBFace;
import dev.flymetothemcoo.adapter262.client.render.bbmodel.BBFaceContainer;
import dev.flymetothemcoo.adapter262.client.state.ClientProxyStateRegistry;
import dev.flymetothemcoo.adapter262.proxy.ProxyClientHooks;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code flymetothemcoo} → 本模组渲染管线的数值桥（<b>唯一引用 flymetothemcoo 类型的业务类</b>）。
 *
 * <p>只在 {@code VehicleLightIrisMixin} 里被调用；没装飞机模组时该类永远不会被加载，
 * 因此不会产生 {@code NoClassDefFoundError}。</p>
 *
 * <h2>反查得到的精确约定（26.35.67+26.2 字节码）</h2>
 * <ul>
 *   <li>{@code poseMatrix} = <b>模型局部 → 相机相对</b>（{@code addVertex(pose, x, y, z)} 直接写入
 *       延迟缓冲；{@code LightCameraAnchor.inverseOrigin} 用 {@code pose^-1} 的原点求相机局部坐标）；</li>
 *   <li>{@code submitFlare(pose, localPos, axis, flareWidth, flareHeight, r, g, b, brightness)}：
 *       {@code axis} 是<b>局部空间</b>朝向；原版 {@code dot = axis · towardCamera} 必须 &gt; 0 才画，
 *       亮度 = {@code brightness * dot^0.6 * (1 + 0.6 * darkness)}；四角半宽
 *       {@code FLARE_SIZE_SCALE(1.2) * flareWidth}、半高 {@code 1.2 * flareHeight}；</li>
 *   <li>{@code submitBeam(pose, localPos, axis, beamLength, beamDiameter, r, g, b, brightness)}：
 *       起点 = {@code localPos + axis * 0.02}（半径 {@code BEAM_START_RADIUS = 0.15}），
 *       终点 = {@code localPos + axis * beamLength}（半径 {@code beamDiameter / 2}）；</li>
 *   <li>{@code renderLampFaces(container, pose, r, g, b, brightness)}：只取 4 顶点 {@code BBFace}，
 *       顶点位置乘 pose，颜色 = {@code clamp(rgb * clamp(brightness, 0, 1))}。</li>
 * </ul>
 */
public final class FlyMeLightBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger("Clair de Mcoo");

    /** {@code VehicleLightRenderer.BEAM_START_RADIUS}（private static final，字节码已核实）。 */
    private static final float BEAM_START_RADIUS = 0.15F;
    /** {@code VehicleLightRenderer.FLARE_SIZE_SCALE}（private static final，字节码已核实）。 */
    private static final float FLARE_SIZE_SCALE = 1.2F;
    /** 与官方一致的灯束起点前移量。 */
    private static final float BEAM_START_EPSILON = 0.02F;

    private static boolean loggedFlare;
    private static boolean loggedBeam;
    private static boolean loggedLamp;
    private static boolean loggedTrailError;
    private static String currentObjectName;
    private static int currentVehicleRootId = -1;
    /** 当前正在渲染的 flymetothemcoo 载具是否为地面载具（汽车等：面光源车灯 + 宽口大灯光束）。 */
    private static boolean currentVehicleGround;
    /** 同一 BlendableComponent 紧挨着的 submitFlare 传入的灯罩半宽，供地面载具 submitBeam 对齐灯口。 */
    private static float lastComponentFlareLocal;

    // 地面载具字段反射缓存（兼容不含 groundConfig 的旧版 flymetothemcoo）
    private static boolean groundReflectChecked;
    private static Field fGroundConfig;
    private static Field fHasGroundTelemetry;

    // 反射缓存（兼容不含 TrailEmitterConfig 的旧版 flymetothemcoo，也避开 jar-in-jar core 编译期依赖）
    private static boolean trailReflectChecked;
    private static Method mConfigTrails;
    private static Method mConfigAirplane;
    private static Method mTrailX;
    private static Method mTrailY;
    private static Method mTrailZ;
    private static Method mTrailMinSpeed;
    private static Method mTrailLifetime;
    private static Method mTrailSpread;

    private FlyMeLightBridge() {
    }

    public static void setCurrentObjectName(String name) {
        currentObjectName = name;
        lastComponentFlareLocal = 0.0F;
    }

    static boolean isVehicleProxy(Entity entity) {
        return ProxyClientHooks.isManagedProxy(entity);
    }

    public static boolean isCurrentVehicleGround() {
        return currentVehicleGround;
    }

    public static void setCurrentVehicleEntity(Entity entity) {
        setCurrentVehicle(entity, null);
    }

    public static void setCurrentVehicle(Entity entity, ClientProxyStateRegistry.ClientProxyState proxyState) {
        lastComponentFlareLocal = 0.0F;
        if (entity == null) {
            if (!frameGroundBeams.isEmpty()) {
                flushGroundBeams(null);
            }
            groundBeamPassActive = false;
            frameEmissiveHeadlights.clear();
            currentVehicleRootId = -1;
            currentVehicleGround = false;
            return;
        }
        Entity root = entity.getRootVehicle();
        currentVehicleRootId = (root != null ? root : entity).getId();
        currentVehicleGround = detectGroundVehicle(proxyState);
    }

    private static boolean detectGroundVehicle(ClientProxyStateRegistry.ClientProxyState proxyState) {
        if (proxyState == null) {
            return false;
        }
        if (!groundReflectChecked) {
            groundReflectChecked = true;
            fGroundTelemetry = findField(proxyState.getClass(), "groundTelemetry");
            if (fGroundTelemetry != null) {
                mGtWheelSteer = findFloatArgMethod(fGroundTelemetry.getType(), "wheelSteerDeg");
            }
            try {
                fGroundConfig = proxyState.getClass().getField("groundConfig");
            } catch (Throwable ignored) {
                fGroundConfig = null;
            }
            try {
                fHasGroundTelemetry = proxyState.getClass().getField("hasGroundTelemetry");
            } catch (Throwable ignored) {
                fHasGroundTelemetry = null;
            }
        }
        try {
            if (fGroundConfig != null && fGroundConfig.get(proxyState) != null) {
                return true;
            }
            if (fHasGroundTelemetry != null && Boolean.TRUE.equals(fHasGroundTelemetry.get(proxyState))) {
                return true;
            }
        } catch (Throwable ignored) {
            // Fall through.
        }
        return false;
    }

    /**
     * 判断当前灯具是否为座舱内部指示灯/仪表灯（关闭星芒渲染，避免干扰驾驶视角）。
     * 地面载具外部车灯尺寸通常在 0.18..0.36 格，绝不按飞机座舱指示灯尺寸门槛误杀。
     */
    private static boolean isCockpitIndicator(String objectName, float rawMaxFlare, float distanceToCamera,
                                              boolean groundVehicle) {
        if (groundVehicle) {
            if (rawMaxFlare <= 0.10F) {
                return true;
            }
        } else if (rawMaxFlare <= 0.35F) {
            return true;
        }
        if (objectName != null && !objectName.isEmpty()) {
            String lower = objectName.toLowerCase(java.util.Locale.ROOT);
            while (lower.startsWith("&")) {
                lower = lower.substring(1);
            }
            if (lower.startsWith("light_")
                    || lower.equals("gearin") || lower.equals("gearout")
                    || lower.contains("cockpit") || lower.contains("cabin")
                    || lower.contains("interior") || lower.contains("panel")
                    || lower.contains("gauge") || lower.contains("indicator")
                    || lower.contains("fuellow") || lower.contains("battery")
                    || lower.contains("genoff") || lower.contains("oillow")
                    || lower.contains("autopilot") || lower.contains("pbrake")
                    || lower.contains("dashboard") || lower.contains("speedo")) {
                return true;
            }
        }
        // 仅飞机座舱近距中小型灯按距离判为仪表灯；地面载具贴身看车头/车尾绝不误杀！
        return !groundVehicle && distanceToCamera < 2.4F && rawMaxFlare <= 0.65F;
    }

    // ------------------------------------------------------------------
    // ① submitFlare -> 屏幕空间点光源
    // ------------------------------------------------------------------

    public static void submitFlare(Matrix4f pose, Vector3f localPos, float[] axis,
                                   float flareWidth, float flareHeight,
                                   float r, float g, float b, float brightness) {
        if (pose == null || localPos == null || axis == null || axis.length < 3) {
            return;
        }
        if (!(flareWidth > 0.0F) || !(flareHeight > 0.0F)) {
            return; // 与官方一致的早退：没有尺寸就没有 flare
        }
        // 必须在 facing 早退之前记录灯罩尺寸！否则相机绕到车头侧后方时 submitFlare 早退、
        // lastComponentFlareLocal 归零，会导致同一盏大灯的光束口在不同视角下忽粗忽细。
        float rawMaxFlare = Math.max(flareWidth, flareHeight);
        lastComponentFlareLocal = rawMaxFlare;
        Matrix3f linear = pose.get3x3(new Matrix3f());
        Vector3f center = pose.transformPosition(new Vector3f(localPos));
        if (!finite(center) || center.lengthSquared() < 1.0E-6F) {
            return;
        }
        // 相机在相机相对空间的原点：towardCamera = -center。
        Vector3f toward = new Vector3f(center).negate().normalize();
        Vector3f axisLocal = new Vector3f(axis[0], axis[1], axis[2]);
        if (axisLocal.lengthSquared() < 1.0E-6F) {
            return;
        }
        axisLocal.normalize();
        Vector3f axisWorld = linear.transform(new Vector3f(axisLocal), new Vector3f());
        if (axisWorld.lengthSquared() < 1.0E-9F) {
            return;
        }
        axisWorld.normalize();
        // Vehicle lamps illuminate the medium even when the lens faces away from the eye.
        if (currentVehicleGround && brightness > 0.0F
                && !isCockpitIndicator(currentObjectName, rawMaxFlare, center.length(), true)) {
            float size = FLARE_SIZE_SCALE * uniformScale(linear);
            if (IrisAddonConfig.flymeGroundEffectsEnabled()) {
                IrisPointLightCollector.addScatter(IrisPointLightCollector.PointLight.vehicle(0L,
                        center.x, center.y, center.z, axisWorld.x, axisWorld.y, axisWorld.z,
                        flareWidth * size, flareHeight * size, clamp(r, 0, 1), clamp(g, 0, 1), clamp(b, 0, 1),
                        clamp(brightness, 0, 1), 0, true));
            }
            // FlyMe 26.74 resolves accent RGB before submitFlare. Named rear lamps
            // can now be any colour; retain the red fallback for unnamed model bones.
            if (invChassisValid && brightness > 0.05F && IrisAddonConfig.flymeTaillightTrailEnabled()
                    && isTrailLamp(currentObjectName, r, g, b)) {
                recordFrameTaillight(center, axisWorld, flareHeight * size, r, g, b, brightness);
            }
        }
        float facing = axisWorld.dot(toward);
        if (!(facing > 0.0F)) {
            return; // 灯背对相机：官方同样不画
        }
        float darkness = currentDarkness();
        float intensity = (float) (brightness * Math.pow(facing, 0.6D)
                * (1.0D + 0.6D * darkness));
        intensity = clamp(intensity, 0.0F, 1.0F);
        if (!(intensity > 0.01F)) {
            return;
        }
        float scale = uniformScale(linear);
        float flareScale = IrisAddonConfig.flymeFlareScale();
        float halfWidth = FLARE_SIZE_SCALE * flareWidth * scale * flareScale;
        float halfHeight = FLARE_SIZE_SCALE * flareHeight * scale * flareScale;
        if (!(halfWidth > 1.0E-4F) || !(halfHeight > 1.0E-4F)) {
            return;
        }
        float finalIntensity = intensity * IrisAddonConfig.flymeFlareIntensity();
        if (!(finalIntensity > 1.0E-4F)) {
            return;
        }
        boolean ground = currentVehicleGround;
        boolean cockpit = isCockpitIndicator(currentObjectName, rawMaxFlare, center.length(), ground);
        boolean areaLamp = ground && !cockpit;
        // 汽车扁平灯罩侧看时按视角余弦自然做水平透视收窄，避免从斜后方看时红晕伸出翼子板外！
        float finalHalfW = areaLamp ? halfWidth * (0.42F + 0.58F * facing) : halfWidth;
        float starburstWeight;
        if (cockpit) {
            starburstWeight = 0.0F;
        } else if (ground) {
            // 汽车外部面光源灯罩保留克制高光星芒（大灯/刹车灯 0.32，尾灯/转向灯 0.18），突出饱满灯罩质感
            starburstWeight = rawMaxFlare >= 0.32F ? 0.32F : 0.18F;
        } else {
            starburstWeight = 1.0F;
        }
        int lampKey = 31 * java.util.Objects.hashCode(currentObjectName) + localPos.hashCode();
        lampKey = 31 * lampKey + axisLocal.hashCode();
        long sourceId = ((long) currentVehicleRootId << 32) | (lampKey & 0xffffffffL);
        IrisPointLightCollector.add(IrisPointLightCollector.PointLight.vehicle(sourceId,
                center.x, center.y, center.z,
                axisWorld.x, axisWorld.y, axisWorld.z,
                finalHalfW, halfHeight,
                clamp(r, 0.0F, 1.0F), clamp(g, 0.0F, 1.0F), clamp(b, 0.0F, 1.0F),
                finalIntensity,
                starburstWeight, areaLamp));
        if (!loggedFlare) {
            loggedFlare = true;
            LOGGER.info("[clair_de_mcoo] flyme flare 接管首次：pos=({}, {}, {}) half={}x{} "
                            + "rgb=({}, {}, {}) intensity={} flareScale={}",
                    String.format("%.2f", center.x), String.format("%.2f", center.y),
                    String.format("%.2f", center.z),
                    String.format("%.3f", halfWidth), String.format("%.3f", halfHeight),
                    String.format("%.2f", r), String.format("%.2f", g), String.format("%.2f", b),
                    String.format("%.3f", finalIntensity), flareScale);
        }
    }

    // ------------------------------------------------------------------
    // ② submitBeam -> 通用体积光锥（GPU 3D 体素 DDA + 延迟光斑）
    // ------------------------------------------------------------------

    public static void submitBeam(Matrix4f pose, Vector3f localPos, float[] axis,
                                  float beamLength, float beamDiameter,
                                  float r, float g, float b, float brightness) {
        if (pose == null || localPos == null || axis == null || axis.length < 3) {
            return;
        }
        if (!(beamLength > 0.0F) || !(beamDiameter > 0.0F)) {
            return;
        }
        if (currentVehicleGround && IrisAddonConfig.flymeEnabled()) {
            brightness *= IrisAddonConfig.headlightIntensity();
            beamDiameter *= IrisAddonConfig.headlightSpread();
        }
        Matrix3f linear = pose.get3x3(new Matrix3f());
        Vector3f axisLocal = new Vector3f(axis[0], axis[1], axis[2]);
        if (axisLocal.lengthSquared() < 1.0E-6F) {
            return;
        }
        axisLocal.normalize();
        Vector3f axisWorld = linear.transform(new Vector3f(axisLocal), new Vector3f());
        if (axisWorld.lengthSquared() < 1.0E-9F) {
            return;
        }
        axisWorld.normalize();

        // 与官方完全一致的灯束几何：mouth = localPos + axis * 0.02，radius0 = 0.15。
        Vector3f mouthLocal = new Vector3f(localPos).fma(BEAM_START_EPSILON, axisLocal);
        Vector3f farLocal = new Vector3f(localPos).fma(beamLength, axisLocal);
        Vector3f mouthCam = pose.transformPosition(new Vector3f(mouthLocal));
        Vector3f farCam = pose.transformPosition(new Vector3f(farLocal));
        if (!finite(mouthCam) || !finite(farCam)) {
            return;
        }
        float length = farCam.distance(mouthCam);
        if (!(length > 0.05F)) {
            return;
        }
        Vector3f[] basis = VolumetricBeam.basis(axisLocal);
        // 地面载具大灯口宽度对齐真实大灯灯罩尺寸，不再在灯口缩成 0.15 细尖点！
        float localStartRadius = currentVehicleGround && lastComponentFlareLocal > 0.0F
                ? Math.max(BEAM_START_RADIUS, lastComponentFlareLocal * 0.65F)
                : BEAM_START_RADIUS;
        lastComponentFlareLocal = 0.0F;
        float radiusStart = linear.transform(
                new Vector3f(basis[0]).mul(localStartRadius), new Vector3f()).length();
        float radiusEnd = linear.transform(
                new Vector3f(basis[0]).mul(beamDiameter * 0.5F), new Vector3f()).length();
        if (!(radiusEnd > 1.0E-4F) || !Float.isFinite(radiusStart)) {
            return;
        }
        float tanHalf;
        if (radiusEnd > radiusStart + 1.0E-4F) {
            tanHalf = (radiusEnd - radiusStart) / length;
        } else {
            // 近似柱状（半径不增长）：给一个很窄的锥角，仍然画出干净的光柱。
            tanHalf = Math.max(0.02F, radiusEnd / length);
        }
        tanHalf = clamp(tanHalf, 0.005F, 6.0F);
        float angleDeg = (float) Math.toDegrees(2.0D * Math.atan(tanHalf));
        float startOffset = -radiusStart / tanHalf;

        // 世界坐标 = 相机相对 + 相机世界位置（VolumetricBeamRenderer 绘制时会再减去同一个相机位置）。
        Vec3 eye = cameraPosition();
        if (eye == null) {
            return;
        }
        double originX = eye.x + mouthCam.x;
        double originY = eye.y + mouthCam.y;
        double originZ = eye.z + mouthCam.z;

        float darkness = currentDarkness();
        float beamBrightness = clamp(brightness, 0.0F, 4.0F)
                * (0.55F + 0.45F * clamp(darkness, 0.0F, 1.0F))
                * IrisAddonConfig.flymeBeamIntensity();
        if (!(beamBrightness > 1.0E-4F)) {
            return;
        }
        float swivel = headlightSwivel(mouthCam, axisWorld);
        Vector3f aim = swivel == 0 ? axisWorld : new Vector3f(axisWorld).rotateY(swivel);
        VolumetricBeam beam = new VolumetricBeam(originX, originY, originZ,
                aim, length, angleDeg, startOffset,
                clamp(r, 0.0F, 1.0F), clamp(g, 0.0F, 1.0F), clamp(b, 0.0F, 1.0F),
                beamBrightness, null, currentVehicleRootId);
        if (currentVehicleGround && groundBeamPassActive && frameGroundBeams.size() < 8) {
            frameGroundBeams.add(new BufferedGroundBeam(
                    beam, mouthCam, axisWorld, swivel, radiusEnd));
        } else {
            VolumetricBeamCollector.add(beam);
        }
        if (!loggedBeam) {
            loggedBeam = true;
            LOGGER.info("[clair_de_mcoo] flyme beam 接管首次：len={} radiusStart={} radiusEnd={} "
                            + "angleDeg={} startOffset={} brightness={} axis=({}, {}, {})",
                    String.format("%.2f", length), String.format("%.3f", radiusStart),
                    String.format("%.3f", radiusEnd), String.format("%.2f", angleDeg),
                    String.format("%.3f", startOffset), String.format("%.3f", beamBrightness),
                    String.format("%.2f", axisWorld.x), String.format("%.2f", axisWorld.y),
                    String.format("%.2f", axisWorld.z));
        }
    }

    // ------------------------------------------------------------------
    // ③ renderLampFaces -> 灯罩自发光面（屏幕 + Bloom Mask）
    // ------------------------------------------------------------------

    private static boolean isJetPlumeFallbackMesh(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("olympus_throat")
                || lower.startsWith("olympus_gas")
                || lower.startsWith("olympus_compression")
                || lower.startsWith("olympus_core")
                || lower.startsWith("olympus_mach")
                || lower.contains("afterburner_flame")
                || lower.contains("afterburner_plume")
                || lower.contains("jet_plume")
                || lower.contains("exhaust_flame");
    }

    public static void collectLampFaces(BBFaceContainer container, Matrix4f pose,
                                        float r, float g, float b, float brightness) {
        if (container == null || pose == null) {
            return;
        }
        // 当 3D 体积喷口尾焰接管开启时，跳过多边形替代尾焰面（如协和 1.1.5 的 olympus_gas/mach*），避免重影
        if (ownsShipExhaust() && "tail_ring".equalsIgnoreCase(container.getName())) return;
        boolean replacePlume = olympusFlames
                || (currentApiExhaust != null && currentApiExhaust.hasAfterburningNozzle()
                && IrisAddonConfig.flymeJetFlameEnabled());
        if (collecting != null && replacePlume
                && IrisJetFlameCollector.stageReady()
                && isJetPlumeFallbackMesh(container.getName())) {
            return;
        }
        float level = clamp(brightness, 0.0F, 1.0F);
        float cr = clamp(r, 0.0F, 1.0F) * level;
        float cg = clamp(g, 0.0F, 1.0F) * level;
        float cb = clamp(b, 0.0F, 1.0F) * level;
        if (!(cr > 0.002F) && !(cg > 0.002F) && !(cb > 0.002F)) {
            return;
        }
        int quads = 0;
        boolean trackHeadlight = currentVehicleGround && groundBeamPassActive
                && isHeadlightLampName(container.getName()) && frameEmissiveHeadlights.size() < 12;
        float hlMinX = Float.POSITIVE_INFINITY, hlMinY = Float.POSITIVE_INFINITY, hlMinZ = Float.POSITIVE_INFINITY;
        float hlMaxX = Float.NEGATIVE_INFINITY, hlMaxY = Float.NEGATIVE_INFINITY, hlMaxZ = Float.NEGATIVE_INFINITY;
        for (BBFace face : container.getFaces()) {
            if (face == null || face.vertices == null || face.vertices.length != 4) {
                continue;
            }
            BBFace.BBVertex[] vertices = face.vertices;
            float[] xs = new float[4];
            float[] ys = new float[4];
            float[] zs = new float[4];
            boolean ok = true;
            for (int i = 0; i < 4; i++) {
                BBFace.BBVertex vertex = vertices[i];
                if (vertex == null) {
                    ok = false;
                    break;
                }
                Vector3f world = pose.transformPosition(
                        new Vector3f(vertex.x, vertex.y, vertex.z));
                if (!finite(world)) {
                    ok = false;
                    break;
                }
                xs[i] = world.x;
                ys[i] = world.y;
                zs[i] = world.z;
                if (trackHeadlight) {
                    if (world.x < hlMinX) hlMinX = world.x;
                    if (world.y < hlMinY) hlMinY = world.y;
                    if (world.z < hlMinZ) hlMinZ = world.z;
                    if (world.x > hlMaxX) hlMaxX = world.x;
                    if (world.y > hlMaxY) hlMaxY = world.y;
                    if (world.z > hlMaxZ) hlMaxZ = world.z;
                }
            }
            if (!ok) {
                continue;
            }
            // 与原版一致的两个三角形：0-1-2 + 0-2-3。
            IrisLampFaceCollector.addVertex(xs[0], ys[0], zs[0], cr, cg, cb);
            IrisLampFaceCollector.addVertex(xs[1], ys[1], zs[1], cr, cg, cb);
            IrisLampFaceCollector.addVertex(xs[2], ys[2], zs[2], cr, cg, cb);
            IrisLampFaceCollector.addVertex(xs[0], ys[0], zs[0], cr, cg, cb);
            IrisLampFaceCollector.addVertex(xs[2], ys[2], zs[2], cr, cg, cb);
            IrisLampFaceCollector.addVertex(xs[3], ys[3], zs[3], cr, cg, cb);
            quads++;
        }
        if (quads > 0) {
            if (trackHeadlight && Float.isFinite(hlMinX) && Float.isFinite(hlMaxX)) {
                frameEmissiveHeadlights.add(new EmissiveHeadlightBox(
                        hlMinX, hlMinY, hlMinZ, hlMaxX, hlMaxY, hlMaxZ));
            }
            IrisLampFaceCollector.countQuad(container.getName());
            if (!loggedLamp) {
                loggedLamp = true;
                LOGGER.info("[clair_de_mcoo] flyme 灯罩面接管首次：object={} quads={} rgb=({}, {}, {}) "
                                + "brightness={}",
                        container.getName(), quads, String.format("%.2f", r),
                        String.format("%.2f", g), String.format("%.2f", b),
                        String.format("%.2f", brightness));
            }
        }
    }

    // ------------------------------------------------------------------
    // ④ 翼尖涡流拖尾 + 喷口高空尾迹云 + 3D 体积喷口尾焰
    // ------------------------------------------------------------------

    private static ProxyModelRenderer.ProxyRenderState<?> collecting;
    private static String collectingModelKey;
    private static FlyMeExhaustApiBridge.StatusSnapshot currentApiExhaust;
    private static final java.util.TreeMap<String, NozzleSample> nozzles = new java.util.TreeMap<>();
    private static final java.util.TreeMap<String, Port> framePorts = new java.util.TreeMap<>();
    private static final java.util.Map<String, java.util.List<Port>> CACHED_NOZZLE_RIGS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<BBFaceContainer, Port> ports = new java.util.WeakHashMap<>();
    private record Port(String id, Vector3f center, float rx, float ry, int priority) {}
    private record NozzleSample(Vector3f pos, Vector3f axis, Vector3f right, Vector3f up, float rx, float ry) {}
    private static final Port NONE = new Port("", null, 0.0F, 0.0F, 0);
    private static int portPriority;
    private static boolean eclipse;
    private static boolean concorde;
    private static boolean olympusFlames;
    private static final java.util.Map<ClientProxyStateRegistry.ClientProxyState, IrisJetFlameCollector.Reheat>
            REHEAT = new java.util.WeakHashMap<>();

    public static boolean ownsShipExhaust() {
        return collecting != null && currentApiExhaust != null && currentApiExhaust.hasSpaceshipNozzle()
                && IrisAddonConfig.flymeEnabled() && IrisAddonConfig.flymeJetFlameEnabled()
                && IrisJetFlameCollector.stageReady() && IrisStageHooks.isInWorldRender()
                && IrisCompat.shadersActive() && !IrisCompat.shadowPass() && !EntityModelShadowPass.isExtractingShadow();
    }

    public static boolean acceptApiEngineStatus(FlyMeExhaustApiBridge.StatusSnapshot snapshot) {
        if (collecting == null || collecting.entity == null || !collecting.proxyState.hasTelemetry
                || !Float.isFinite(snapshot.enginePower()) || EntityModelShadowPass.isExtractingShadow()
                || !java.util.Objects.equals(collecting.proxyState.config.instanceId(), snapshot.instanceId())) return false;
        currentApiExhaust = snapshot;
        return true;
    }

    public static void beginNozzles(ProxyModelRenderer.ProxyRenderState<?> state) {
        collecting = null;
        collectingModelKey = null;
        currentApiExhaust = null;
        if (state.proxyState == null || state.proxyState.config == null) return;
        String id = (state.proxyState.config.definitionId() + " " + state.modelId).toLowerCase(java.util.Locale.ROOT);
        eclipse = id.contains("ca_eclipse:") || id.contains("e500_silver");
        concorde = id.contains("concorde");
        // 兼容旧版未提供 EngineStatus API 的 flymetothemcoo：保留协和替代焰面屏蔽
        olympusFlames = IrisAddonConfig.flymeJetFlameEnabled()
                && "concorde_sst:concorde".equals(state.proxyState.config.definitionId());
        if (!IrisAddonConfig.flymeJetFlameEnabled() && !IrisAddonConfig.flymeTrailEnabled()) return;
        collecting = state;
        collectingModelKey = id;
        nozzles.clear();
        framePorts.clear();
        portPriority = 0;
    }

    private static Port locate(BBFaceContainer object) {
        String name = object.getName();
        if (name == null) return NONE;
        name = name.toLowerCase(java.util.Locale.ROOT);
        if (name.contains("cockpit") || name.contains("cabin") || name.contains("gear")
                || name.contains("wheel") || name.contains("door") || name.contains("window")
                || name.startsWith("light_") || isJetPlumeFallbackMesh(name)) {
            return NONE;
        }
        boolean nacelle = eclipse && (name.equals("cube") || name.equals("cube.001"));
        boolean olympusShroud = name.startsWith("olympus_shroud");
        boolean genericNozzle = name.contains("nozzle") || name.contains("exhaust")
                || name.contains("thruster") || name.contains("jet_outlet")
                || name.contains("喷口") || name.contains("尾喷") || name.contains("排气口");
        if (!(nacelle || olympusShroud || genericNozzle)) return NONE;
        Vector3f min = new Vector3f(Float.POSITIVE_INFINITY), max = new Vector3f(Float.NEGATIVE_INFINITY);
        for (BBFace face : object.getFaces()) {
            if (face == null || face.vertices == null) continue;
            for (var v : face.vertices) if (v != null) {
                var pt = new Vector3f(v.x, v.y, v.z);
                min.min(pt);
                max.max(pt);
            }
        }
        if (!finite(min) || !finite(max)) return NONE;
        float spanX = Math.max(0.05F, max.x - min.x);
        float spanY = Math.max(0.05F, max.y - min.y);
        if (nacelle) {
            // E500 nacelles are two unnamed meshes. Their local aft rims share the fan axes.
            Vector3f exit = new Vector3f(min).add(max).mul(0.5F);
            if (Math.abs(Math.abs(exit.x) - 17 / 16f) > .12f || Math.abs(exit.y - 23.6068f / 16) > .12f)
                return NONE;
            exit.z = min.z;
            return new Port(name, exit, clamp(spanX * 0.34F, 0.14F, 0.45F),
                    clamp(spanY * 0.34F, 0.14F, 0.45F), 3);
        }
        if (olympusShroud) {
            // Concorde 1.1.4/1.1.5 Olympus 593 尾喷罩：min.z 为精确喷口平面，rx/ry 对齐内膛椭圆半径
            Vector3f exit = new Vector3f(min).add(max).mul(0.5F);
            exit.z = min.z;
            float rx = clamp(spanX * 0.412F, 0.12F, 0.90F);
            float ry = clamp(spanY * 0.415F, 0.12F, 0.90F);
            return new Port(name, exit, rx, ry, 3);
        }
        int priority = name.contains("glow") || name.contains("outlet") ? 3 : name.contains("metal") ? 1 : 2;
        Vector3f center = new Vector3f(min).add(max).mul(0.5F);
        if (concorde || (max.z - min.z) > 0.10F) {
            center.z = min.z;
        }
        float rx = clamp(spanX * 0.40F, 0.12F, 1.10F);
        float ry = clamp(spanY * 0.40F, 0.12F, 1.10F);
        return new Port(name, center, rx, ry, priority);
    }

    public static void captureNozzle(BBFaceContainer faces, PoseStack pose) {
        if (collecting == null || faces == null || pose == null) return;
        Port port = ports.computeIfAbsent(faces, FlyMeLightBridge::locate);
        if (port == NONE || port.priority < portPriority) return;
        if (port.priority > portPriority) {
            nozzles.clear();
            framePorts.clear();
            portPriority = port.priority;
        }
        Matrix4f m = pose.last().pose();
        NozzleSample sample = transformPort(port, m);
        if (sample != null && nozzles.size() < 12) {
            nozzles.put(port.id, sample);
            framePorts.put(port.id, port);
        }
    }

    private static NozzleSample transformPort(Port port, Matrix4f m) {
        Vector3f pos = m.transformPosition(port.center, new Vector3f());
        if (!finite(pos)) return null;
        Matrix3f linear = m.get3x3(new Matrix3f());
        Vector3f axisWorld = linear.transform(new Vector3f(0.0F, 0.0F, -1.0F));
        if (!finite(axisWorld) || axisWorld.lengthSquared() < 1.0E-8F) return null;
        axisWorld.normalize();
        Vector3f rightVec = linear.transform(new Vector3f(port.rx, 0.0F, 0.0F));
        Vector3f upVec = linear.transform(new Vector3f(0.0F, port.ry, 0.0F));
        float rxWorld = rightVec.length();
        float ryWorld = upVec.length();
        if (!(rxWorld > 0.02F) || !(ryWorld > 0.02F)) return null;
        // 构造严格右手正交基 (right, up, axis)，保证 right × up == axis
        Vector3f rightWorld = new Vector3f(rightVec).fma(-rightVec.dot(axisWorld), axisWorld);
        if (rightWorld.lengthSquared() < 1.0E-8F) {
            Vector3f[] fallback = VolumetricBeam.basis(axisWorld);
            rightWorld.set(fallback[0]);
        } else {
            rightWorld.normalize();
        }
        Vector3f upWorld = new Vector3f(axisWorld).cross(rightWorld);
        if (upWorld.lengthSquared() < 1.0E-8F) return null;
        upWorld.normalize();
        return new NozzleSample(pos, axisWorld, rightWorld, upWorld, rxWorld, ryWorld);
    }

    public static void finishNozzles(ProxyModelRenderer.ProxyRenderState<?> state, PoseStack pose) {
        if (state == null || collecting != state) return;
        String modelKey = collectingModelKey;
        FlyMeExhaustApiBridge.StatusSnapshot apiExhaust = currentApiExhaust;
        collecting = null;
        collectingModelKey = null;
        currentApiExhaust = null;
        if (apiExhaust == null && FlyMeExhaustApiBridge.isApiAvailable() && !FlyMeExhaustApiBridge.isRegistered()
                && state.proxyState != null && state.proxyState.config != null) {
            apiExhaust = FlyMeExhaustApiBridge.queryByInstanceId(state.proxyState.config.instanceId());
        }
        if (apiExhaust == null) {
            if (!framePorts.isEmpty() && modelKey != null) {
                CACHED_NOZZLE_RIGS.put(modelKey, new java.util.ArrayList<>(framePorts.values()));
            } else if (nozzles.isEmpty() && modelKey != null && pose != null) {
                // 远距 LOD1 模型不含独立喷口网格时，沿用已缓存的 LOD0 喷口局部坐标，保证远空尾迹云/尾焰不消失
                java.util.List<Port> cached = CACHED_NOZZLE_RIGS.get(modelKey);
                if (cached != null && !cached.isEmpty()) {
                    float scale = state.modelScale > 0.0F ? state.modelScale : 1.0F;
                    Matrix4f mat = new Matrix4f(pose.last().pose())
                            .rotate(Axis.YP.rotationDegrees(-state.yaw))
                            .rotate(Axis.XP.rotationDegrees(state.pitch))
                            .rotate(Axis.ZP.rotationDegrees(state.roll))
                            .scale(scale);
                    for (Port port : cached) {
                        NozzleSample sample = transformPort(port, mat);
                        if (sample != null) {
                            nozzles.put(port.id, sample);
                        }
                    }
                }
            }
        }
        if (IrisAddonConfig.flymeTrailEnabled()) {
            recordWingtipTrails(state, pose, apiExhaust);
        }
        if (IrisAddonConfig.flymeJetFlameEnabled()) {
            if (apiExhaust != null) {
                if (!apiExhaust.nozzles().isEmpty()) {
                    recordApiJetFlames(state, apiExhaust);
                }
            } else if (olympusFlames && !nozzles.isEmpty()) {
                recordLegacyJetFlames(state);
            }
        }
        nozzles.clear();
        framePorts.clear();
    }

    private static java.lang.ref.WeakReference<Entity> driveVehicle = new java.lang.ref.WeakReference<>(null);
    private static int driveTick;
    private static float shipDrive;

    public static void captureShipDrive(float drive) {
        var player = Minecraft.getInstance().player;
        if (player == null || !player.isPassenger() || !Float.isFinite(drive)) return;
        Entity vehicle = player.getRootVehicle();
        if (driveVehicle.get() != vehicle) driveVehicle = new java.lang.ref.WeakReference<>(vehicle);
        driveTick = vehicle.tickCount;
        shipDrive = clamp(drive, 0, 1);
    }

    private static void recordApiJetFlames(ProxyModelRenderer.ProxyRenderState<?> state,
                                           FlyMeExhaustApiBridge.StatusSnapshot apiExhaust) {
        if (state.entity == null || state.proxyState == null || !IrisJetFlameCollector.stageReady()) {
            return;
        }
        ClientProxyStateRegistry.ClientProxyState proxy = state.proxyState;
        if (!proxy.hasTelemetry || !Float.isFinite(apiExhaust.enginePower())) {
            REHEAT.remove(proxy);
            return;
        }
        Vec3 eye = cameraPosition();
        if (eye == null) {
            return;
        }
        float throttle = clamp(apiExhaust.enginePower(), 0.0F, 1.0F);
        float dry = clamp((throttle - 0.10F) / 0.90F, 0.0F, 1.0F);
        boolean hasSpaceship = apiExhaust.hasSpaceshipNozzle();
        float maxApiAfterburner = 0.0F;
        for (FlyMeExhaustApiBridge.NozzleSnapshot n : apiExhaust.nozzles()) {
            if (n.isSpaceship()) {
                if (apiExhaust.boostActive() && throttle > 0.01F) {
                    maxApiAfterburner = 1.0F;
                }
            } else if (n.supportsAfterburner() && n.afterburnerActive()) {
                maxApiAfterburner = Math.max(maxApiAfterburner, n.afterburnerIntensity());
            }
        }
        double tick = (double) state.tickCount + state.partialTick;
        float smoothedReheat = REHEAT.computeIfAbsent(proxy, ignored -> new IrisJetFlameCollector.Reheat())
                .update(tick, maxApiAfterburner);
        if (!hasSpaceship && dry <= 0.005F && smoothedReheat <= 0.005F) {
            return;
        }
        if (hasSpaceship && throttle <= 0.01F && proxy.onGround) {
            return;
        }
        float speedMps = (float) (Math.sqrt((double) proxy.vx * proxy.vx
                + (double) proxy.vy * proxy.vy + (double) proxy.vz * proxy.vz) * 20.0D);
        float userIntensity = IrisAddonConfig.flymeJetFlameIntensity();
        float userLen = IrisAddonConfig.flymeJetFlameLength();
        int entityId = state.entity.getId();
        int idx = 0;
        for (FlyMeExhaustApiBridge.NozzleSnapshot n : apiExhaust.nozzles()) {
            boolean isShip = n.isSpaceship();
            if (!isShip && dry <= 0.005F && smoothedReheat <= 0.005F) {
                continue;
            }
            Vector3f axisWorld = new Vector3f(n.dirX(), n.dirY(), n.dirZ());
            if (!finite(axisWorld) || axisWorld.lengthSquared() < 1.0E-8F) {
                continue;
            }
            axisWorld.normalize();
            Vector3f rightWorld = new Vector3f(n.rightX(), n.rightY(), n.rightZ());
            rightWorld.fma(-rightWorld.dot(axisWorld), axisWorld);
            if (!finite(rightWorld) || rightWorld.lengthSquared() < 1.0E-8F) {
                rightWorld.set(VolumetricBeam.basis(axisWorld)[0]);
            } else {
                rightWorld.normalize();
            }
            // ExhaustPort.snapshot 返回的 (right, up, direction) 为左手系；
            // 这里用 axis × right 重建严格右手正交基 (right, up, axis)，保证背面光追包围盒绕序正确！
            Vector3f upWorld = new Vector3f(axisWorld).cross(rightWorld);
            if (!finite(upWorld) || upWorld.lengthSquared() < 1.0E-8F) {
                continue;
            }
            upWorld.normalize();

            float camX = (float) (n.worldX() - eye.x);
            float camY = (float) (n.worldY() - eye.y);
            float camZ = (float) (n.worldZ() - eye.z);
            if (!Float.isFinite(camX) || !Float.isFinite(camY) || !Float.isFinite(camZ)) {
                continue;
            }
            float avgR = 0.5F * (n.rx() + n.ry());
            float seed = ((entityId * 31 + idx * 97) & 1023) * 0.137F;
            if (n.type() == FlyMeExhaustApiBridge.NozzleType.JET) {
                if (dry > 0.005F) IrisJetFlameCollector.add(new IrisJetFlameCollector.JetFlame(
                        camX, camY, camZ, axisWorld.x, axisWorld.y, axisWorld.z,
                        rightWorld.x, rightWorld.y, rightWorld.z, upWorld.x, upWorld.y, upWorld.z,
                        n.rx(), n.ry(), avgR * (3 + 13 * dry) * userLen, throttle, 0,
                        (float) (tick / 20.0), speedMps, userIntensity, seed, false, true, 0, 0, 0));
            } else if (isShip) {
                int rgb = n.colorRgb();
                float tr = ((rgb >>> 16) & 0xFF) / 255.0F;
                float tg = ((rgb >>> 8) & 0xFF) / 255.0F;
                float tb = (rgb & 0xFF) / 255.0F;
                if (tr < 0.02F && tg < 0.02F && tb < 0.02F) {
                    tr = 0.41F; tg = 0.87F; tb = 1.0F;
                }
                Entity root = state.entity.getRootVehicle();
                float forward = -axisWorld.dot(proxy.vx, proxy.vy, proxy.vz) * 20f;
                float drive = root == driveVehicle.get() && Math.abs(root.tickCount - driveTick) <= 3
                        ? shipDrive : clamp((forward - 0.5f) / 44.5f, 0, 1);
                float boost = smoothedReheat * drive;
                float plumeLen = Math.max(.06f, avgR * drive * (2.4f + .8f * boost) * userLen);
                IrisJetFlameCollector.add(new IrisJetFlameCollector.JetFlame(
                        camX, camY, camZ,
                        axisWorld.x, axisWorld.y, axisWorld.z,
                        rightWorld.x, rightWorld.y, rightWorld.z,
                        upWorld.x, upWorld.y, upWorld.z,
                        n.rx(), n.ry(),
                        plumeLen,
                        drive,
                        boost,
                        (float) (tick / 20.0),
                        speedMps,
                        userIntensity,
                        seed,
                        true, false,
                        tr, tg, tb));
                // 航天器高速离子流光拖尾（衔接喷口尾焰向后延展，随速度与加力拉出修长弧光）
                float trailOffset = Math.min(avgR * .65f, plumeLen * .4f);
                double trailX = n.worldX() + axisWorld.x * trailOffset;
                double trailY = n.worldY() + axisWorld.y * trailOffset;
                double trailZ = n.worldZ() + axisWorld.z * trailOffset;
                IrisGroundEffectsCollector.sampleSpaceshipTrail(
                        entityId, idx, trailX, trailY, trailZ,
                        speedMps, avgR, tr, tg, tb, drive, boost);
                // 喷口后方方向性离子光学辉光（无星芒刺眼感，强化末地/夜空纵深氛围）
                if (IrisPointLightCollector.stageReady()) {
                    float distSq = camX * camX + camY * camY + camZ * camZ;
                    if (distSq > 0.25F) {
                        float invDist = (float) (1.0D / Math.sqrt(distSq));
                        float facing = (-camX * axisWorld.x - camY * axisWorld.y - camZ * axisWorld.z) * invDist;
                        if (facing > 0.05F) {
                            float glowInt = (0.14F + 0.26F * drive + 0.14F * boost)
                                    * (float) Math.pow(facing, 1.15D)
                                    * Math.min(userIntensity, 1.6F)
                                    * (0.65F + 0.35F * drive);
                            if (glowInt > 0.02F) {
                                IrisPointLightCollector.add(IrisPointLightCollector.PointLight.vehicle(
                                        ((long) entityId << 32) | (idx & 0xffffffffL),
                                        camX + axisWorld.x * (avgR * 0.20F),
                                        camY + axisWorld.y * (avgR * 0.20F),
                                        camZ + axisWorld.z * (avgR * 0.20F),
                                        axisWorld.x, axisWorld.y, axisWorld.z,
                                        n.rx() * (1.25F + 0.55F * boost),
                                        n.ry() * (1.25F + 0.55F * boost),
                                        tr, tg, tb,
                                        clamp(glowInt, 0.0F, 0.82F),
                                        0.0F, false));
                            }
                        }
                    }
                }
            } else {
                float nozzleReheat = maxApiAfterburner > 1.0E-4F
                        ? smoothedReheat * clamp(n.afterburnerIntensity() / maxApiAfterburner, 0.0F, 1.0F)
                        : smoothedReheat;
                // 常态推力：随油门出现较短、柔和的橙红尾焰；开启加力：平滑拉长至完整超音速加力尾焰
                float plumeLen = avgR * (1.2F + 6.5F * dry + 14.3F * nozzleReheat) * userLen;
                IrisJetFlameCollector.add(new IrisJetFlameCollector.JetFlame(
                        camX, camY, camZ,
                        axisWorld.x, axisWorld.y, axisWorld.z,
                        rightWorld.x, rightWorld.y, rightWorld.z,
                        upWorld.x, upWorld.y, upWorld.z,
                        n.rx(), n.ry(),
                        plumeLen,
                        throttle,
                        nozzleReheat,
                        (float) (tick / 20.0),
                        speedMps,
                        userIntensity,
                        seed));
            }
            idx++;
        }
    }

    private static void recordLegacyJetFlames(ProxyModelRenderer.ProxyRenderState<?> state) {
        if (state.entity == null || state.proxyState == null || !IrisJetFlameCollector.stageReady()) {
            return;
        }
        ClientProxyStateRegistry.ClientProxyState proxy = state.proxyState;
        if (!proxy.hasTelemetry || !Float.isFinite(proxy.enginePower)) {
            REHEAT.remove(proxy);
            return;
        }
        float throttle = clamp(proxy.enginePower, 0.0F, 1.0F);
        float dry = clamp((throttle - 0.10F) / 0.90F, 0.0F, 1.0F);
        double tick = (double) state.tickCount + state.partialTick;
        float afterburner = REHEAT.computeIfAbsent(proxy, ignored -> new IrisJetFlameCollector.Reheat())
                .update(tick, throttle, proxy.afterburner);
        if (dry <= 0.005F && afterburner <= 0.005F) {
            return;
        }
        float speedMps = (float) (Math.sqrt((double) proxy.vx * proxy.vx
                + (double) proxy.vy * proxy.vy + (double) proxy.vz * proxy.vz) * 20.0D);
        float userIntensity = IrisAddonConfig.flymeJetFlameIntensity();
        float userLen = IrisAddonConfig.flymeJetFlameLength();
        int entityId = state.entity.getId();
        int idx = 0;
        for (NozzleSample n : nozzles.values()) {
            float avgR = 0.5F * (n.rx + n.ry);
            float plumeLen = avgR * (1.2F + 6.5F * dry + 14.3F * afterburner) * userLen;
            float seed = ((entityId * 31 + idx * 97) & 1023) * 0.137F;
            IrisJetFlameCollector.add(new IrisJetFlameCollector.JetFlame(
                    n.pos.x, n.pos.y, n.pos.z,
                    n.axis.x, n.axis.y, n.axis.z,
                    n.right.x, n.right.y, n.right.z,
                    n.up.x, n.up.y, n.up.z,
                    n.rx, n.ry,
                    plumeLen,
                    throttle,
                    afterburner,
                    (float) (tick / 20.0),
                    speedMps,
                    userIntensity,
                    seed));
            idx++;
        }
    }

    public static void recordWingtipTrails(ProxyModelRenderer.ProxyRenderState<?> state, PoseStack poseStack) {
        recordWingtipTrails(state, poseStack, null);
    }

    private static void recordWingtipTrails(ProxyModelRenderer.ProxyRenderState<?> state, PoseStack poseStack,
                                            FlyMeExhaustApiBridge.StatusSnapshot apiExhaust) {
        if (state == null || state.entity == null || state.proxyState == null || poseStack == null) {
            return;
        }
        ClientProxyStateRegistry.ClientProxyState proxy = state.proxyState;
        Object config = proxy.config;
        if (!proxy.hasTelemetry || config == null) {
            return;
        }
        try {
            if (!trailReflectChecked) {
                trailReflectChecked = true;
                try {
                    mConfigTrails = config.getClass().getMethod("trails");
                    mConfigAirplane = config.getClass().getMethod("airplane");
                } catch (Throwable ignored) {
                    mConfigTrails = null;
                }
            }
            if (mConfigTrails == null) {
                return;
            }
            Object rawList = mConfigTrails.invoke(config);
            boolean hasApiNozzles = apiExhaust != null && !apiExhaust.nozzles().isEmpty();
            if (!(rawList instanceof List<?> trails) || (trails.isEmpty() && nozzles.isEmpty() && !hasApiNozzles)) {
                return;
            }
            Vec3 eye = cameraPosition();
            if (eye == null) {
                return;
            }
            boolean ship = (hasApiNozzles && apiExhaust.hasSpaceshipNozzle())
                    || (proxy.flightParams != null && "SPACESHIP".equals(proxy.flightParams.flightProfile()));
            if (ship && !net.minecraft.world.level.Level.OVERWORLD.equals(state.entity.level().dimension())) return;
            boolean allowEmit = !proxy.onGround && (ship || mConfigAirplane == null
                    || Boolean.TRUE.equals(mConfigAirplane.invoke(config)));
            double speed = Math.sqrt((double) proxy.vx * proxy.vx
                    + (double) proxy.vy * proxy.vy + (double) proxy.vz * proxy.vz) * 20.0D;
            int entityId = state.entity.getId();
            double nowSec = IrisWingtipTrailCollector.nowSeconds();
            float gBoost = IrisWingtipTrailCollector.updateManeuverBoost(entityId, proxy.vx, proxy.vy, proxy.vz, nowSec);

            // 与 ProxyModelRenderer / VehicleTrailController 完全一致的三轴姿态矩阵，
            // 叠加本帧平滑插值 PoseStack，确保翼尖丝带毫米级锁死在机翼末端。
            Matrix4f mat = new Matrix4f(poseStack.last().pose())
                    .rotate(Axis.YP.rotationDegrees(-state.yaw))
                    .rotate(Axis.XP.rotationDegrees(state.pitch))
                    .rotate(Axis.ZP.rotationDegrees(state.roll));
            Vector3f tipCam = new Vector3f();
            float lengthScale = IrisAddonConfig.flymeTrailLength();
            float contrailAmount = IrisAddonConfig.flymeContrailAmount();
            var level = Minecraft.getInstance().level;
            if (level == null) return;
            var biome = level.getBiome(state.entity.blockPosition()).value();
            ContrailWeather weather = ContrailWeather.estimate(state.entity.getX(),state.entity.getY(),
                    state.entity.getZ(),IrisPipelineAccess.shaderCloudHeight(),biome.getBaseTemperature(),
                    biome.hasPrecipitation(),level.getRainLevel(1f),proxy.enginePower,gBoost,speed,allowEmit);

            int count = trails.size();
            float[] lxArr = new float[count];
            float[] lyArr = new float[count];
            float[] lzArr = new float[count];
            float[] minSpeedArr = new float[count];
            int[] lifeArr = new int[count];
            float[] spreadArr = new float[count];
            float maxSpanSq = 0.0F;
            for (int i = 0; i < count; i++) {
                Object emitter = trails.get(i);
                if (emitter == null) {
                    continue;
                }
                if (mTrailX == null) {
                    Class<?> cls = emitter.getClass();
                    mTrailX = cls.getMethod("x");
                    mTrailY = cls.getMethod("y");
                    mTrailZ = cls.getMethod("z");
                    mTrailMinSpeed = cls.getMethod("minSpeed");
                    mTrailLifetime = cls.getMethod("lifetime");
                    mTrailSpread = cls.getMethod("spread");
                }
                lxArr[i] = ((Number) mTrailX.invoke(emitter)).floatValue();
                lyArr[i] = ((Number) mTrailY.invoke(emitter)).floatValue();
                lzArr[i] = ((Number) mTrailZ.invoke(emitter)).floatValue();
                minSpeedArr[i] = ((Number) mTrailMinSpeed.invoke(emitter)).floatValue();
                lifeArr[i] = ((Number) mTrailLifetime.invoke(emitter)).intValue();
                spreadArr[i] = ((Number) mTrailSpread.invoke(emitter)).floatValue();
            }
            for (int i = 0; i < count; i++) {
                for (int j = i + 1; j < count; j++) {
                    float dx = lxArr[i] - lxArr[j];
                    float dy = lyArr[i] - lyArr[j];
                    float dz = lzArr[i] - lzArr[j];
                    float d2 = dx * dx + dy * dy + dz * dz;
                    if (d2 > maxSpanSq) {
                        maxSpanSq = d2;
                    }
                }
            }
            float wingSpan = maxSpanSq > 1.0F ? clamp((float) Math.sqrt(maxSpanSq), 4.0F, 28.0F) : 10.0F;

            for (int i=0;i<count;i++) {
                if (trails.get(i)==null) continue;
                if (!IrisAddonConfig.wingVapor() || weather.wing()<.025f || speed<minSpeedArr[i]) {
                    IrisWingtipTrailCollector.breakTrail(entityId,i);
                    continue;
                }
                mat.transformPosition(lxArr[i],lyArr[i],lzArr[i],tipCam);
                if (!finite(tipCam)) continue;
                float radius=clamp(.07f+spreadArr[i]*.30f,.065f,.18f)*(1+.28f*gBoost);
                float life=clamp(lifeArr[i]/20f,.35f,1.1f)*(.6f+.6f*weather.wing());
                IrisWingtipTrailCollector.recordPoint(entityId,i,
                        eye.x+tipCam.x,eye.y+tipCam.y,eye.z+tipCam.z,
                        speed,weather.wing(),radius,wingSpan,0,life*lengthScale,nowSec);
            }
            if (ship) weather = weather.shipWake(speed);
            // Keep the aircraft exhaust separate from aerodynamic wing condensation.
            float amount = weather.exhaust() * contrailAmount;
            int emitter = 2100;
            if (hasApiNozzles) {
                for (FlyMeExhaustApiBridge.NozzleSnapshot nozzle : apiExhaust.nozzles()) {
                    if (amount < .025f) {
                        IrisWingtipTrailCollector.breakTrail(entityId, emitter);
                    } else {
                        IrisWingtipTrailCollector.recordPoint(entityId, emitter,
                                nozzle.worldX(), nozzle.worldY(), nozzle.worldZ(), speed, .9f, .11f,
                                wingSpan, amount, weather.lifetime() * lengthScale, nowSec);
                    }
                    emitter++;
                }
            } else {
                for (NozzleSample nozzle : nozzles.values()) {
                    if (amount < .025f) {
                        IrisWingtipTrailCollector.breakTrail(entityId, emitter);
                    } else {
                        IrisWingtipTrailCollector.recordPoint(entityId, emitter,
                                eye.x + nozzle.pos.x, eye.y + nozzle.pos.y, eye.z + nozzle.pos.z, speed, .9f, .11f,
                                wingSpan, amount, weather.lifetime() * lengthScale, nowSec);
                    }
                    emitter++;
                }
            }
            if (eclipse || concorde || hasApiNozzles) for (; emitter < 2104; emitter++)
                IrisWingtipTrailCollector.breakTrail(entityId, emitter);
        } catch (Throwable throwable) {
            if (!loggedTrailError) {
                loggedTrailError = true;
                LOGGER.warn("[clair_de_mcoo] 采集飞机翼尖涡流轨迹失败（后续不再刷屏）", throwable);
            }
        }
    }

    // ------------------------------------------------------------------
    // ⑤ 地面载具车轮特效（精确采集 4 个真实渲染车轮位置 + 刹车印/扬尘/体积烧胎烟）
    // ------------------------------------------------------------------

    private static final java.util.Map<String, CachedWheelRig> WHEEL_RIG_CACHE = new java.util.concurrent.ConcurrentHashMap<>();
    private static boolean collectingGroundWheels;
    private static String currentWheelModelKey;
    private static final Matrix4f CHASSIS_MAT = new Matrix4f();
    private static final Matrix4f INV_CHASSIS_MAT = new Matrix4f();
    private static boolean invChassisValid;
    private static final int[] WHEEL_SLOT_STACK = new int[32];
    private static int wheelStackDepth;
    private static final float[] WHEEL_MIN_X = new float[4];
    private static final float[] WHEEL_MIN_Y = new float[4];
    private static final float[] WHEEL_MIN_Z = new float[4];
    private static final float[] WHEEL_MAX_X = new float[4];
    private static final float[] WHEEL_MAX_Y = new float[4];
    private static final float[] WHEEL_MAX_Z = new float[4];
    private static final boolean[] WHEEL_CAPTURED = new boolean[4];

    private static final class CachedWheelRig {
        final float[] localX = new float[4];
        final float[] localY = new float[4];
        final float[] localZ = new float[4];
        final boolean[] valid = new boolean[4];
    }

    private static final int MAX_FRAME_TAILLIGHTS = 12;
    /** 共位双灯丝合并半径（如 65 野马尾灯与刹车灯同坐标 0.00m 合并，S15 分体尾灯/刹车灯 ~0.22m 独立成带）。 */
    private static final float TAILLIGHT_COLOCATED_SQ = 0.08F * 0.08F;
    /** 同名灯罩容差（抵消高速过弯侧倾/俯仰导致的底盘局部微移，绝不跳 ID）。 */
    private static final float TAILLIGHT_SAME_NAME_SQ = 0.28F * 0.28F;
    private static final java.util.Map<String, java.util.List<TaillightSlot>> TAILLIGHT_SLOT_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static int frameTaillightCount;
    private static Vec3 currentGroundCamPos;
    private static final int[] TAIL_KEY = new int[MAX_FRAME_TAILLIGHTS];

    private record TaillightSlot(int id, String name, float lx, float ly, float lz) {
    }
    private static final double[] TAIL_WX = new double[MAX_FRAME_TAILLIGHTS];
    private static final double[] TAIL_WY = new double[MAX_FRAME_TAILLIGHTS];
    private static final double[] TAIL_WZ = new double[MAX_FRAME_TAILLIGHTS];
    private static final float[] TAIL_LX = new float[MAX_FRAME_TAILLIGHTS];
    private static final float[] TAIL_LY = new float[MAX_FRAME_TAILLIGHTS];
    private static final float[] TAIL_LZ = new float[MAX_FRAME_TAILLIGHTS];
    private static final float[] TAIL_AX = new float[MAX_FRAME_TAILLIGHTS];
    private static final float[] TAIL_AY = new float[MAX_FRAME_TAILLIGHTS];
    private static final float[] TAIL_AZ = new float[MAX_FRAME_TAILLIGHTS];
    private static final float[] TAIL_H = new float[MAX_FRAME_TAILLIGHTS];
    private static final float[] TAIL_R = new float[MAX_FRAME_TAILLIGHTS];
    private static final float[] TAIL_G = new float[MAX_FRAME_TAILLIGHTS];
    private static final float[] TAIL_B = new float[MAX_FRAME_TAILLIGHTS];
    private static final float[] TAIL_BRIGHT = new float[MAX_FRAME_TAILLIGHTS];
    private static final boolean[] TAIL_IS_BRAKE = new boolean[MAX_FRAME_TAILLIGHTS];

    private static boolean isTrailLamp(String name, float r, float g, float b) {
        if (isTurnSignalName(name) || Math.max(r, Math.max(g, b)) <= .01f) return false;
        String lower = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("reverse") || lower.contains("backup") || lower.contains("倒车")) return false;
        return lower.contains("taillight") || lower.contains("tail_light") || lower.contains("rear_light")
                || lower.contains("rearlight") || lower.contains("尾灯") || isBrakeLightName(name)
                || (r > .55f && g < .28f && b < .28f && r > g * 2.8f && r > b * 2.5f);
    }

    private static boolean isTurnSignalName(String objectName) {
        if (objectName == null || objectName.isEmpty()) {
            return false;
        }
        String lower = objectName.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("turn") || lower.contains("blink") || lower.contains("signal")
                || lower.contains("amber") || lower.contains("hazard") || lower.contains("indicator");
    }

    private static boolean isBrakeLightName(String objectName) {
        if (objectName == null || objectName.isEmpty()) {
            return false;
        }
        String lower = objectName.toLowerCase(java.util.Locale.ROOT);
        return (lower.contains("brake") || lower.contains("stoplight") || lower.contains("stop_light")
                || lower.contains("刹车")) && !lower.contains("tail");
    }

    private static int resolveStableTaillightSlot(String modelKey, String objectName,
                                                  float lx, float ly, float lz) {
        String normName = objectName != null ? objectName.trim().toLowerCase(java.util.Locale.ROOT) : "";
        String cacheKey = (modelKey != null && !modelKey.isEmpty()) ? modelKey : "__default_ground__";
        java.util.List<TaillightSlot> slots = TAILLIGHT_SLOT_CACHE.computeIfAbsent(
                cacheKey, ignored -> new java.util.ArrayList<>(8));
        // 1. 物理同点双灯丝（如野马尾灯+刹车灯重合在完全同一位置）复用同一槽位
        for (TaillightSlot s : slots) {
            float dx = lx - s.lx;
            float dy = ly - s.ly;
            float dz = lz - s.lz;
            if (dx * dx + dy * dy + dz * dz <= TAILLIGHT_COLOCATED_SQ) {
                return s.id;
            }
        }
        // 2. 同名灯具按底盘局部坐标匹配（如 S15 的 taillight_left / brakelight_left 各自独立锁定槽位）
        if (!normName.isEmpty()) {
            TaillightSlot best = null;
            float bestDistSq = TAILLIGHT_SAME_NAME_SQ;
            for (TaillightSlot s : slots) {
                if (!normName.equals(s.name)) {
                    continue;
                }
                float dx = lx - s.lx;
                float dy = ly - s.ly;
                float dz = lz - s.lz;
                float d2 = dx * dx + dy * dy + dz * dz;
                if (d2 <= bestDistSq) {
                    bestDistSq = d2;
                    best = s;
                }
            }
            if (best != null) {
                return best.id;
            }
        }
        // 3. 首次出现的独立红灯腔体：分配永久槽位（每车最多 12 条独立尾灯流光）
        if (slots.size() < MAX_FRAME_TAILLIGHTS) {
            int id = slots.size();
            slots.add(new TaillightSlot(id, normName, lx, ly, lz));
            return id;
        }
        // 超出上限时回落到最近槽位
        int nearestId = 0;
        float nearestDistSq = Float.POSITIVE_INFINITY;
        for (TaillightSlot s : slots) {
            float dx = lx - s.lx;
            float dy = ly - s.ly;
            float dz = lz - s.lz;
            float d2 = dx * dx + dy * dy + dz * dz;
            if (d2 < nearestDistSq) {
                nearestDistSq = d2;
                nearestId = s.id;
            }
        }
        return nearestId;
    }

    private static void recordFrameTaillight(Vector3f camRelCenter, Vector3f axisWorld,
                                             float halfHeight, float r, float g, float b, float brightness) {
        if (currentGroundCamPos == null) {
            return;
        }
        Vector3f local = INV_CHASSIS_MAT.transformPosition(new Vector3f(camRelCenter));
        if (!finite(local)) {
            return;
        }
        // 使用 cameraState.pos + camRelCenter 算出本帧尾灯灯罩的像素级精确世界坐标（含车身侧倾/俯仰，0 脱节！）
        double wx = currentGroundCamPos.x + camRelCenter.x;
        double wy = currentGroundCamPos.y + camRelCenter.y;
        double wz = currentGroundCamPos.z + camRelCenter.z;
        int key = resolveStableTaillightSlot(currentWheelModelKey, currentObjectName, local.x, local.y, local.z);
        boolean isBrake = isBrakeLightName(currentObjectName);
        // 仅当同一永久槽位在本帧多次提交（例如共位双灯丝尾灯+刹车灯）时合并亮度，分体灯具各自独立成带！
        for (int i = 0; i < frameTaillightCount; i++) {
            if (TAIL_KEY[i] == key) {
                TAIL_LX[i] = 0.5F * (TAIL_LX[i] + local.x);
                TAIL_LY[i] = 0.5F * (TAIL_LY[i] + local.y);
                TAIL_LZ[i] = 0.5F * (TAIL_LZ[i] + local.z);
                TAIL_WX[i] = 0.5D * (TAIL_WX[i] + wx);
                TAIL_WY[i] = 0.5D * (TAIL_WY[i] + wy);
                TAIL_WZ[i] = 0.5D * (TAIL_WZ[i] + wz);
                TAIL_IS_BRAKE[i] = TAIL_IS_BRAKE[i] && isBrake;
                if (brightness > TAIL_BRIGHT[i]) {
                    TAIL_BRIGHT[i] = brightness;
                    TAIL_R[i] = clamp(r, 0.0F, 1.0F);
                    TAIL_G[i] = clamp(g, 0.0F, 1.0F);
                    TAIL_B[i] = clamp(b, 0.0F, 1.0F);
                }
                if (halfHeight > TAIL_H[i]) {
                    TAIL_H[i] = halfHeight;
                }
                return;
            }
        }
        if (frameTaillightCount >= MAX_FRAME_TAILLIGHTS) {
            return;
        }
        int slot = frameTaillightCount++;
        TAIL_KEY[slot] = key;
        TAIL_WX[slot] = wx;
        TAIL_WY[slot] = wy;
        TAIL_WZ[slot] = wz;
        TAIL_LX[slot] = local.x;
        TAIL_LY[slot] = local.y;
        TAIL_LZ[slot] = local.z;
        TAIL_AX[slot] = axisWorld.x;
        TAIL_AY[slot] = axisWorld.y;
        TAIL_AZ[slot] = axisWorld.z;
        TAIL_H[slot] = halfHeight;
        TAIL_R[slot] = clamp(r, 0.0F, 1.0F);
        TAIL_G[slot] = clamp(g, 0.0F, 1.0F);
        TAIL_B[slot] = clamp(b, 0.0F, 1.0F);
        TAIL_BRIGHT[slot] = brightness;
        TAIL_IS_BRAKE[slot] = isBrake;
    }

    private static float groundSwivel;

    private static float readHeadlightSwivel(ProxyModelRenderer.ProxyRenderState<?> state) {
        if (!IrisAddonConfig.headlightSteering() || state.proxyState == null || mGtWheelSteer == null) return 0;
        try {
            if (fHasGroundTelemetry != null && !fHasGroundTelemetry.getBoolean(state.proxyState)) return 0;
            Object telemetry = fGroundTelemetry.get(state.proxyState);
            if (telemetry == null) return 0;
            float steer = ((Number) mGtWheelSteer.invoke(telemetry, state.partialTick)).floatValue();
            // FlyMe uses 28 degrees for normal full lock. Extended wheel mode
            // can exceed that, but never turn the lamps past the selected limit.
            if (!Float.isFinite(steer)) return 0;
            float fraction = Math.clamp(steer / 28f, -1f, 1f);
            return (float) Math.toRadians(fraction * IrisAddonConfig.headlightSteeringAngle());
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return 0;
        }
    }

    private static float headlightSwivel(Vector3f mouth, Vector3f axis) {
        if (groundSwivel == 0 || !currentVehicleGround || !groundBeamPassActive || !invChassisValid
                || isTurnSignalName(currentObjectName)) return 0;
        // Some packs attach both headlight beams to the body bone. Check the
        // direction and position in vehicle space rather than relying on its name.
        Matrix4f inv = INV_CHASSIS_MAT;
        float forward = inv.m02() * axis.x + inv.m12() * axis.y + inv.m22() * axis.z;
        float localZ = inv.m02() * mouth.x + inv.m12() * mouth.y + inv.m22() * mouth.z + inv.m32();
        return forward > .8f && (localZ > 0 || isHeadlightLampName(currentObjectName)) ? groundSwivel : 0;
    }

    private record BufferedGroundBeam(VolumetricBeam beam, Vector3f mouthCam, Vector3f lensAxis,
                                      float swivel, float radiusEnd) {}

    private record EmissiveHeadlightBox(float minX, float minY, float minZ,
                                        float maxX, float maxY, float maxZ) {
    }

    private static boolean groundBeamPassActive;
    private static final java.util.List<BufferedGroundBeam> frameGroundBeams = new java.util.ArrayList<>(8);
    private static final java.util.List<EmissiveHeadlightBox> frameEmissiveHeadlights = new java.util.ArrayList<>(12);

    private static boolean isHeadlightLampName(String objectName) {
        if (objectName == null || objectName.isEmpty()) {
            return false;
        }
        String lower = objectName.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("turn") || lower.contains("blink") || lower.contains("signal")
                || lower.contains("amber") || lower.contains("hazard") || lower.contains("indicator")
                || lower.contains("tail") || lower.contains("brake") || lower.contains("reverse")
                || lower.contains("lens") || lower.contains("glass")) {
            return false;
        }
        return lower.contains("headlight") || lower.contains("highbeam") || lower.contains("lowbeam")
                || lower.contains("frontlight") || lower.contains("front_light")
                || lower.contains("大灯") || lower.contains("远光") || lower.contains("近光");
    }

    private static void flushGroundBeams(ProxyModelRenderer.ProxyRenderState<?> state) {
        groundBeamPassActive = false;
        if (frameGroundBeams.isEmpty()) {
            frameEmissiveHeadlights.clear();
            return;
        }
        Vec3 eye = cameraPosition();
        Vector3f carRight = null;
        if (state != null) {
            float yaw = Float.isFinite(state.yaw) ? state.yaw
                    : (state.proxyState != null && Float.isFinite(state.proxyState.yaw) ? state.proxyState.yaw : Float.NaN);
            if (Float.isFinite(yaw)) {
                double rad = Math.toRadians(yaw);
                carRight = new Vector3f((float) Math.cos(rad), 0.0F, (float) Math.sin(rad));
            }
        }
        for (int bi = 0; bi < frameGroundBeams.size(); bi++) {
            BufferedGroundBeam entry = frameGroundBeams.get(bi);
            VolumetricBeam base = entry.beam();
            if (eye == null || frameEmissiveHeadlights.size() < 2) {
                VolumetricBeamCollector.add(base);
                continue;
            }
            // 若同侧相邻灯具已经单独定义了第二条光束，则保持各自独立不重复合并
            boolean hasAdjacentBeam = false;
            Vector3f m = entry.mouthCam();
            for (int bj = 0; bj < frameGroundBeams.size(); bj++) {
                if (bj == bi) {
                    continue;
                }
                if (m.distanceSquared(frameGroundBeams.get(bj).mouthCam()) < 0.38F * 0.38F) {
                    hasAdjacentBeam = true;
                    break;
                }
            }
            if (hasAdjacentBeam) {
                VolumetricBeamCollector.add(base);
                continue;
            }
            // Fit the mouth to the stationary housings before rotating the light.
            Vector3f axis = entry.lensAxis();
            Vector3f side;
            if (carRight != null) {
                side = new Vector3f(carRight).fma(-carRight.dot(axis), axis);
                if (side.lengthSquared() < 1.0E-6F) {
                    side = VolumetricBeam.basis(axis)[0];
                } else {
                    side.normalize();
                }
            } else {
                side = VolumetricBeam.basis(axis)[0];
            }
            Vector3f up = new Vector3f(axis).cross(side);
            if (up.lengthSquared() < 1.0E-6F) {
                VolumetricBeamCollector.add(base);
                continue;
            }
            up.normalize();

            float minS = Float.POSITIVE_INFINITY, maxS = Float.NEGATIVE_INFINITY;
            float minU = Float.POSITIVE_INFINITY, maxU = Float.NEGATIVE_INFINITY;
            float maxA = Float.NEGATIVE_INFINITY;
            int matched = 0;
            for (EmissiveHeadlightBox hl : frameEmissiveHeadlights) {
                float cx = 0.5F * (hl.minX + hl.maxX) - m.x;
                float cy = 0.5F * (hl.minY + hl.maxY) - m.y;
                float cz = 0.5F * (hl.minZ + hl.maxZ) - m.z;
                if (cx * cx + cy * cy + cz * cz > 0.42F * 0.42F) {
                    continue;
                }
                float dU = cx * up.x + cy * up.y + cz * up.z;
                float dA = cx * axis.x + cy * axis.y + cz * axis.z;
                if (Math.abs(dU) > 0.20F || Math.abs(dA) > 0.25F) {
                    continue;
                }
                matched++;
                for (int ci = 0; ci < 8; ci++) {
                    float vx = ((ci & 1) == 0 ? hl.minX : hl.maxX) - m.x;
                    float vy = ((ci & 2) == 0 ? hl.minY : hl.maxY) - m.y;
                    float vz = ((ci & 4) == 0 ? hl.minZ : hl.maxZ) - m.z;
                    float ps = vx * side.x + vy * side.y + vz * side.z;
                    float pu = vx * up.x + vy * up.y + vz * up.z;
                    float pa = vx * axis.x + vy * axis.y + vz * axis.z;
                    if (ps < minS) minS = ps;
                    if (ps > maxS) maxS = ps;
                    if (pu < minU) minU = pu;
                    if (pu > maxU) maxU = pu;
                    if (pa > maxA) maxA = pa;
                }
            }
            if (matched < 2 || !Float.isFinite(minS) || !Float.isFinite(maxS)) {
                VolumetricBeamCollector.add(base);
                continue;
            }
            // 同侧双大灯（如 S15 外侧近光+内侧远光）合并为居中宽幅扁椭圆单束光：完整覆盖双灯腔且不增加 GPU 开销
            float midS = 0.5F * (minS + maxS);
            float midU = 0.5F * (minU + maxU);
            float fwdA = Math.max(0.0F, maxA + 0.025F);
            double originX = eye.x + m.x + side.x * midS + up.x * midU + axis.x * fwdA;
            double originY = eye.y + m.y + side.y * midS + up.y * midU + axis.y * fwdA;
            double originZ = eye.z + m.z + side.z * midS + up.z * midU + axis.z * fwdA;

            float halfW = Math.max(0.08F, 0.5F * (maxS - minS));
            float halfH = Math.max(0.04F, 0.5F * (maxU - minU));
            float mergedStartR = clamp(halfW * 1.06F, 0.14F, 0.24F);
            float aspectY = clamp((halfH * 1.35F) / halfW, 0.52F, 0.80F);
            float length = base.range();
            float tanHalf = entry.radiusEnd() > mergedStartR + 1.0E-4F
                    ? (entry.radiusEnd() - mergedStartR) / length
                    : Math.max(0.02F, entry.radiusEnd() / length);
            tanHalf = clamp(tanHalf, 0.005F, 6.0F);
            float angleDeg = (float) Math.toDegrees(2.0D * Math.atan(tanHalf));
            float startOffset = -mergedStartR / tanHalf;

            if (entry.swivel() != 0) side.rotateY(entry.swivel());
            VolumetricBeamCollector.add(new VolumetricBeam(
                    originX, originY, originZ,
                    base.axis(), length, angleDeg, startOffset,
                    base.baseR(), base.baseG(), base.baseB(), base.brightness(),
                    null, base.ignoreRootEntityId(),
                    false, null, 0.0F, length, 0.0F, aspectY, side));
        }
        frameGroundBeams.clear();
        frameEmissiveHeadlights.clear();
    }

    public static void beginGroundWheels(ProxyModelRenderer.ProxyRenderState<?> state, PoseStack poseStack,
                                         Vec3 cameraPos) {
        collectingGroundWheels = false;
        wheelStackDepth = 0;
        invChassisValid = false;
        frameTaillightCount = 0;
        frameGroundBeams.clear();
        frameEmissiveHeadlights.clear();
        groundBeamPassActive = true;
        groundSwivel = state == null ? 0 : readHeadlightSwivel(state);
        currentGroundCamPos = cameraPos != null ? cameraPos : cameraPosition();
        currentWheelModelKey = null;
        if (state == null || poseStack == null) {
            return;
        }
        String key = (state.proxyState != null && state.proxyState.config != null
                ? state.proxyState.config.definitionId() : "") + "|" + state.modelId;
        currentWheelModelKey = key;
        CHASSIS_MAT.set(poseStack.last().pose())
                .rotate(Axis.YP.rotationDegrees(-state.yaw));
        try {
            CHASSIS_MAT.invert(INV_CHASSIS_MAT);
            invChassisValid = true;
        } catch (Throwable ignored) {
            invChassisValid = false;
            return;
        }
        if (WHEEL_RIG_CACHE.containsKey(key)) {
            // 已经缓存了该车型的精确底盘局部 4 轮坐标，无需每帧重算旋转车轮顶点（彻底消灭车轮自转抖动！）
            return;
        }
        collectingGroundWheels = true;
        for (int i = 0; i < 4; i++) {
            WHEEL_CAPTURED[i] = false;
            WHEEL_MIN_X[i] = Float.POSITIVE_INFINITY;
            WHEEL_MIN_Y[i] = Float.POSITIVE_INFINITY;
            WHEEL_MIN_Z[i] = Float.POSITIVE_INFINITY;
            WHEEL_MAX_X[i] = Float.NEGATIVE_INFINITY;
            WHEEL_MAX_Y[i] = Float.NEGATIVE_INFINITY;
            WHEEL_MAX_Z[i] = Float.NEGATIVE_INFINITY;
        }
    }

    public static void pushWheelObject(String name) {
        if (!collectingGroundWheels) {
            return;
        }
        int inherited = wheelStackDepth > 0 ? WHEEL_SLOT_STACK[wheelStackDepth - 1] : -1;
        int slot = classifyWheelSlot(name);
        int active = slot >= 0 ? slot : inherited;
        if (wheelStackDepth < WHEEL_SLOT_STACK.length) {
            WHEEL_SLOT_STACK[wheelStackDepth] = active;
        }
        wheelStackDepth++;
    }

    public static void popWheelObject() {
        if (!collectingGroundWheels) {
            return;
        }
        if (wheelStackDepth > 0) {
            wheelStackDepth--;
        }
    }

    public static void captureGroundWheel(BBFaceContainer faces, PoseStack pose) {
        if (!collectingGroundWheels || !invChassisValid || faces == null || pose == null) {
            return;
        }
        int slot = classifyWheelSlot(faces.getName());
        if (slot < 0 && wheelStackDepth > 0) {
            slot = WHEEL_SLOT_STACK[Math.min(wheelStackDepth - 1, WHEEL_SLOT_STACK.length - 1)];
        }
        if (slot < 0 || slot >= 4) {
            return;
        }
        // 将渲染中的车轮顶点变换回底盘静止局部坐标系，测出该车型不变的真实轮轴坐标！
        Matrix4f m = new Matrix4f(INV_CHASSIS_MAT).mul(pose.last().pose());
        Vector3f tmp = new Vector3f();
        for (BBFace face : faces.getFaces()) {
            if (face == null || face.vertices == null) {
                continue;
            }
            for (BBFace.BBVertex v : face.vertices) {
                if (v == null) {
                    continue;
                }
                m.transformPosition(v.x, v.y, v.z, tmp);
                if (!finite(tmp)) {
                    continue;
                }
                if (tmp.x < WHEEL_MIN_X[slot]) WHEEL_MIN_X[slot] = tmp.x;
                if (tmp.y < WHEEL_MIN_Y[slot]) WHEEL_MIN_Y[slot] = tmp.y;
                if (tmp.z < WHEEL_MIN_Z[slot]) WHEEL_MIN_Z[slot] = tmp.z;
                if (tmp.x > WHEEL_MAX_X[slot]) WHEEL_MAX_X[slot] = tmp.x;
                if (tmp.y > WHEEL_MAX_Y[slot]) WHEEL_MAX_Y[slot] = tmp.y;
                if (tmp.z > WHEEL_MAX_Z[slot]) WHEEL_MAX_Z[slot] = tmp.z;
                WHEEL_CAPTURED[slot] = true;
            }
        }
    }

    /** 0=FL(左前), 1=FR(右前), 2=RL(左后), 3=RR(右后)；非车轮返回 -1。 */
    private static int classifyWheelSlot(String name) {
        if (name == null || name.isEmpty()) {
            return -1;
        }
        String s = name.toLowerCase(java.util.Locale.ROOT);
        if (s.contains("steering") || s.contains("column") || s.contains("spare")
                || s.contains("cover") || s.contains("fender") || s.contains("arch")) {
            return -1;
        }
        boolean isWheel = s.contains("wheel") || s.contains("tire") || s.contains("tyre");
        if (!isWheel) {
            return -1;
        }
        boolean front = s.contains("front") || s.contains("_fl") || s.contains("_fr") || s.endsWith("fl") || s.endsWith("fr");
        boolean rear = s.contains("back") || s.contains("rear") || s.contains("_rl") || s.contains("_rr") || s.endsWith("rl") || s.endsWith("rr");
        boolean left = s.contains("left") || s.contains("_fl") || s.contains("_rl") || s.endsWith("fl") || s.endsWith("rl");
        boolean right = s.contains("right") || s.contains("_fr") || s.contains("_rr") || s.endsWith("fr") || s.endsWith("rr");
        if (front && left) return 0;
        if (front && right) return 1;
        if (rear && left) return 2;
        if (rear && right) return 3;
        return -1;
    }

    private static boolean groundFxReflectChecked;
    private static boolean loggedGroundFxError;
    private static Field fGroundTelemetry;
    private static Field fGroundOnGround;
    private static Field fGroundBraking;
    private static Field fGroundHandbraking;
    private static Field fGroundDrifting;
    private static Field fGroundReversing;
    private static Field fGroundLaunchCharge;
    private static Method mGroundTrackWidth;
    private static Method mGroundWheelbase;
    private static Method mGtSpeedMps;
    private static Method mGtLaunchCharge;
    private static Method mGtWheelSteer, mGtWheelSpin, mGroundWheelRadius;
    private static Method mGtInitialized;

    public static void sampleGroundEffects(ProxyModelRenderer.ProxyRenderState<?> state, PoseStack poseStack) {
        boolean wasCollecting = collectingGroundWheels;
        collectingGroundWheels = false;
        wheelStackDepth = 0;
        flushGroundBeams(state);
        if (state == null || state.proxyState == null || state.entity == null || poseStack == null) {
            return;
        }
        if (wasCollecting && currentWheelModelKey != null
                && (WHEEL_CAPTURED[0] || WHEEL_CAPTURED[1] || WHEEL_CAPTURED[2] || WHEEL_CAPTURED[3])) {
            CachedWheelRig rig = new CachedWheelRig();
            for (int i = 0; i < 4; i++) {
                if (WHEEL_CAPTURED[i]) {
                    rig.localX[i] = 0.5F * (WHEEL_MIN_X[i] + WHEEL_MAX_X[i]);
                    rig.localY[i] = WHEEL_MIN_Y[i];
                    rig.localZ[i] = 0.5F * (WHEEL_MIN_Z[i] + WHEEL_MAX_Z[i]);
                    rig.valid[i] = true;
                }
            }
            WHEEL_RIG_CACHE.put(currentWheelModelKey, rig);
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) {
            return;
        }
        ClientProxyStateRegistry.ClientProxyState ps = state.proxyState;
        try {
            if (!groundFxReflectChecked) {
                groundFxReflectChecked = true;
                Class<?> cls = ps.getClass();
                fGroundOnGround = findField(cls, "groundOnGround");
                fGroundBraking = findField(cls, "groundBraking");
                fGroundHandbraking = findField(cls, "groundHandbraking");
                fGroundDrifting = findField(cls, "groundDrifting");
                fGroundReversing = findField(cls, "groundReversing");
                fGroundLaunchCharge = findField(cls, "groundLaunchCharge");
            }
            float modelScale = (ps.config != null && Float.isFinite(ps.config.modelScale()) && ps.config.modelScale() > 0.05F)
                    ? ps.config.modelScale() : 1.0F;
            Object gCfg = fGroundConfig != null ? fGroundConfig.get(ps) : null;
            float trackWidth = 1.55F * modelScale;
            float wheelbase = 2.85F * modelScale;
            if (gCfg != null) {
                if (mGroundTrackWidth == null) {
                    mGroundTrackWidth = findNoArgMethod(gCfg.getClass(), "trackWidth");
                    mGroundWheelbase = findNoArgMethod(gCfg.getClass(), "wheelbase");
                    mGroundWheelRadius = findNoArgMethod(gCfg.getClass(), "wheelRadius");
                }
                if (mGroundTrackWidth != null) {
                    float tw = ((Number) mGroundTrackWidth.invoke(gCfg)).floatValue();
                    if (Float.isFinite(tw) && tw > 0.2F) {
                        trackWidth = tw * modelScale;
                    }
                }
                if (mGroundWheelbase != null) {
                    float wb = ((Number) mGroundWheelbase.invoke(gCfg)).floatValue();
                    if (Float.isFinite(wb) && wb > 0.4F) {
                        wheelbase = wb * modelScale;
                    }
                }
            } else if (ps.config != null) {
                float hw = ps.config.hitboxWidth();
                if (Float.isFinite(hw) && hw > 0.4F) {
                    trackWidth = hw * 0.64F;
                    wheelbase = hw * 1.15F;
                }
            }

            float speedMps = (float) (Math.sqrt(ps.vx * ps.vx + ps.vz * ps.vz) * 20.0D);
            float launchCharge = fGroundLaunchCharge != null ? fGroundLaunchCharge.getFloat(ps) : 0.0F;
            float pt = BeamEntityOccluder.currentPartialTick();
            float steerDeg = Float.NaN, rollingMps = Float.NaN;
            Object gt = fGroundTelemetry != null ? fGroundTelemetry.get(ps) : null;
            if (gt != null) {
                if (mGtInitialized == null) {
                    mGtInitialized = findNoArgMethod(gt.getClass(), "isInitialized");
                    mGtSpeedMps = findFloatArgMethod(gt.getClass(), "speedMps");
                    mGtLaunchCharge = findFloatArgMethod(gt.getClass(), "launchCharge");
                    mGtWheelSpin = findFloatArgMethod(gt.getClass(), "wheelSpinDeg");
                }
                boolean gtReady = mGtInitialized == null || Boolean.TRUE.equals(mGtInitialized.invoke(gt));
                if (gtReady) {
                    if (mGtSpeedMps != null) {
                        float sp = ((Number) mGtSpeedMps.invoke(gt, 1.0F)).floatValue();
                        if (Float.isFinite(sp)) {
                            speedMps = sp;
                        }
                    }
                    if (mGtLaunchCharge != null) {
                        float lc = ((Number) mGtLaunchCharge.invoke(gt, 1.0F)).floatValue();
                        if (Float.isFinite(lc)) {
                            launchCharge = Math.max(launchCharge, lc);
                        }
                    }
                    if (!FlyMeWheels.available() && mGtWheelSteer != null) {
                        steerDeg = ((Number) mGtWheelSteer.invoke(gt, pt)).floatValue();
                    }
                    if (!FlyMeWheels.available() && gCfg != null && mGroundWheelRadius != null && mGtWheelSpin != null) {
                        // FlyMe integrates spin in physics units before model scaling, once per tick.
                        float radius = ((Number) mGroundWheelRadius.invoke(gCfg)).floatValue();
                        float spin0 = ((Number) mGtWheelSpin.invoke(gt, 0f)).floatValue();
                        float spin1 = ((Number) mGtWheelSpin.invoke(gt, 1f)).floatValue();
                        if (radius > 0) rollingMps = (float) Math.toRadians(Math.abs(spin1 - spin0)) * radius * 20f;
                    }
                }
            }
            boolean onGround = fGroundOnGround != null ? fGroundOnGround.getBoolean(ps) : ps.onGround;
            boolean braking = fGroundBraking != null && fGroundBraking.getBoolean(ps);
            boolean handbraking = fGroundHandbraking != null && fGroundHandbraking.getBoolean(ps);
            boolean drifting = fGroundDrifting != null && fGroundDrifting.getBoolean(ps);
            boolean reversing = fGroundReversing != null && fGroundReversing.getBoolean(ps);

            Entity ent = state.entity;
            double cx = ent.xo + (ent.getX() - ent.xo) * pt;
            double cy = ent.yo + (ent.getY() - ent.yo) * pt;
            double cz = ent.zo + (ent.getZ() - ent.zo) * pt;
            float yaw = ps.yaw;
            if (!Float.isFinite(yaw)) {
                yaw = ent.getYRot();
            }

            double baseWX = Double.isFinite(state.x) ? state.x : cx;
            double baseWY = Double.isFinite(state.y) ? state.y : cy;
            double baseWZ = Double.isFinite(state.z) ? state.z : cz;
            float smoothYaw = Float.isFinite(state.yaw) ? state.yaw : yaw;
            double yawRad = Math.toRadians(smoothYaw);
            double yCos = Math.cos(yawRad);
            double ySin = Math.sin(yawRad);

            // 纯世界坐标计算 4 个车轮位置（state.x/y/z + -state.yaw 旋转缓存的车型底盘局部坐标），
            // 彻底脱离 camera.position() 与 PoseStack 相机相对偏移：哪怕 CPU 满载掉帧，车辙印也绝不抖动错位！
            CachedWheelRig cachedRig = currentWheelModelKey != null ? WHEEL_RIG_CACHE.get(currentWheelModelKey) : null;
            double[] exactWX = null;
            double[] exactWY = null;
            double[] exactWZ = null;
            boolean[] exactValid = null;
            if (!FlyMeWheels.available() && cachedRig != null) {
                exactWX = new double[4];
                exactWY = new double[4];
                exactWZ = new double[4];
                exactValid = new boolean[4];
                for (int i = 0; i < 4; i++) {
                    if (cachedRig.valid[i]) {
                        double lx = cachedRig.localX[i];
                        double ly = cachedRig.localY[i];
                        double lz = cachedRig.localZ[i];
                        // Axis.YP.rotationDegrees(-smoothYaw) 精确变换
                        exactWX[i] = baseWX + lx * yCos - lz * ySin;
                        exactWY[i] = baseWY + ly;
                        exactWZ[i] = baseWZ + lx * ySin + lz * yCos;
                        exactValid[i] = true;
                    }
                }
            }

            if (IrisAddonConfig.flymeGroundEffectsEnabled()) {
                IrisGroundEffectsCollector.sampleGroundVehicle(mc.level, ent.getId(), ent, pt,
                        baseWX, baseWY, baseWZ, smoothYaw, trackWidth, wheelbase,
                        exactWX, exactWY, exactWZ, exactValid,
                        speedMps, steerDeg, rollingMps, launchCharge,
                        onGround, braking, handbraking, drifting, reversing);
            }
            // 高速尾灯流光（>= 27 m/s 点燃，22..27 m/s 时保持吸附灯罩平滑淡出，绝不在灯后脱节悬空！）
            float absSpeed = Math.abs(speedMps);
            if (frameTaillightCount > 0 && absSpeed >= 22.0F
                    && !reversing && IrisAddonConfig.flymeTaillightTrailEnabled()) {
                float backX = (float) ySin;
                float backZ = (float) -yCos;
                boolean suppressBrakeTrail = ps.lightsOn();
                if (!suppressBrakeTrail) {
                    for (int k = 0; k < frameTaillightCount; k++) {
                        if (!TAIL_IS_BRAKE[k]) {
                            suppressBrakeTrail = true;
                            break;
                        }
                    }
                }
                for (int i = 0; i < frameTaillightCount; i++) {
                    if (suppressBrakeTrail && TAIL_IS_BRAKE[i]) {
                        // 开灯且尾灯已亮时不再额外叠加独立刹车灯流光；仅关灯刹车时拉出刹车灯流光
                        continue;
                    }
                    float rearDot = TAIL_AX[i] * backX + TAIL_AZ[i] * backZ;
                    if (rearDot < 0.20F) {
                        continue; // 仅朝后的尾灯 / 刹车灯拖出流光
                    }
                    IrisGroundEffectsCollector.sampleTaillightTrail(ent.getId(), TAIL_KEY[i],
                            TAIL_WX[i], TAIL_WY[i], TAIL_WZ[i], absSpeed, TAIL_H[i],
                            TAIL_R[i], TAIL_G[i], TAIL_B[i], TAIL_BRIGHT[i], braking);
                }
            }
            frameTaillightCount = 0;
            currentGroundCamPos = null;
        } catch (Throwable throwable) {
            if (!loggedGroundFxError) {
                loggedGroundFxError = true;
                LOGGER.warn("[Clair de Mcoo] 采集地面载具车轮特效失败（后续不再刷屏）", throwable);
            }
        }
    }

    private static Field findField(Class<?> cls, String name) {
        try {
            return cls.getField(name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findNoArgMethod(Class<?> cls, String name) {
        try {
            return cls.getMethod(name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findFloatArgMethod(Class<?> cls, String name) {
        try {
            return cls.getMethod(name, float.class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    /** 原版 {@code LightPass#darkness} 的等价量：{@code clamp(1 + 0.5 * clamp(skyDarken/11, 0, 1), 0, 1.5)}。 */
    private static float currentDarkness() {
        try {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft == null || minecraft.level == null) {
                return 1.0F;
            }
            int skyDarken = minecraft.level.getSkyDarken();
            return clamp(1.0F + 0.5F * clamp(skyDarken / 11.0F, 0.0F, 1.0F), 0.0F, 1.5F);
        } catch (Throwable throwable) {
            return 1.0F;
        }
    }

    private static Vec3 cameraPosition() {
        try {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft == null || minecraft.gameRenderer == null
                    || minecraft.gameRenderer.mainCamera() == null) {
                return null;
            }
            return minecraft.gameRenderer.mainCamera().position();
        } catch (Throwable throwable) {
            return null;
        }
    }

    /** 均匀缩放估计（BB 模型只用统一 scale）：立方根 |det(3x3)|。 */
    private static float uniformScale(Matrix3f linear) {
        float determinant = linear.determinant();
        float scale = (float) Math.cbrt(Math.abs(determinant));
        if (!Float.isFinite(scale) || scale <= 1.0E-5F) {
            Vector3f x = linear.transform(new Vector3f(1.0F, 0.0F, 0.0F), new Vector3f());
            scale = x.length();
        }
        return Float.isFinite(scale) && scale > 1.0E-5F ? scale : 1.0F;
    }

    private static boolean finite(Vector3f vector) {
        return Float.isFinite(vector.x) && Float.isFinite(vector.y) && Float.isFinite(vector.z);
    }

    private static float clamp(float value, float min, float max) {
        if (!Float.isFinite(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }
}
