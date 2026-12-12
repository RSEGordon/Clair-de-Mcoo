package dev.mcoo.irisaddon.mixin.iris;

import dev.mcoo.irisaddon.IrisStageHooks;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 把 Iris 的渲染阶段统一路由到 {@link IrisStageHooks}。
 *
 * <p><b>不在 Mixin 里写任何业务 / GL 逻辑。</b> 这里只负责在 Phase 0 已核实的字节码位置打点
 * （Iris 1.11.2 / MC 26.2）：</p>
 *
 * <pre>
 * beginLevelRendering()       → beginRenderer.renderAll(), isBeforeTranslucent = true
 * beginHand()                 → copyPreHandDepth()
 * beginTranslucents() HEAD    → copyPreTranslucentDepth() 之前
 * beginTranslucents() RETURN  → deferredRenderer.renderAll() 之后、半透明几何之前
 * finalizeLevelRendering()    → compositeRenderer.renderAll()、finalPassRenderer.renderFinalPass() 之后
 * destroy() HEAD              → 先释放模组自己的 GPU 资源
 * </pre>
 *
 * <p>所有注入都写 {@code require = 0}：Iris 版本不同导致方法不存在时，宁可探针不工作，
 * 也不能把玩家客户端打崩。Iris 缺席时整个配置由 {@link IrisOnlyMixinPlugin} 拒绝。</p>
 */
@Mixin(IrisRenderingPipeline.class)
public abstract class IrisRenderingPipelineMixin {
    @Inject(method = "beginLevelRendering", at = @At("RETURN"), require = 0)
    private void mcooIris$onBeginLevelRendering(CallbackInfo callbackInfo) {
        IrisStageHooks.onBeginLevelRendering((IrisRenderingPipeline) (Object) this);
    }

    @Inject(method = "beginHand", at = @At("HEAD"), require = 0)
    private void mcooIris$onBeginHand(CallbackInfo callbackInfo) {
        IrisStageHooks.onBeginHand((IrisRenderingPipeline) (Object) this);
    }

    @Inject(method = "beginTranslucents", at = @At("HEAD"), require = 0)
    private void mcooIris$onBeginTranslucents(CallbackInfo callbackInfo) {
        IrisStageHooks.onBeginTranslucents((IrisRenderingPipeline) (Object) this);
    }

    @Inject(method = "beginTranslucents", at = @At("RETURN"), require = 0)
    private void mcooIris$onAfterDeferredBeforeTranslucents(CallbackInfo callbackInfo) {
        IrisStageHooks.onAfterDeferredBeforeTranslucents((IrisRenderingPipeline) (Object) this);
    }

    /**
     * 色调映射（final pass）<b>之后</b>：最终世界画面已经由
     * {@code FinalPassRenderer.renderFinalPass()} 写进
     * {@code Minecraft#gameRenderer.mainRenderTarget().getColorTexture()}，HUD/GUI 还没开始绘制。
     */
    @Inject(
            method = "finalizeLevelRendering",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/irisshaders/iris/pipeline/FinalPassRenderer;renderFinalPass()V",
                    shift = At.Shift.AFTER
            ),
            require = 0
    )
    private void mcooIris$onAfterFinalPass(CallbackInfo callbackInfo) {
        IrisStageHooks.onAfterFinalPass((IrisRenderingPipeline) (Object) this);
    }

    @Inject(method = "finalizeLevelRendering", at = @At("RETURN"), require = 0)
    private void mcooIris$onFinalizeLevelRendering(CallbackInfo callbackInfo) {
        IrisStageHooks.onFinalizeLevelRendering((IrisRenderingPipeline) (Object) this);
    }

    @Inject(method = "finalizeGameRendering", at = @At("HEAD"), require = 0)
    private void mcooIris$onFinalizeGameRendering(CallbackInfo callbackInfo) {
        IrisStageHooks.onFinalizeGameRendering((IrisRenderingPipeline) (Object) this);
    }

    @Inject(method = "destroy", at = @At("HEAD"), require = 0)
    private void mcooIris$onDestroy(CallbackInfo callbackInfo) {
        IrisStageHooks.onPipelineDestroy((IrisRenderingPipeline) (Object) this);
    }
}
