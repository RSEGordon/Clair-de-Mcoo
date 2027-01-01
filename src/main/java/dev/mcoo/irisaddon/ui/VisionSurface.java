package dev.mcoo.irisaddon.ui;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.mcoo.irisaddon.McooLightIrisAddon;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import org.joml.Vector2f;

/** Isolate the Clair windows. The world, panorama and HiOre overlays stay flat. */
public final class VisionSurface implements AutoCloseable {
    /** The vanilla renderer must be able to check this without loading any optional HiOre types. */
    public interface Host {
        boolean hasVisionSurface();
    }

    private TextureTarget target;
    private final VisionAcrylic acrylic = new VisionAcrylic();
    private final VisionSoftEdges edges = new VisionSoftEdges();
    private VisionLens lens;
    private boolean failed;

    boolean active() { return lens != null; }

    boolean begin(float gazeX, float gazeY, boolean overlay) {
        lens = null;
        acrylic.suspend();
        edges.finish();
        if (failed || overlay) return false;
        var window = Minecraft.getInstance().getWindow();
        int w = window.getWidth(), h = window.getHeight();
        if (w <= 0 || h <= 0) return false;
        try {
            if (target == null) target = new TextureTarget("Clair HUD", w, h, true, GpuFormat.RGBA8_UNORM);
            else if (target.width != w || target.height != h) target.resize(w, h);
        } catch (RuntimeException unavailable) {
            failed = true;
            McooLightIrisAddon.LOGGER.warn("无法分配曲面 HUD，保留平面布局", unavailable);
            return false;
        }
        lens = new VisionLens(w, h, gazeX, gazeY);
        if (Minecraft.getInstance().level != null) acrylic.prepare(w, h);
        edges.frame(w, h);
        submit(true);
        return true;
    }

    void end() {
        edges.finish();
        submit(false);
    }

    private void submit(boolean opening) {
        GuiRenderState state = Minecraft.getInstance().gameRenderer.gameRenderState().guiRenderState;
        state.nextStratum();
        state.addGuiElement(new Layer(opening, target, lens, VisionAcrylic.active() ? acrylic : null));
        state.nextStratum();
    }

    Vector2f projected(float x, float y) {
        return lens == null ? new Vector2f(x, y) : lens.project(x, y, new Vector2f());
    }

    Vector2f pointer(float x, float y, int scale) {
        return lens == null ? null : lens.unproject(x * scale, y * scale).div(scale);
    }

    @Override public void close() {
        lens = null;
        edges.close();
        acrylic.close();
        if (target != null) target.destroyBuffers();
        target = null;
    }

    /** The opening marker starts a fresh batch. The closing batch draws the completed texture. */
    public record Layer(boolean opening, TextureTarget target, VisionLens lens, VisionAcrylic acrylic)
            implements GuiElementRenderState {
        private static final ScreenRectangle MARK = new ScreenRectangle(0, 0, 1, 1);

        @Override public ScreenRectangle bounds() { return MARK; }
        @Override public ScreenRectangle scissorArea() { return null; }
        public void captureBackdrop(RenderTarget output) {
            if (acrylic != null) acrylic.capture(output);
        }
        @Override public RenderPipeline pipeline() {
            if (opening) return RenderPipelines.GUI;
            return acrylic != null ? acrylic.composite() : RenderPipelines.GUI_TEXTURED_PREMULTIPLIED_ALPHA;
        }
        @Override public TextureSetup textureSetup() {
            if (opening) return TextureSetup.noTexture();
            if (acrylic != null) return acrylic.textures(target);
            return TextureSetup.singleTexture(target.getColorTextureView(),
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
        }

        @Override public void buildVertices(VertexConsumer vertices) {
            if (opening) return;
            float scale = Minecraft.getInstance().gameRenderer.gameRenderState().windowRenderState.guiScale;
            int cols = lens.cols(), rows = lens.rows();
            Vector2f at = new Vector2f();
            for (int i=0; i<rows; i++) {
                float v0 = i/(float)rows, v1 = (i+1)/(float)rows;
                for (int j=0; j<cols; j++) {
                    float u0 = j/(float)cols, u1 = (j+1)/(float)cols;
                    vertex(vertices, at, scale, u0, v0);
                    vertex(vertices, at, scale, u0, v1);
                    vertex(vertices, at, scale, u1, v1);
                    vertex(vertices, at, scale, u1, v0);
                }
            }
        }

        private void vertex(VertexConsumer vertices, Vector2f at, float scale, float u, float v) {
            lens.project(u*lens.width(), v*lens.height(), at);
            vertices.addVertex(at.x/scale, at.y/scale, 0).setUv(u, 1-v).setColor(-1);
        }
    }
}
