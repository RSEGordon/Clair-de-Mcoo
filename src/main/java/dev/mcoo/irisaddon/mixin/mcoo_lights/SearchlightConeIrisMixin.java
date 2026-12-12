package dev.mcoo.irisaddon.mixin.mcoo_lights;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.mcoo.irisaddon.IrisAddonConfig;
import dev.mcoo.irisaddon.IrisCompat;
import dev.mcoo.irisaddon.VolumetricBeamCollector;
import dev.mcoo.lights.client.BeamConfigStore;
import dev.mcoo.lights.client.RenderSettings;
import dev.mcoo.lights.client.SearchlightCone;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.state.BlockDisplayEntityRenderState;
import net.minecraft.client.renderer.entity.state.DisplayEntityRenderState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 挂钩<b>官方原版未改动</b>的 {@code dev.mcoo.lights.client.SearchlightCone}
 * （{@code mcoo-lights-client-26.12.22+mc26.2.jar}）。
 *
 * <h2>1. 修掉 Iris 的 Missing program 报错</h2>
 * <p>官方 26.12.22 的 {@code registerPipeline()} 只把自建管线登记到 MC 的
 * {@code RenderPipelines}，没有调用 Iris 的 {@code assignPipeline}，因此开光影后日志会持续出现
 * {@code Missing program mcoo_lights:pipeline/searchlight_beam in override list}。
 * 这里在 {@code registerPipeline} 的 {@code TAIL} 读出官方注册的 {@code pipeline}
 * （private static 字段，用 {@link Shadow} 直读），再用
 * {@link IrisCompat#assignPipeline(Object, String)} 登记到 shaderpack 的 {@code BEACON_BEAM}
 * 程序上。<b>官方 jar 一字未改也能修掉。</b></p>
 *
 * <h2>2. 光影下接管光束提交</h2>
 * <p>官方 {@code submit} 在光影下会用 {@code entityTranslucentEmissive} 回退（shaderpack
 * 不认识、边缘发糊、交叉发暗）。这里在 {@code HEAD} 拦截：</p>
 * <ul>
 *   <li>{@code !shadersActive()} → 什么都不做，<b>100% 放行原版</b>（无光影基线）；</li>
 *   <li>{@code shadowPass()} → cancel，跳过阴影 pass；</li>
 *   <li>光影下且本模组开关打开、阶段钩子就绪 → 读取 {@code BeamCarrier#mcoo$beamState()}
 *       与 {@code SearchlightCone#configFor(beam.pos())}，登记 {@code VolumetricBeam} 后 cancel；</li>
 *   <li>光影下但本模组光束关闭 / 阶段钩子未就绪 → cancel（宁可不画，也不回退到
 *       shaderpack 不认识的自定义 RenderType）。</li>
 * </ul>
 *
 * <p>字段/方法名统一 {@code mcooIris$} 前缀，绝不用官方模组的 {@code mcoo$} 命名；
 * 整个类只在 {@link McooLightsIrisMixinPlugin} 放行时才会被加载。</p>
 */
@Mixin(value = SearchlightCone.class, remap = false)
public abstract class SearchlightConeIrisMixin {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcoo_light_iris_addon");

    /** 官方 {@code SearchlightCone.pipeline}（private static，26.12.22 字节码已核实）。 */
    @Shadow
    private static RenderPipeline pipeline;

    private static boolean mcooIris$handoffAnnounced;

    /**
     * 官方注册自建管线之后，立刻把它接管到 Iris 的 {@code BEACON_BEAM} 程序上，
     * 消除 {@code Missing program mcoo_lights:pipeline/searchlight_beam}。
     */
    @Inject(method = "registerPipeline", at = @At("TAIL"), require = 0)
    private static void mcooIris$assignPipeline(CallbackInfo callbackInfo) {
        try {
            RenderPipeline registered = pipeline;
            if (registered != null) {
                IrisCompat.assignPipeline(registered, "BEACON_BEAM");
            }
        } catch (Throwable throwable) {
            LOGGER.warn("接管官方自建管线失败（不影响无光影路径）", throwable);
        }
    }

    /**
     * 光影开启时截获官方光束提交，改为登记本模组的通用体积光锥。
     */
    @Inject(method = "submit", at = @At("HEAD"), cancellable = true, require = 0)
    private static void mcooIris$onSubmit(DisplayEntityRenderState state, PoseStack poseStack,
                                          SubmitNodeCollector collector, CallbackInfo callbackInfo) {
        // No Iris shaderpack: never intervene. Vanilla/official path is byte-for-byte unchanged.
        if (!IrisCompat.shadersActive()) {
            return;
        }
        // Shadow pass: the beam must never be submitted there (huge cone in the shadow map).
        if (IrisCompat.shadowPass()) {
            callbackInfo.cancel();
            return;
        }
        // Official L-panel "searchlight" switch off: let the official method take its own early return.
        if (!RenderSettings.isSearchlightEnabled()) {
            return;
        }
        if (!(state instanceof BlockDisplayEntityRenderState)) {
            return;
        }
        if (!(state instanceof SearchlightCone.BeamCarrier carrier)) {
            return;
        }
        try {
            SearchlightCone.BeamState beam = carrier.mcoo$beamState();
            if (beam == null || !beam.on()) {
                return;
            }
            if (!IrisAddonConfig.beamEnabled() || !VolumetricBeamCollector.stageReady()) {
                // Beam disabled (or stage hooks not live): draw nothing instead of falling back
                // to a RenderType the shaderpack does not know.
                callbackInfo.cancel();
                return;
            }
            BeamConfigStore.BeamConfig config = SearchlightCone.configFor(beam.pos());
            if (config == null) {
                callbackInfo.cancel();
                return;
            }
            VolumetricBeamCollector.addSearchlight(beam.pos(), state.x, state.y, state.z,
                    beam.origin(), beam.direction(), config.range(), config.angleDeg(),
                    config.brightness());
            if (!mcooIris$handoffAnnounced) {
                mcooIris$handoffAnnounced = true;
                LOGGER.info("探照灯光束：Iris 光影路径已接管官方 SearchlightCone#submit（2D 圆盘遮挡 + 锐边光锥），"
                        + "不再提交 entityTranslucentEmissive");
            }
        } catch (Throwable throwable) {
            LOGGER.error("探照灯光束登记 Iris 候选失败（本帧跳过该灯）", throwable);
        }
        callbackInfo.cancel();
    }
}
