package dev.mcoo.irisaddon;

import java.lang.reflect.Method;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Iris API v0 兼容层（**反射，不硬依赖 Iris**）。
 *
 * <p>本模组有两类 Iris 依赖：</p>
 * <ol>
 *   <li><b>编译期强类型</b>：{@code dev.mcoo.irisaddon.mixin.iris} 包里的阶段 Mixin / Accessor
 *       直接引用 {@code net.irisshaders.iris.*}。这些类只会在 {@code iris.mixins.json} 被
 *       {@code IrisOnlyMixinPlugin} 放行后加载，所以运行期没装 Iris 也不会
 *       {@code NoClassDefFoundError}。</li>
 *   <li><b>运行期判据</b>：本类用反射回答“光影是否开启 / 是否阴影 pass / 把自建管线登记给 Iris”。
 *       反射的意义是：本类会被 {@code mcoo_light_iris_addon.mcoo_lights.mixins.json} 的
 *       {@code SearchlightConeIrisMixin} 调用，而那个配置只要求 {@code iris + mcoo_lights}，
 *       不需要在编译期把 Iris 的强类型带进官方模组的注入路径。</li>
 * </ol>
 *
 * <p><b>Round 1 的关键修复</b>：官方原版 {@code mcoo-lights-client-26.12.22} 在
 * {@code SearchlightCone#registerPipeline()} 里只登记了自建管线，没有调用 Iris 的
 * {@code assignPipeline}，于是开光影后日志会持续出现
 * {@code Missing program mcoo_lights:pipeline/searchlight_beam in override list}。
 * 本模组在 {@code registerPipeline} 的 TAIL 用 {@link #assignPipeline} 把同一根管线
 * 登记到 shaderpack 已有的 {@code BEACON_BEAM} 程序上 —— <b>官方 jar 一字未改</b>也能消除报错。</p>
 */
public final class IrisCompat {
    private static final Logger LOGGER = LoggerFactory.getLogger(McooLightIrisAddon.MOD_ID);

    private static final boolean DIRECT_API;
    private static final Object API;
    private static final Method SHADER_PACK_IN_USE;
    private static final Method RENDERING_SHADOW_PASS;
    private static final Method ASSIGN_PIPELINE;
    private static final Class<?> IRIS_PROGRAM_CLASS;

    private static boolean assignFailureLogged;
    private static boolean assignLogged;

    /** 仅当 IrisApi 类存在时才加载的零反射快速通路，避免每帧数千次 Method.invoke 开销。 */
    private static final class Direct {
        private static final net.irisshaders.iris.api.v0.IrisApi INSTANCE =
                net.irisshaders.iris.api.v0.IrisApi.getInstance();

        static boolean shadersActive() {
            return INSTANCE != null && INSTANCE.isShaderPackInUse();
        }

        static boolean shadowPass() {
            return INSTANCE != null && INSTANCE.isRenderingShadowPass();
        }
    }

    static {
        boolean direct = false;
        Object api = null;
        Method inUse = null;
        Method shadow = null;
        Method assign = null;
        Class<?> programClass = null;
        try {
            Class<?> apiClass = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            api = apiClass.getMethod("getInstance").invoke(null);
            inUse = apiClass.getMethod("isShaderPackInUse");
            shadow = apiClass.getMethod("isRenderingShadowPass");
            try {
                // 触发 Direct 类初始化，成功则走零反射直调；若类加载器隔离则无缝回退反射。
                Direct.shadersActive();
                direct = true;
            } catch (Throwable ignored) {
                direct = false;
            }
        } catch (Throwable throwable) {
            api = null;
            inUse = null;
            shadow = null;
        }
        try {
            Class<?> apiClass = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            Class<?> renderPipelineClass = Class.forName("com.mojang.blaze3d.pipeline.RenderPipeline");
            programClass = Class.forName("net.irisshaders.iris.api.v0.IrisProgram");
            assign = apiClass.getMethod("assignPipeline", renderPipelineClass, programClass);
        } catch (Throwable throwable) {
            assign = null;
            programClass = null;
        }
        DIRECT_API = direct;
        API = api;
        SHADER_PACK_IN_USE = inUse;
        RENDERING_SHADOW_PASS = shadow;
        ASSIGN_PIPELINE = assign;
        IRIS_PROGRAM_CLASS = programClass;
    }

    private IrisCompat() {
    }

    /** 是否装了可用的 Iris API。 */
    public static boolean available() {
        return DIRECT_API || (API != null && SHADER_PACK_IN_USE != null);
    }

    /** Iris 当前是否正在使用 shaderpack（= 光影已开启）。没装 Iris / 没开光影都返回 false。 */
    public static boolean shadersActive() {
        if (DIRECT_API) {
            return Direct.shadersActive();
        }
        if (API == null || SHADER_PACK_IN_USE == null) {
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
        if (DIRECT_API) {
            return Direct.shadowPass();
        }
        if (API == null || RENDERING_SHADOW_PASS == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(RENDERING_SHADOW_PASS.invoke(API));
        } catch (Throwable throwable) {
            return false;
        }
    }

    /**
     * 用官方 API 把自建管线登记到 shaderpack 的某个原版程序上。
     *
     * <p>只在 {@code IrisApi} 与 {@code IrisProgram} 都存在时执行；失败不回退、不抛异常，
     * 最多打一条 warning。Iris 缺席时立即返回 false。</p>
     *
     * @param renderPipeline 已登记到 MC {@code RenderPipelines} 的自建管线
     * @param programName    {@code IrisProgram} 枚举名，例如 {@code BEACON_BEAM}
     */
    public static boolean assignPipeline(Object renderPipeline, String programName) {
        if (API == null || ASSIGN_PIPELINE == null || IRIS_PROGRAM_CLASS == null || renderPipeline == null) {
            return false;
        }
        try {
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object program = Enum.valueOf((Class<? extends Enum>) IRIS_PROGRAM_CLASS, programName);
            ASSIGN_PIPELINE.invoke(API, renderPipeline, program);
            if (!assignLogged) {
                assignLogged = true;
                LOGGER.info("Iris 已接管官方自建管线（{}），不再产生 Missing program 日志", programName);
            }
            return true;
        } catch (Throwable throwable) {
            if (!assignFailureLogged) {
                assignFailureLogged = true;
                LOGGER.warn("Iris 接管官方自建管线失败（{}），将保留 Iris 的 override 日志", programName, throwable);
            }
            return false;
        }
    }
}
