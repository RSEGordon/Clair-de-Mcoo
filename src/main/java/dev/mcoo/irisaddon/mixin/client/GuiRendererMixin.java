package dev.mcoo.irisaddon.mixin.client;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.mcoo.irisaddon.ui.VisionSurface;
import dev.mcoo.irisaddon.ui.VisionSoftEdges;
import dev.mcoo.irisaddon.ui.VisionTransform;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.ArrayList;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Capture just the marked HiOre layers, preserving vanilla clipping, text and blur ordering. */
@Mixin(GuiRenderer.class)
abstract class GuiRendererMixin {
    @Shadow @Final private List<?> draws;
    @Shadow private StagedVertexBuffer.Draw previousDraw;
    @Unique private int clair$start;
    @Unique private int clair$end;
    @Unique private VisionSurface.Layer clair$layer;
    @Unique private VisionTransform.Batch clair$batch;
    @Unique private final List<VisionSoftEdges.Range> clair$scrolls = new ArrayList<>();

    @Inject(method = "prepare", at = @At("HEAD"))
    private void clair$reset(CallbackInfo ci) {
        clair$start = clair$end = -1;
        clair$layer = null;
        clair$batch = null;
        clair$scrolls.clear();
    }

    // Leave the hot path for normal gameplay, text glyphs and other screens untouched.
    @ModifyArg(method = "addElementsToMeshes", index = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/state/gui/GuiRenderState;forEachElement(Ljava/util/function/Consumer;Lnet/minecraft/client/renderer/state/gui/GuiRenderState$TraverseRange;)V"))
    private Consumer<GuiElementRenderState> clair$mark(Consumer<GuiElementRenderState> emit) {
        if (!(Minecraft.getInstance().gui.screen() instanceof VisionSurface.Host host)
                || !host.hasVisionSurface()) return emit;
        return element -> {
            if (element instanceof VisionSoftEdges.Marker marker) {
                previousDraw = null;
                var range = marker.range();
                if (marker.opening()) range.open(draws.size());
                else if (range.close(draws.size())) {
                    clair$scrolls.add(range);
                    // The composite is already in final screen coordinates.
                    emit.accept(marker);
                    previousDraw = null;
                }
                return;
            }
            if (element instanceof VisionTransform transform) {
                clair$batch = transform.batch();
                return;
            }
            if (element instanceof VisionSurface.Layer layer) {
                clair$batch = null;
                previousDraw = null;
                if (layer.opening()) {
                    clair$start = draws.size();
                    clair$layer = layer;
                    return;
                }
                if (clair$layer == null || layer.target() != clair$layer.target() || draws.size() <= clair$start) return;
                clair$end = draws.size(); // The next draw composites the curved mesh.
            }
            emit.accept(clair$batch == null ? element : clair$batch.wrap(element));
        };
    }

    @WrapOperation(method = "draw", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/render/GuiRenderer;executeDrawRange(Ljava/util/function/Supplier;Lcom/mojang/blaze3d/pipeline/RenderTarget;Lcom/mojang/blaze3d/buffers/GpuBufferSlice;II)V"))
    private void clair$drawHud(GuiRenderer renderer, Supplier<String> label, RenderTarget output,
                               GpuBufferSlice uniforms, int start, int end, Operation<Void> draw) {
        if (clair$start < start || clair$end <= clair$start || clair$end >= end) {
            draw.call(renderer, label, output, uniforms, start, end);
            return;
        }
        if (start < clair$start) draw.call(renderer, label, output, uniforms, start, clair$start);
        clair$layer.captureBackdrop(output);
        var target = clair$layer.target();
        RenderSystem.getDevice().createCommandEncoder().clearColorAndDepthTextures(
                target.getColorTexture(), GuiRenderer.CLEAR_COLOR, target.getDepthTexture(), 0d);
        int cursor = clair$start;
        for (var range : clair$scrolls) {
            if (cursor < range.start()) draw.call(renderer, label, target, uniforms, cursor, range.start());
            var scratch = range.clear();
            draw.call(renderer, label, scratch == null ? target : scratch, uniforms, range.start(), range.end());
            // The closing marker owns one draw. Skip it if we had to draw directly to the HUD.
            cursor = scratch == null ? range.end()+1 : range.end();
        }
        if (cursor < clair$end) draw.call(renderer, label, target, uniforms, cursor, clair$end);
        draw.call(renderer, label, output, uniforms, clair$end, end);
    }
}
