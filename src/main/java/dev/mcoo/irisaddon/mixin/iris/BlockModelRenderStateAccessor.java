package dev.mcoo.irisaddon.mixin.iris;

import java.util.List;

import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.special.SpecialModelRenderer;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 读写 {@link BlockModelRenderState} 内部字段，供 Bloom 采集与静态 BlockDisplay 模型模板缓存复用。
 */
@Mixin(BlockModelRenderState.class)
public interface BlockModelRenderStateAccessor {
    @Accessor("modelParts")
    List<BlockStateModelPart> mcooIris$modelParts();

    @Accessor("modelParts")
    void mcooIris$setModelParts(List<BlockStateModelPart> parts);

    @Accessor("transformation")
    Matrix4fc mcooIris$transformation();

    @Accessor("transformation")
    void mcooIris$setTransformation(Matrix4fc transformation);

    @Accessor("renderType")
    RenderType mcooIris$renderType();

    @Accessor("renderType")
    void mcooIris$setRenderType(RenderType renderType);

    @Accessor("specialRenderer")
    SpecialModelRenderer<?> mcooIris$specialRenderer();

    @Accessor("specialRenderer")
    void mcooIris$setSpecialRenderer(SpecialModelRenderer<?> renderer);

    @Accessor("specialRendererTransformation")
    Matrix4fc mcooIris$specialRendererTransformation();

    @Accessor("specialRendererTransformation")
    void mcooIris$setSpecialRendererTransformation(Matrix4fc transformation);

    @Accessor("tintLayers")
    IntList mcooIris$tintLayers();
}
