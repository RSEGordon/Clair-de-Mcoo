package dev.mcoo.irisaddon.mixin.iris;

import java.util.List;

import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 只读打开 {@link BlockModelRenderState} 的两个私有字段。
 *
 * <p>26.2 的 Block Display 提交路径是：
 * {@code DisplayRenderer#submit → BlockDisplayRenderer#submitInner →
 * BlockModelRenderState#submit(poseStack, collector, ...) → submitBlockModel}。
 * 真正的 {@link BlockStateModelPart}/{@code BakedQuad} 列表与模型自身变换
 * {@code transformation} 都在这个对象里，而且是 private。与其伪造一个
 * {@code SubmitNodeCollector} 再把几何转出来，不如只读取这两个字段：
 * 不改变原版提交路径，也不会把原对象的材质/Alpha/亮度改掉。</p>
 *
 * <p>方法名用 {@code mcooIris$} 前缀，避免与官方模组同目标类上的任何 accessor 冲突。</p>
 */
@Mixin(BlockModelRenderState.class)
public interface BlockModelRenderStateAccessor {
    @Accessor("modelParts")
    List<BlockStateModelPart> mcooIris$modelParts();

    @Accessor("transformation")
    Matrix4fc mcooIris$transformation();
}
