package dev.mcoo.lights.client;

import java.lang.reflect.Method;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Iris 光影兼容（**反射** Iris API v0，不硬依赖 Iris）。
 *
 * <p>本模组的自建光束管线 {@code mcoo_lights:pipeline/searchlight_beam} 不在任何 shaderpack 的
 * program 映射表里：开光影后 Iris 在 shadow pass / 主 pass 里都找不到 program，日志报
 * “Missing program ... in override list”。Phase 1 起用官方
 * {@code IrisApi#assignPipeline(RenderPipeline, IrisProgram)} 在客户端 init 阶段把它
 * 登记到 shaderpack 已有的 {@code BEACON_BEAM} 程序上：这样 Iris 不再把它当成 missing，
 * 同时真正的光束在光影下仍走 {@code entity_translucent_emissive} 回退（不会用到这条映射）。</p>
 *
 * <p>Iris 没安装 / 没开光影时这里全部返回 false，走原来的自建管线。</p>
 */
public final class IrisCompat {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcoo_lights");

    private static final Object API;
    private static final Method SHADER_PACK_IN_USE;
    private static final Method RENDERING_SHADOW_PASS;
    private static final Method ASSIGN_PIPELINE;
    private static final Class<?> IRIS_PROGRAM_CLASS;

    private static boolean assignFailureLogged;

    static {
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
        } catch (Throwable throwable) {
            // 没装 Iris，或 API 版本不兼容：保持原行为（自建管线）。
            api = null;
            inUse = null;
            shadow = null;
        }
        try {
            // 1.11.2 / API revision 3：assignPipeline(RenderPipeline, IrisProgram)
            Class<?> apiClass = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            Class<?> renderPipelineClass = Class.forName("com.mojang.blaze3d.pipeline.RenderPipeline");
            programClass = Class.forName("net.irisshaders.iris.api.v0.IrisProgram");
            assign = apiClass.getMethod("assignPipeline", renderPipelineClass, programClass);
        } catch (Throwable throwable) {
            assign = null;
            programClass = null;
        }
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

    /**
     * 用官方 API 把自建管线登记到 shaderpack 的某个原版程序上，消掉
     * {@code Missing program mcoo_lights:pipeline/searchlight_beam in override list}。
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
            LOGGER.info("Iris 已接管自建管线（{}），不再产生 Missing program 日志", programName);
            return true;
        } catch (Throwable throwable) {
            if (!assignFailureLogged) {
                assignFailureLogged = true;
                LOGGER.warn("Iris 接管自建管线失败（{}），将保留 Iris 的 override 日志", programName, throwable);
            }
            return false;
        }
    }
}
