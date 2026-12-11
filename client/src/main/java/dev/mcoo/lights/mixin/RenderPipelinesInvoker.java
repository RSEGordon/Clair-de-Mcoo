package dev.mcoo.lights.mixin;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import net.minecraft.client.renderer.RenderPipelines;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * {@code RenderPipelines.register} 是包私有的静态方法；自建管线必须在启动时登记进
 * {@code PIPELINES_BY_LOCATION}，否则 {@code ShaderManager} 不会为它编译 shader program，
 * 画的时候没有 program 可用（现象：提交了但什么都看不见）。
 */
@Mixin(RenderPipelines.class)
public interface RenderPipelinesInvoker {
    @Invoker("register")
    static RenderPipeline mcoo$register(RenderPipeline pipeline) {
        throw new AssertionError();
    }
}
