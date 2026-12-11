package dev.mcoo.lights.client;

import java.lang.reflect.Method;

/**
 * Iris 光影兼容（**反射** Iris API v0，不硬依赖 Iris）。
 *
 * <p>本模组的自建光束管线 {@code mcoo_lights:pipeline/searchlight_beam} 不在任何 shaderpack 的
 * program 映射表里：开光影后 Iris 在 shadow pass / 主 pass 里都找不到 program，日志报
 * “Missing program ... in override list”，画面表现为光束不画或画成怪异的半透明块。
 * 所以只要 Iris 正在使用 shaderpack，就改用 shaderpack 认识的原版
 * {@code entity_translucent_emissive} 管线（自发光、不吃光照），并跳过阴影 pass。</p>
 *
 * <p>Iris 没安装 / 没开光影时这里全部返回 false，走原来的自建管线。</p>
 */
public final class IrisCompat {
    private static final Object API;
    private static final Method SHADER_PACK_IN_USE;
    private static final Method RENDERING_SHADOW_PASS;

    static {
        Object api = null;
        Method inUse = null;
        Method shadow = null;
        try {
            Class<?> apiClass = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            api = apiClass.getMethod("getInstance").invoke(null);
            inUse = apiClass.getMethod("isShaderPackInUse");
            shadow = apiClass.getMethod("isRenderingShadowPass");
        } catch (Throwable throwable) {
            // 没装 Iris，或 API 版本不兼容：保持原行为（自建管线）。
            api = null;
            inUse = null;
            shadow = null;
        }
        API = api;
        SHADER_PACK_IN_USE = inUse;
        RENDERING_SHADOW_PASS = shadow;
    }

    private IrisCompat() {
    }

    /** 是否装了可用的 Iris API。 */
    public static boolean available() {
        return API != null && SHADER_PACK_IN_USE != null;
    }

    /** Iris 当前是否正在使用 shaderpack（= 光影已开启）。 */
    public static boolean shadersActive() {
        if (!available()) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(SHADER_PACK_IN_USE.invoke(API));
        } catch (Throwable throwable) {
            return false;
        }
    }

    /** 是否正在渲染 Iris 的阴影贴图（这个 pass 里不应提交光束）。 */
    public static boolean shadowPass() {
        if (API == null || RENDERING_SHADOW_PASS == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(RENDERING_SHADOW_PASS.invoke(API));
        } catch (Throwable throwable) {
            return false;
        }
    }
}
