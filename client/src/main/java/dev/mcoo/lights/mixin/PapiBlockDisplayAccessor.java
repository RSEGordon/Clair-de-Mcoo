package dev.mcoo.lights.mixin;

import net.minecraft.world.entity.Display;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Reads the cached render state of another block display without invoking the
 * PAPI override itself (which would recurse while locating neighbouring heads).
 *
 * <p>规则代码取自 Mcoo Flight Simulator 26.4.0（MIT）。</p>
 */
@Mixin(Display.BlockDisplay.class)
public interface PapiBlockDisplayAccessor {
    @Accessor("blockRenderState")
    Display.BlockDisplay.BlockRenderState mcoo$getBlockRenderState();
}
