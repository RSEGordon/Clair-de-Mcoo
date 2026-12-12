package dev.mcoo.irisaddon.mixin.flyme;

import dev.flymetothemcoo.adapter262.client.render.GlowRenderTypes;
import dev.mcoo.irisaddon.IrisCompat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 挂钩 {@code flymetothemcoo} 的 {@code GlowRenderTypes}。
 *
 * <p>{@code register()} 只把自建 {@code ADDITIVE_GLOW} 管线登记到 MC 的
 * {@code RenderPipelines}，没有调用 Iris 的 {@code assignPipeline}，因此开光影后日志会持续出现
 * {@code Missing program flymetothemcoo:pipeline/additive_glow in override list}。
 * 这里在 {@code register()} 的 {@code TAIL} 把它登记到 shaderpack 已有的 {@code BEACON_BEAM}
 * 程序上 —— <b>官方 jar 一字未改</b>也能消除报错。</p>
 *
 * <p>整个类只在 {@link FlyMeIrisMixinPlugin} 放行时才会被加载。</p>
 */
@Mixin(value = GlowRenderTypes.class, remap = false)
public abstract class GlowRenderTypesIrisMixin {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcoo_light_iris_addon");

    @Inject(method = "register", at = @At("TAIL"), require = 0)
    private static void mcooIris$assignPipeline(CallbackInfo callbackInfo) {
        try {
            IrisCompat.assignPipeline(GlowRenderTypes.ADDITIVE_GLOW, "BEACON_BEAM");
        } catch (Throwable throwable) {
            LOGGER.warn("[mcoo-flyme-mixin] 接管 flymetothemcoo ADDITIVE_GLOW 管线失败", throwable);
        }
    }
}
