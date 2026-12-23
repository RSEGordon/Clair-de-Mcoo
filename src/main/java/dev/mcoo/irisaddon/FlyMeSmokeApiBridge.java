package dev.mcoo.irisaddon;

import java.lang.reflect.Method;
import java.util.List;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 与 {@code flymetothemcoo >= 26.76} 官方飞行表演拉烟 API（{@code dev.flymetothemcoo.api.SmokeTrailSnapshot}
 * 与 {@code FlyMeApi#registerSmokeRenderer}）的零强依赖桥接层。
 *
 * <p>当 Iris 光影开启且「翼尖涡流 / 尾迹云」开关启用时接管渲染，将飞机拉烟以真 3D 光线步进体积烟团绘制
 * 并保留外观面板中自定义的 RGB 颜色；未开光影或关闭开关时返回 {@code false}，100% 交回原生渲染。</p>
 */
public final class FlyMeSmokeApiBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger("Clair de Mcoo");

    private static boolean initialized;
    private static boolean apiAvailable;
    private static boolean registered;
    private static boolean errorLogged;
    private static boolean loggedFirstSmoke;
    private static AutoCloseable registrationHandle;

    private static Method mInstanceId;
    private static Method mSmokeActive;
    private static Method mSmokeRgb;
    private static Method mSpeedMps;
    private static Method mEmitters;

    private static Method mEmitterWorldX;
    private static Method mEmitterWorldY;
    private static Method mEmitterWorldZ;
    private static Method mEmitterLocalX;
    private static Method mEmitterLocalY;
    private static Method mEmitterLocalZ;

    private FlyMeSmokeApiBridge() {
    }

    public static synchronized void registerIfAvailable() {
        if (initialized) {
            return;
        }
        initialized = true;
        try {
            Class<?> apiClass = Class.forName("dev.flymetothemcoo.api.FlyMeApi");
            Class<?> snapshotClass = Class.forName("dev.flymetothemcoo.api.SmokeTrailSnapshot");
            Class<?> emitterClass = Class.forName("dev.flymetothemcoo.api.SmokeTrailSnapshot$Emitter");

            Method registerMethod = apiClass.getMethod("registerSmokeRenderer", Predicate.class);
            mInstanceId = snapshotClass.getMethod("instanceId");
            mSmokeActive = snapshotClass.getMethod("smokeActive");
            mSmokeRgb = snapshotClass.getMethod("smokeRgb");
            mSpeedMps = snapshotClass.getMethod("speedMps");
            mEmitters = snapshotClass.getMethod("emitters");

            mEmitterWorldX = emitterClass.getMethod("worldX");
            mEmitterWorldY = emitterClass.getMethod("worldY");
            mEmitterWorldZ = emitterClass.getMethod("worldZ");
            mEmitterLocalX = emitterClass.getMethod("localX");
            mEmitterLocalY = emitterClass.getMethod("localY");
            mEmitterLocalZ = emitterClass.getMethod("localZ");

            apiAvailable = true;
            Predicate<Object> renderer = FlyMeSmokeApiBridge::onSubmitSmoke;
            try {
                Object handle = registerMethod.invoke(null, renderer);
                if (handle instanceof AutoCloseable closeable) {
                    registrationHandle = closeable;
                }
                registered = true;
                LOGGER.info("[clair_de_mcoo] 已注册 FlyMeApi 飞机表演拉烟渲染接管（真 3D 彩色体积烟迹）");
            } catch (java.lang.reflect.InvocationTargetException ite) {
                Throwable cause = ite.getCause();
                LOGGER.warn("[clair_de_mcoo] FlyMeApi.registerSmokeRenderer 已被其他模组占用：{}",
                        cause != null ? cause.getMessage() : ite.getMessage());
            }
        } catch (ClassNotFoundException | NoSuchMethodException ignored) {
            apiAvailable = false;
        } catch (Throwable throwable) {
            apiAvailable = false;
            LOGGER.warn("[clair_de_mcoo] 初始化 FlyMeApi 拉烟桥接失败（已降级）", throwable);
        }
    }

    public static boolean isApiAvailable() {
        return apiAvailable;
    }

    public static boolean isRegistered() {
        return registered;
    }

    private static boolean onSubmitSmoke(Object rawSnapshot) {
        if (rawSnapshot == null
                || !IrisCompat.shadersActive()
                || !IrisAddonConfig.flymeEnabled()
                || !IrisAddonConfig.flymeTrailEnabled()
                || !IrisWingtipTrailCollector.stageReady()) {
            return false;
        }
        try {
            String instanceId = String.valueOf(mInstanceId.invoke(rawSnapshot));
            boolean smokeActive = Boolean.TRUE.equals(mSmokeActive.invoke(rawSnapshot));
            int smokeRgb = ((Number) mSmokeRgb.invoke(rawSnapshot)).intValue() & 0xFFFFFF;
            float speedMps = ((Number) mSpeedMps.invoke(rawSnapshot)).floatValue();
            Object rawEmitters = mEmitters.invoke(rawSnapshot);
            if (!(rawEmitters instanceof List<?> emitters) || emitters.isEmpty()) {
                return false;
            }

            // Use a dedicated key space (bit 30 set) so performance smoke never collides with wingtip contrails.
            int smokeKey = 0x4000_0000 | (instanceId.hashCode() & 0x3FFF_FFFF);
            if (!smokeActive) {
                for (int i = 0; i < emitters.size(); i++) {
                    IrisWingtipTrailCollector.breakTrail(smokeKey, i);
                }
                return true;
            }

            double nowSec = IrisWingtipTrailCollector.nowSeconds();
            float wingSpan = measureEmitterSpan(emitters);
            float lifetimeSec = Math.max(8.0F, Math.min(24.0F, 14.0F * IrisAddonConfig.flymeTrailLength()));
            float speedClamped = Math.max(6.0F, speedMps);

            for (int i = 0; i < emitters.size(); i++) {
                Object em = emitters.get(i);
                if (em == null) {
                    continue;
                }
                double wx = ((Number) mEmitterWorldX.invoke(em)).doubleValue();
                double wy = ((Number) mEmitterWorldY.invoke(em)).doubleValue();
                double wz = ((Number) mEmitterWorldZ.invoke(em)).doubleValue();
                IrisWingtipTrailCollector.recordSmokePoint(
                        smokeKey, i, wx, wy, wz, speedClamped,
                        1.15F, 0.52F, wingSpan, lifetimeSec, smokeRgb, nowSec);
            }
            if (!loggedFirstSmoke) {
                loggedFirstSmoke = true;
                LOGGER.info("[clair_de_mcoo] 已接管飞机表演拉烟：instance={} emitters={} rgb=#{} speed={}m/s",
                        instanceId, emitters.size(), String.format("%06X", smokeRgb),
                        String.format(java.util.Locale.ROOT, "%.1f", speedMps));
            }
            return true;
        } catch (Throwable throwable) {
            if (!errorLogged) {
                errorLogged = true;
                LOGGER.warn("[clair_de_mcoo] FlyMeApi SmokeTrailSnapshot 解析异常（后续不再刷屏）", throwable);
            }
            return false;
        }
    }

    private static float measureEmitterSpan(List<?> emitters) throws Exception {
        if (emitters.size() < 2) {
            return 6.0F;
        }
        float minX = Float.POSITIVE_INFINITY;
        float maxX = Float.NEGATIVE_INFINITY;
        for (Object em : emitters) {
            if (em == null) {
                continue;
            }
            float lx = ((Number) mEmitterLocalX.invoke(em)).floatValue();
            if (lx < minX) {
                minX = lx;
            }
            if (lx > maxX) {
                maxX = lx;
            }
        }
        float span = maxX - minX;
        return Float.isFinite(span) && span > 1.5F ? span : 6.0F;
    }
}
