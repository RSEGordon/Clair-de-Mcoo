package dev.mcoo.irisaddon.ui;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import dev.mcoo.irisaddon.McooLightIrisAddon;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;

import java.util.Optional;

/** One filtered world image per Vision screen, shared by every window in its curved HUD. */
final class VisionAcrylic implements AutoCloseable {
    private static final boolean DISABLED = Boolean.getBoolean("clair.vision.noAcrylic");
    private static VisionAcrylic current;
    private TextureTarget backdrop, scratch;
    private boolean failed;

    static boolean active() { return current != null; }

    // Keep shader and device access lazy. Menus, classic themes and the A/B control need no passes.
    private static final class Pipelines {
        private static Identifier id(String name) {
            return Identifier.fromNamespaceAndPath("clair_de_mcoo", name);
        }

        private static RenderPipeline filter(String name, int step) {
            return RenderPipeline.builder(RenderPipelines.POST_PROCESSING_SNIPPET)
                    .withLocation(id("pipeline/vision/" + name))
                    .withVertexShader("core/screenquad")
                    .withFragmentShader(id("vision/acrylic_filter"))
                    .withShaderDefine("ACRYLIC_STEP", step)
                    .withBindGroupLayout(BindGroupLayouts.IN_SAMPLER)
                    .withColorTargetState(ColorTargetState.DEFAULT)
                    .withCull(false)
                    .build();
        }

        static final RenderPipeline DOWN = filter("downsample", 0);
        static final RenderPipeline HORIZONTAL = filter("blur_horizontal", 1);
        static final RenderPipeline VERTICAL = filter("blur_vertical", 2);
        static final RenderPipeline COMPOSITE = RenderPipeline.builder()
                .withLocation(id("pipeline/vision/acrylic"))
                .withVertexShader("core/position_tex_color")
                .withFragmentShader(id("vision/acrylic"))
                .withBindGroupLayout(BindGroupLayouts.GLOBALS)
                .withBindGroupLayout(BindGroupLayouts.MATRICES_PROJECTION)
                .withBindGroupLayout(BindGroupLayouts.SAMPLER0_SAMPLER1)
                .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA))
                .withVertexBinding(0, DefaultVertexFormat.POSITION_TEX_COLOR)
                .withPrimitiveTopology(PrimitiveTopology.QUADS)
                .build();

        // The device caches these by pipeline and clears its cache on a resource reload.
        static boolean available() {
            var device = RenderSystem.getDevice();
            return device.precompilePipeline(DOWN).isValid()
                    && device.precompilePipeline(HORIZONTAL).isValid()
                    && device.precompilePipeline(VERTICAL).isValid()
                    && device.precompilePipeline(COMPOSITE).isValid();
        }
    }

    void suspend() {
        if (current == this) current = null;
    }

    void prepare(int width, int height) {
        if (DISABLED || failed) return;
        try {
            if (!Pipelines.available()) throw new IllegalStateException("Acrylic shader unavailable");
            int w = (width + 3) / 4, h = (height + 3) / 4;
            backdrop = resize(backdrop, "Clair acrylic backdrop", w, h);
            scratch = resize(scratch, "Clair acrylic scratch", w, h);
            current = this;
        } catch (RuntimeException | LinkageError unavailable) {
            disable(unavailable);
        }
    }

    private static TextureTarget resize(TextureTarget texture, String name, int w, int h) {
        if (texture == null) return new TextureTarget(name, w, h, false, GpuFormat.RGBA8_UNORM);
        if (texture.width != w || texture.height != h) texture.resize(w, h);
        return texture;
    }

    RenderPipeline composite() { return Pipelines.COMPOSITE; }

    TextureSetup textures(RenderTarget hud) {
        var linear = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        return TextureSetup.doubleTexture(hud.getColorTextureView(), linear, backdrop.getColorTextureView(), linear);
    }

    // Executed between GUI passes, after the game scene and before any Clair windows.
    void capture(RenderTarget output) {
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        try {
            filter(encoder, Pipelines.DOWN, output, backdrop);
            filter(encoder, Pipelines.HORIZONTAL, backdrop, scratch);
            filter(encoder, Pipelines.VERTICAL, scratch, backdrop);
        } catch (RuntimeException | LinkageError unavailable) {
            disable(unavailable);
            // The GUI batch already holds both views. Zero alpha bypasses the backdrop this
            // frame, and subsequent frames select vanilla's single-texture pipeline.
            encoder.clearColorTexture(backdrop.getColorTexture(), GuiRenderer.CLEAR_COLOR);
        }
    }

    private static void filter(CommandEncoder encoder, RenderPipeline pipeline,
                               RenderTarget source, RenderTarget destination) {
        try (var pass = encoder.createRenderPass(() -> "Clair acrylic", destination.getColorTextureView(),
                Optional.empty())) {
            pass.setPipeline(pipeline);
            RenderSystem.bindDefaultUniforms(pass);
            pass.bindTexture("InSampler", source.getColorTextureView(),
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            pass.draw(3, 1, 0, 0);
        }
    }

    private void disable(Throwable reason) {
        suspend();
        failed = true;
        McooLightIrisAddon.LOGGER.warn("局部磨砂不可用，保留曲面 HUD", reason);
    }

    @Override public void close() {
        suspend();
        if (backdrop != null) backdrop.destroyBuffers();
        if (scratch != null) scratch.destroyBuffers();
        backdrop = scratch = null;
    }
}
