package dev.mcoo.lights.mixin.iris;

import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.irisshaders.iris.pipeline.CompositeRenderer;
import net.irisshaders.iris.pipeline.FinalPassRenderer;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.RenderTargets;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 只打开 Phase 1 真正需要的 Iris 私有字段。
 *
 * <p>字段名与类型来自 Phase 0 的 {@code javap -p} 结果（Iris 1.11.2 / MC 26.2）：
 * {@code IrisRenderingPipeline} 没有 {@code getRenderTargets()}，只有构造器里注入的
 * {@code private final RenderTargets renderTargets}；{@code compositeRenderer} 与
 * {@code finalPassRenderer} 也全是 private final。这里只做读取，不做任何状态修改。</p>
 */
@Mixin(IrisRenderingPipeline.class)
public interface IrisRenderingPipelineAccessor {
    @Accessor("renderTargets")
    RenderTargets mcoo$renderTargets();

    @Accessor("compositeRenderer")
    CompositeRenderer mcoo$compositeRenderer();

    @Accessor("finalPassRenderer")
    FinalPassRenderer mcoo$finalPassRenderer();

    @Accessor("defaultFB")
    GlFramebuffer mcoo$defaultFB();

    @Accessor("defaultFBAlt")
    GlFramebuffer mcoo$defaultFBAlt();
}
