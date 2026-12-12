package dev.mcoo.irisaddon.mixin.iris;

import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.irisshaders.iris.pipeline.CompositeRenderer;
import net.irisshaders.iris.pipeline.FinalPassRenderer;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.RenderTargets;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 只打开本模组真正需要的 Iris 私有字段（Iris 1.11.2 / MC 26.2，名字来自 {@code javap -p}）。
 *
 * <p>{@code IrisRenderingPipeline} 没有 {@code getRenderTargets()}，只有构造器注入的
 * {@code private final RenderTargets renderTargets}；{@code compositeRenderer} 与
 * {@code finalPassRenderer} 同样全是 private final。这里只读，不做任何状态修改。</p>
 */
@Mixin(IrisRenderingPipeline.class)
public interface IrisRenderingPipelineAccessor {
    @Accessor("renderTargets")
    RenderTargets mcooIris$renderTargets();

    @Accessor("compositeRenderer")
    CompositeRenderer mcooIris$compositeRenderer();

    @Accessor("finalPassRenderer")
    FinalPassRenderer mcooIris$finalPassRenderer();

    @Accessor("defaultFB")
    GlFramebuffer mcooIris$defaultFB();

    @Accessor("defaultFBAlt")
    GlFramebuffer mcooIris$defaultFBAlt();
}
