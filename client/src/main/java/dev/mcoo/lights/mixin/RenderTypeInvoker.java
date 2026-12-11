package dev.mcoo.lights.mixin;

import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * {@code RenderType.create} 在 26.2 是包私有；静态 invoker 打开。
 */
@Mixin(RenderType.class)
public interface RenderTypeInvoker {
    @Invoker("create")
    static RenderType mcoo$create(String name, RenderSetup setup) {
        throw new AssertionError();
    }
}
