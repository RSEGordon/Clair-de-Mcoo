package dev.mcoo.irisaddon;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 与 {@code flymetothemcoo >= 26.57} 新增官方引擎/喷口 API（{@code dev.flymetothemcoo.api.EngineStatus}
 * 与 {@code FlyMeApi#registerExhaustRenderer}）的零强依赖桥接层。
 *
 * <p>全部 API 类与方法均经一次性反射缓存访问，因此：</p>
 * <ul>
 *   <li>未安装 {@code flymetothemcoo} 或使用旧版（&lt; 26.57）时静默跳过，绝不抛出
 *       {@code NoClassDefFoundError}，旧版网格探测兜底照常工作；</li>
 *   <li>在 Iris 光影启用且「加力喷口尾焰」开启时，对含 {@code AFTERBURNING_JET} 喷口的载具返回 {@code true}，
 *       由 {@code flymetothemcoo} 原生隐藏模型内置替代尾焰（{@code variable.fly_reheat = 0}）；</li>
 *   <li>未开光影或关闭「加力喷口尾焰」开关时返回 {@code false}，100% 交回原生渲染；</li>
 *   <li>普通喷气机（{@code EngineStatus.Type.JET}，如日蚀 500）只采集精确喷口世界坐标用于高空尾迹云，
 *       绝不绘制加力尾焰。</li>
 * </ul>
 */
public final class FlyMeExhaustApiBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger("Mcoo Radiance");

    public enum NozzleType {
        JET,
        AFTERBURNING_JET,
        SPACESHIP;

        static NozzleType parse(Object rawEnum, boolean supportsAfterburner) {
            if (rawEnum instanceof Enum<?> e) {
                String name = e.name();
                if ("SPACESHIP".equals(name)) {
                    return SPACESHIP;
                }
                if ("AFTERBURNING_JET".equals(name)) {
                    return AFTERBURNING_JET;
                }
                if ("JET".equals(name)) {
                    return JET;
                }
            }
            return supportsAfterburner ? AFTERBURNING_JET : JET;
        }
    }

    public record NozzleSnapshot(
            String id,
            NozzleType type,
            boolean supportsAfterburner,
            double worldX, double worldY, double worldZ,
            float dirX, float dirY, float dirZ,
            float rightX, float rightY, float rightZ,
            float upX, float upY, float upZ,
            float rx, float ry,
            boolean afterburnerActive,
            float afterburnerIntensity,
            int colorRgb
    ) {
        public boolean isSpaceship() {
            return type == NozzleType.SPACESHIP;
        }
    }

    public record StatusSnapshot(
            String instanceId,
            String definitionId,
            float enginePower,
            float engineTarget,
            boolean boostActive,
            List<NozzleSnapshot> nozzles,
            boolean hasAfterburningNozzle,
            boolean hasSpaceshipNozzle
    ) {
    }

    private static boolean initialized;
    private static boolean apiAvailable;
    private static boolean registered;
    private static boolean errorLogged;
    private static AutoCloseable registrationHandle;

    private static Method mEngineStatusById;
    private static Method mStatusInstanceId;
    private static Method mStatusDefinitionId;
    private static Method mStatusEnginePower;
    private static Method mStatusEngineTarget;
    private static Method mStatusBoostActive;
    private static Method mStatusNozzles;

    private static Method mNozzleId;
    private static Method mNozzleType;
    private static Method mNozzleSupportsAfterburner;
    private static Method mNozzleWorldPosition;
    private static Method mNozzleDirection;
    private static Method mNozzleRight;
    private static Method mNozzleUp;
    private static Method mNozzleRadiusX;
    private static Method mNozzleRadiusY;
    private static Method mNozzleAfterburnerActive;
    private static Method mNozzleAfterburnerIntensity;
    private static Method mNozzleColorRgb;

    private static Method mVecX;
    private static Method mVecY;
    private static Method mVecZ;

    private FlyMeExhaustApiBridge() {
    }

    public static synchronized void registerIfAvailable() {
        if (initialized) {
            return;
        }
        initialized = true;
        try {
            Class<?> apiClass = Class.forName("dev.flymetothemcoo.api.FlyMeApi");
            Class<?> statusClass = Class.forName("dev.flymetothemcoo.api.EngineStatus");
            Class<?> nozzleClass = Class.forName("dev.flymetothemcoo.api.EngineStatus$Nozzle");
            Class<?> vectorClass = Class.forName("dev.flymetothemcoo.api.EngineStatus$Vector");

            Method registerMethod = apiClass.getMethod("registerExhaustRenderer", Predicate.class);
            mEngineStatusById = apiClass.getMethod("engineStatus", String.class);

            mStatusInstanceId = statusClass.getMethod("instanceId");
            mStatusDefinitionId = statusClass.getMethod("definitionId");
            mStatusEnginePower = statusClass.getMethod("enginePower");
            mStatusEngineTarget = statusClass.getMethod("engineTarget");
            mStatusBoostActive = statusClass.getMethod("boostActive");
            mStatusNozzles = statusClass.getMethod("nozzles");

            mNozzleId = nozzleClass.getMethod("id");
            try {
                mNozzleType = nozzleClass.getMethod("type");
            } catch (NoSuchMethodException ignored) {
                mNozzleType = null;
            }
            mNozzleSupportsAfterburner = nozzleClass.getMethod("supportsAfterburner");
            mNozzleWorldPosition = nozzleClass.getMethod("worldPosition");
            mNozzleDirection = nozzleClass.getMethod("direction");
            mNozzleRight = nozzleClass.getMethod("right");
            mNozzleUp = nozzleClass.getMethod("up");
            mNozzleRadiusX = nozzleClass.getMethod("radiusX");
            mNozzleRadiusY = nozzleClass.getMethod("radiusY");
            mNozzleAfterburnerActive = nozzleClass.getMethod("afterburnerActive");
            mNozzleAfterburnerIntensity = nozzleClass.getMethod("afterburnerIntensity");
            try {
                mNozzleColorRgb = nozzleClass.getMethod("colorRgb");
            } catch (NoSuchMethodException ignored) {
                mNozzleColorRgb = null;
            }

            mVecX = vectorClass.getMethod("x");
            mVecY = vectorClass.getMethod("y");
            mVecZ = vectorClass.getMethod("z");

            apiAvailable = true;

            Predicate<Object> renderer = FlyMeExhaustApiBridge::onSubmitExhaust;
            try {
                Object handle = registerMethod.invoke(null, renderer);
                if (handle instanceof AutoCloseable closeable) {
                    registrationHandle = closeable;
                }
                registered = true;
                LOGGER.info("[mcoo_light_iris_addon] 已注册 FlyMeApi 引擎喷口渲染接管（支持 JET / AFTERBURNING_JET 区分）");
            } catch (java.lang.reflect.InvocationTargetException ite) {
                Throwable cause = ite.getCause();
                LOGGER.warn("[mcoo_light_iris_addon] FlyMeApi.registerExhaustRenderer 已被其他模组占用，退回只读查询模式：{}",
                        cause != null ? cause.getMessage() : ite.getMessage());
            }
        } catch (ClassNotFoundException | NoSuchMethodException ignored) {
            apiAvailable = false;
            LOGGER.info("[mcoo_light_iris_addon] 当前 flymetothemcoo 未提供 EngineStatus API，使用模型喷口兼容探测");
        } catch (Throwable throwable) {
            apiAvailable = false;
            LOGGER.warn("[mcoo_light_iris_addon] 初始化 FlyMeApi 喷口桥接失败（已降级）", throwable);
        }
    }

    public static boolean isApiAvailable() {
        return apiAvailable;
    }

    public static boolean isRegistered() {
        return registered;
    }

    /** 兜底只读查询（当其他模组占用 registerExhaustRenderer 时，仍可从 FlyMeApi 读取准确喷口类型与坐标）。 */
    public static StatusSnapshot queryByInstanceId(String instanceId) {
        if (!apiAvailable || mEngineStatusById == null || instanceId == null || instanceId.isBlank()) {
            return null;
        }
        try {
            Object raw = mEngineStatusById.invoke(null, instanceId);
            if (raw instanceof Optional<?> opt && opt.isPresent()) {
                return parseStatus(opt.get());
            }
        } catch (Throwable throwable) {
            logOnce(throwable);
        }
        return null;
    }

    private static boolean onSubmitExhaust(Object rawStatus) {
        if (rawStatus == null || !IrisCompat.shadersActive() || !IrisAddonConfig.flymeEnabled()) {
            return false;
        }
        if (IrisCompat.shadowPass()) {
            // 阴影 Pass 不画火焰，同时抑制模型内置替代尾焰面以免污染阴影图
            return IrisAddonConfig.flymeJetFlameEnabled();
        }
        if (!IrisStageHooks.isInWorldRender()) {
            // 机库 3D PiP 预览等 GUI 内渲染保持原样
            return false;
        }
        try {
            StatusSnapshot snapshot = parseStatus(rawStatus);
            if (snapshot == null || snapshot.nozzles().isEmpty()) {
                return false;
            }
            if (!FlyMeLightBridge.acceptApiEngineStatus(snapshot)) return false;
            return (snapshot.hasAfterburningNozzle() || snapshot.hasSpaceshipNozzle())
                    && IrisAddonConfig.flymeJetFlameEnabled()
                    && IrisJetFlameCollector.stageReady();
        } catch (Throwable throwable) {
            logOnce(throwable);
            return false;
        }
    }

    private static StatusSnapshot parseStatus(Object rawStatus) throws Throwable {
        if (rawStatus == null) {
            return null;
        }
        String instanceId = (String) mStatusInstanceId.invoke(rawStatus);
        String definitionId = (String) mStatusDefinitionId.invoke(rawStatus);
        float enginePower = ((Number) mStatusEnginePower.invoke(rawStatus)).floatValue();
        float engineTarget = ((Number) mStatusEngineTarget.invoke(rawStatus)).floatValue();
        boolean boostActive = Boolean.TRUE.equals(mStatusBoostActive.invoke(rawStatus));
        Object rawNozzles = mStatusNozzles.invoke(rawStatus);
        if (!(rawNozzles instanceof List<?> list) || list.isEmpty()) {
            return new StatusSnapshot(instanceId, definitionId, enginePower, engineTarget,
                    boostActive, List.of(), false, false);
        }
        List<NozzleSnapshot> out = new ArrayList<>(list.size());
        boolean anyAfterburning = false;
        boolean anySpaceship = false;
        for (Object item : list) {
            if (item == null) {
                continue;
            }
            String id = (String) mNozzleId.invoke(item);
            boolean supportsAb = Boolean.TRUE.equals(mNozzleSupportsAfterburner.invoke(item));
            Object rawType = mNozzleType != null ? mNozzleType.invoke(item) : null;
            NozzleType type = NozzleType.parse(rawType, supportsAb);
            Object wPos = mNozzleWorldPosition.invoke(item);
            Object dir = mNozzleDirection.invoke(item);
            Object right = mNozzleRight.invoke(item);
            Object up = mNozzleUp.invoke(item);
            if (wPos == null || dir == null || right == null || up == null) {
                continue;
            }
            double wx = ((Number) mVecX.invoke(wPos)).doubleValue();
            double wy = ((Number) mVecY.invoke(wPos)).doubleValue();
            double wz = ((Number) mVecZ.invoke(wPos)).doubleValue();
            float dx = (float) ((Number) mVecX.invoke(dir)).doubleValue();
            float dy = (float) ((Number) mVecY.invoke(dir)).doubleValue();
            float dz = (float) ((Number) mVecZ.invoke(dir)).doubleValue();
            float rxv = (float) ((Number) mVecX.invoke(right)).doubleValue();
            float ryv = (float) ((Number) mVecY.invoke(right)).doubleValue();
            float rzv = (float) ((Number) mVecZ.invoke(right)).doubleValue();
            float uxv = (float) ((Number) mVecX.invoke(up)).doubleValue();
            float uyv = (float) ((Number) mVecY.invoke(up)).doubleValue();
            float uzv = (float) ((Number) mVecZ.invoke(up)).doubleValue();
            float radiusX = ((Number) mNozzleRadiusX.invoke(item)).floatValue();
            float radiusY = ((Number) mNozzleRadiusY.invoke(item)).floatValue();
            boolean abActive = Boolean.TRUE.equals(mNozzleAfterburnerActive.invoke(item));
            float abIntensity = ((Number) mNozzleAfterburnerIntensity.invoke(item)).floatValue();
            int colorRgb = mNozzleColorRgb != null
                    ? ((Number) mNozzleColorRgb.invoke(item)).intValue() & 0xFFFFFF
                    : 0xFFFFFF;
            if (!Double.isFinite(wx) || !Double.isFinite(wy) || !Double.isFinite(wz)
                    || !Float.isFinite(dx) || !Float.isFinite(dy) || !Float.isFinite(dz)
                    || !(radiusX > 0.01F) || !(radiusY > 0.01F)) {
                continue;
            }
            if (supportsAb || type == NozzleType.AFTERBURNING_JET) {
                anyAfterburning = true;
            }
            if (type == NozzleType.SPACESHIP) {
                anySpaceship = true;
            }
            out.add(new NozzleSnapshot(
                    id != null ? id : "",
                    type,
                    supportsAb,
                    wx, wy, wz,
                    dx, dy, dz,
                    rxv, ryv, rzv,
                    uxv, uyv, uzv,
                    radiusX, radiusY,
                    abActive, abIntensity,
                    colorRgb));
        }
        return new StatusSnapshot(instanceId, definitionId, enginePower, engineTarget,
                boostActive, out, anyAfterburning, anySpaceship);
    }

    private static void logOnce(Throwable throwable) {
        if (!errorLogged) {
            errorLogged = true;
            LOGGER.warn("[mcoo_light_iris_addon] FlyMeApi EngineStatus 解析异常（后续不再刷屏）", throwable);
        }
    }
}
