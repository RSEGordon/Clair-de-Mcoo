package dev.mcoo.irisaddon.mixin.iris;

import dev.mcoo.irisaddon.BlockDisplayPerfCache;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.BlockModelResolver;
import net.minecraft.client.renderer.block.model.BlockDisplayContext;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 为 {@code DisplayRenderer.BLOCK_DISPLAY_CONTEXT} 的静态单变体方块复用已构建的只读
 * {@link BlockModelRenderState} 模板（含 Sodium FRAPI Mesh），避免机场 3,000+ 灯具每帧
 * 重复重建 6,000+ 次 {@code MutableMeshImpl}。
 */
@Mixin(BlockModelResolver.class)
public abstract class BlockModelResolverMixin {
    @Inject(method = "update", at = @At("HEAD"), cancellable = true, require = 0)
    private void mcooIris$useCachedBlockDisplayModel(BlockModelRenderState renderState,
                                                     BlockState blockState,
                                                     BlockDisplayContext context,
                                                     CallbackInfo ci) {
        if (BlockDisplayPerfCache.tryApplyCachedModel(
                (BlockModelResolver) (Object) this, renderState, blockState, context)) {
            ci.cancel();
        }
    }
}
