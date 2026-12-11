package dev.mcoo.lights.mixin;

import java.util.List;

import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 只读打开 {@link BlockModelRenderState} 的三个私有字段。
 *
 * <p>26.2 的 Block Display 提交路径是：
 * {@code DisplayRenderer#submit → BlockDisplayRenderer#submitInner →
 * BlockModelRenderState#submit(poseStack, collector, ...) → submitBlockModel}。
 * 真正的 {@link BlockStateModelPart}/{@code BakedQuad} 列表、模型自身变换
 * {@code transformation} 都在这个对象里，而且是 private。与其伪造一个
 * {@code SubmitNodeCollector} 再把几何转出来，不如只读取这三个字段：
 * 不改变原版提交路径，也不会把原对象的材质/Alpha/亮度改掉。</p>
 *
 * <p>这些字段已经在 26.2 的 {@code minecraft-merged} 字节码里用
 * {@code javap -p} 核实过（无混淆，字段名即源码名）。{@code @Accessor} 不生成
 * 任何写方法，因此不会影响原版渲染。</p>
 */
@Mixin(BlockModelRenderState.class)
public interface BlockModelRenderStateAccessor {
    @Accessor("modelParts")
    List<BlockStateModelPart> mcoo$modelParts();

    @Accessor("transformation")
    Matrix4fc mcoo$transformation();
}
