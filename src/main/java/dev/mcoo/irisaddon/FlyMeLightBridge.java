package dev.mcoo.irisaddon;

import java.lang.reflect.Method;
import java.util.List;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import dev.flymetothemcoo.adapter262.client.render.ProxyModelRenderer;
import dev.flymetothemcoo.adapter262.client.render.bbmodel.BBFace;
import dev.flymetothemcoo.adapter262.client.render.bbmodel.BBFaceContainer;
import dev.flymetothemcoo.adapter262.client.state.ClientProxyStateRegistry;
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
    private static final Logger LOGGER = LoggerFactory.getLogger("mcoo_light_iris_addon");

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
    }

    public static void setCurrentVehicleEntity(Entity entity) {
        if (entity == null) {
            currentVehicleRootId = -1;
            return;
        }
        Entity root = entity.getRootVehicle();
        currentVehicleRootId = (root != null ? root : entity).getId();
    }

    /**
     * 判断当前灯具是否为座舱内部指示灯/仪表灯（关闭星芒渲染，避免干扰驾驶视角）。
     * 结合官方载具包命名约定（light_* / &light_* / gearin / gearout / cockpit 等）与
     * 物理尺寸/近距特征双重判断，不误伤外部航行灯、频闪灯、防撞灯和着陆灯。
     */
    private static boolean isCockpitIndicator(String objectName, float rawMaxFlare, float distanceToCamera) {
        if (rawMaxFlare <= 0.35F) {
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
                    || lower.contains("autopilot") || lower.contains("pbrake")) {
                return true;
            }
        }
        // 距离驾驶员眼睛很近（< 2.4 格）且非大型着陆/频闪灯（<= 0.65 格）视为座舱内灯
        return distanceToCamera < 2.4F && rawMaxFlare <= 0.65F;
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
        float worldHalf = Math.max(halfWidth, halfHeight);
        float rawMaxFlare = Math.max(flareWidth, flareHeight);
        boolean cockpit = isCockpitIndicator(currentObjectName, rawMaxFlare, center.length());
        IrisPointLightCollector.add(new IrisPointLightCollector.PointLight(
                center.x, center.y, center.z,
                axisWorld.x, axisWorld.y, axisWorld.z,
                halfWidth, halfHeight,
                clamp(r, 0.0F, 1.0F), clamp(g, 0.0F, 1.0F), clamp(b, 0.0F, 1.0F),
                finalIntensity,
                // 座舱指示灯直接关闭星芒，外部航行/频闪/防撞/着陆灯保留星芒。
                cockpit ? 0.0F : 1.0F, false));
        if (!loggedFlare) {
            loggedFlare = true;
            LOGGER.info("[mcoo_light_iris_addon] flyme flare 接管首次：pos=({}, {}, {}) half={}x{} "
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
        float radiusStart = linear.transform(
                new Vector3f(basis[0]).mul(BEAM_START_RADIUS), new Vector3f()).length();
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
        VolumetricBeamCollector.add(new VolumetricBeam(originX, originY, originZ,
                axisWorld, length, angleDeg, startOffset,
                clamp(r, 0.0F, 1.0F), clamp(g, 0.0F, 1.0F), clamp(b, 0.0F, 1.0F),
                beamBrightness, null, currentVehicleRootId));
        if (!loggedBeam) {
            loggedBeam = true;
            LOGGER.info("[mcoo_light_iris_addon] flyme beam 接管首次：len={} radiusStart={} radiusEnd={} "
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

    public static void collectLampFaces(BBFaceContainer container, Matrix4f pose,
                                        float r, float g, float b, float brightness) {
        if (container == null || pose == null) {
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
            IrisLampFaceCollector.countQuad(container.getName());
            if (!loggedLamp) {
                loggedLamp = true;
                LOGGER.info("[mcoo_light_iris_addon] flyme 灯罩面接管首次：object={} quads={} rgb=({}, {}, {}) "
                                + "brightness={}",
                        container.getName(), quads, String.format("%.2f", r),
                        String.format("%.2f", g), String.format("%.2f", b),
                        String.format("%.2f", brightness));
            }
        }
    }

    // ------------------------------------------------------------------
    // ④ 翼尖涡流拖尾（满帧率 3D 平滑轨迹 + 机动过载增强）
    // ------------------------------------------------------------------

    public static void recordWingtipTrails(ProxyModelRenderer.ProxyRenderState<?> state, PoseStack poseStack) {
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
            if (!(rawList instanceof List<?> trails) || trails.isEmpty()) {
                return;
            }
            Vec3 eye = cameraPosition();
            if (eye == null) {
                return;
            }
            boolean airplane = mConfigAirplane == null || Boolean.TRUE.equals(mConfigAirplane.invoke(config));
            boolean allowEmit = airplane || proxy.onGround;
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

            for (int i = 0; i < trails.size(); i++) {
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
                float minSpeed = ((Number) mTrailMinSpeed.invoke(emitter)).floatValue();
                if (!allowEmit || speed < minSpeed) {
                    IrisWingtipTrailCollector.breakTrail(entityId, i);
                    continue;
                }
                float lx = ((Number) mTrailX.invoke(emitter)).floatValue();
                float ly = ((Number) mTrailY.invoke(emitter)).floatValue();
                float lz = ((Number) mTrailZ.invoke(emitter)).floatValue();
                int lifetimeTicks = ((Number) mTrailLifetime.invoke(emitter)).intValue();
                float spread = ((Number) mTrailSpread.invoke(emitter)).floatValue();

                mat.transformPosition(lx, ly, lz, tipCam);
                if (!finite(tipCam)) {
                    continue;
                }
                // 超过 minSpeed 后渐进起雾，叠加机动 G 值加成（拉杆/急转时明显变浓加粗）
                float speedRamp = clamp((float) ((speed - minSpeed) / Math.max(8.0D, minSpeed * 0.65D)), 0.15F, 1.0F);
                float contrailAmount = IrisAddonConfig.flymeContrailAmount();
                double worldY = eye.y + tipCam.y;
                // 高空冷空气（Y > 120）尾迹云更持久浓密，低空机场表演也清晰可见！
                float altitudeBonus = clamp((float) ((worldY - 120.0D) / 140.0D), 0.0F, 1.0F);
                float intensity = (0.55F + 0.45F * speedRamp) * (1.0F + 0.75F * gBoost + 0.20F * altitudeBonus);
                float baseRadius = clamp(0.085F + spread * 0.35F, 0.065F, 0.22F) * (1.0F + 0.35F * gBoost);
                float baseLifeSec = (lifetimeTicks / 20.0F) * 1.45F;
                float contrailLifeSec = (6.0F + 4.5F * altitudeBonus) * Math.min(contrailAmount, 1.5F);
                float lifetimeSec = Math.max(0.85F, (baseLifeSec + contrailLifeSec) * lengthScale);

                IrisWingtipTrailCollector.recordPoint(entityId, i,
                        eye.x + tipCam.x, worldY, eye.z + tipCam.z,
                        intensity, baseRadius, lifetimeSec, nowSec);
            }
        } catch (Throwable throwable) {
            if (!loggedTrailError) {
                loggedTrailError = true;
                LOGGER.warn("[mcoo_light_iris_addon] 采集飞机翼尖涡流轨迹失败（后续不再刷屏）", throwable);
            }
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
