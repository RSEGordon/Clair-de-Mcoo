package dev.mcoo.lights.mixin.iris;

import dev.mcoo.lights.client.iris.IrisStageHooks;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 把 Iris 的渲染阶段统一路由到 {@link IrisStageHooks}。
 *
 * <p><b>不在 Mixin 里写任何业务 / GL 逻辑。</b> 这里只负责在 Phase 0 已核实的
 * 字节码位置打点（Iris 1.11.2 / MC 26.2）：</p>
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
 * 也不能把玩家客户端打崩。Iris 缺席时整个配置由 {@link IrisMixinPlugin} 拒绝。</p>
 */
@Mixin(IrisRenderingPipeline.class)
public abstract class IrisRenderingPipelineMixin {
    @Inject(method = "beginLevelRendering", at = @At("RETURN"), require = 0)
    private void mcoo$onBeginLevelRendering(CallbackInfo callbackInfo) {
        IrisStageHooks.onBeginLevelRendering((IrisRenderingPipeline) (Object) this);
    }

    @Inject(method = "beginHand", at = @At("HEAD"), require = 0)
    private void mcoo$onBeginHand(CallbackInfo callbackInfo) {
        IrisStageHooks.onBeginHand((IrisRenderingPipeline) (Object) this);
    }

    @Inject(method = "beginTranslucents", at = @At("HEAD"), require = 0)
    private void mcoo$onBeginTranslucents(CallbackInfo callbackInfo) {
        IrisStageHooks.onBeginTranslucents((IrisRenderingPipeline) (Object) this);
    }

    /**
     * 半透明几何即将开始、deferred 已经跑完。Phase 1 的 3D 探针不再写
     * {@code colortex0}（会被 Iteration T/RP 的 composite 天空/云/路径追踪覆盖），
     * 这个钩子只保留为空日志点，Phase 2/3 仍可挂接。
     */
    @Inject(method = "beginTranslucents", at = @At("RETURN"), require = 0)
    private void mcoo$onAfterDeferredBeforeTranslucents(CallbackInfo callbackInfo) {
        IrisStageHooks.onAfterDeferredBeforeTranslucents((IrisRenderingPipeline) (Object) this);
    }

    /**
     * 色调映射（final pass）<b>之后</b>：此时最终世界画面已经由
     * {@code FinalPassRenderer.renderFinalPass()} 写进
     * {@code Minecraft#gameRenderer.mainRenderTarget().getColorTexture()}，
     * 而 HUD/GUI 还没开始绘制。3D 深度探针与屏幕空间叠加探针都在这里画，
     * 前者用 fragment shader 采样 Iris {@code depthtex1} 做遮挡。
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
    private void mcoo$onAfterFinalPass(CallbackInfo callbackInfo) {
        IrisStageHooks.onAfterFinalPass((IrisRenderingPipeline) (Object) this);
    }

    @Inject(method = "finalizeLevelRendering", at = @At("RETURN"), require = 0)
    private void mcoo$onFinalizeLevelRendering(CallbackInfo callbackInfo) {
        IrisStageHooks.onFinalizeLevelRendering((IrisRenderingPipeline) (Object) this);
    }

    @Inject(method = "finalizeGameRendering", at = @At("HEAD"), require = 0)
    private void mcoo$onFinalizeGameRendering(CallbackInfo callbackInfo) {
        IrisStageHooks.onFinalizeGameRendering((IrisRenderingPipeline) (Object) this);
    }

    @Inject(method = "destroy", at = @At("HEAD"), require = 0)
    private void mcoo$onDestroy(CallbackInfo callbackInfo) {
        IrisStageHooks.onPipelineDestroy((IrisRenderingPipeline) (Object) this);
    }
}
