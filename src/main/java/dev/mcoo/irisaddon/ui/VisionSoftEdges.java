package dev.mcoo.irisaddon.ui;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.hiore.components.OreScrollPane;
import dev.mcoo.irisaddon.McooLightIrisAddon;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.resources.Identifier;

/** Fade only the edges of a scrolling form. The original, unscaled glyph pass is untouched. */
public final class VisionSoftEdges implements AutoCloseable {
    private static final boolean DISABLED = Boolean.getBoolean("clair.vision.noFade");
    private static final float DEPTH = 14;
    private static VisionSoftEdges current;
    private TextureTarget scratch;
    private int width, height;
    private boolean failed, checked;

    private static final class Pipeline {
        // Transparent scroll content already has premultiplied color when sampled.
        static final RenderPipeline FADE = RenderPipeline.builder()
                .withLocation(Identifier.fromNamespaceAndPath("clair_de_mcoo", "pipeline/vision/scroll_fade"))
                .withVertexShader("core/position_tex_color")
                .withFragmentShader(Identifier.fromNamespaceAndPath("clair_de_mcoo", "vision/scroll_fade"))
                .withBindGroupLayout(BindGroupLayouts.MATRICES_PROJECTION)
                .withBindGroupLayout(BindGroupLayouts.SAMPLER0)
                .withVertexBinding(0, DefaultVertexFormat.POSITION_TEX_COLOR)
                .withPrimitiveTopology(PrimitiveTopology.QUADS)
                .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA))
                .withCull(false).build();
    }

    void frame(int width, int height) {
        this.width = width;
        this.height = height;
        checked = false;
        if (!failed && !DISABLED) current = this;
    }

    void finish() {
        if (current == this) current = null;
    }

    static Range begin(OreScrollPane scroll, VisionTransform move, float scale, float ox, float oy) {
        var owner = current;
        if (owner == null || scale <= 0) return null;
        var b = scroll.bounds();
        float natural = scroll.content().style().height();
        float height = Math.max(scroll.content().bounds().height(), Float.isFinite(natural) ? natural : 0);
        float overflow = height - b.height();
        if (b.isEmpty() || !(overflow > .5f)) return null;
        int top = strength(scroll.scrollY()), bottom = strength(overflow - scroll.scrollY());
        if ((top | bottom) == 0) return null;
        if (move == null) move = VisionTransform.END;
        // Use the same rounding as HiOre's RenderStack, ScreenRectangle.transformAxisAligned
        // and VisionTransform.Batch. These coordinates are final GUI units, before curvature.
        float x = ox + Math.round(b.x()) * scale, y = oy + Math.round(b.y()) * scale;
        int l = (int)Math.floor(x), t = (int)Math.floor(y);
        int r = l + (int)Math.floor(ox + Math.round(b.right()) * scale - x);
        int d = t + (int)Math.floor(oy + Math.round(b.bottom()) * scale - y);
        int gui = Minecraft.getInstance().getWindow().getGuiScale();
        int left = Math.max(0, Math.round(move.dx()+move.scale()*l)*gui);
        int right = Math.min(owner.width, Math.round(move.dx()+move.scale()*r)*gui);
        int first = Math.max(0, Math.round(move.dy()+move.scale()*t)*gui);
        int last = Math.min(owner.height, Math.round(move.dy()+move.scale()*d)*gui);
        int band = Math.min((last-first)/2, Math.round(DEPTH*scale*move.scale()*gui));
        if (band < 2 || left >= right || !owner.prepare()) return null;
        var range = new Range(owner, gui, left, right, first, last, band, top, bottom);
        range.mark(true);
        return range;
    }

    static void end(Range range) {
        if (range != null) range.mark(false);
    }

    private static int strength(float distance) {
        float t = Math.clamp(distance / (DEPTH*.5f), 0f, 1f);
        return Math.round(255*t*t*(3-2*t));
    }

    private boolean prepare() {
        if (checked) return true;
        try {
            if (!RenderSystem.getDevice().precompilePipeline(Pipeline.FADE).isValid())
                throw new IllegalStateException("Invalid scroll fade pipeline");
            // Keep the GUI projection and all font/scissor coordinates unchanged. Only the
            // current viewport is cleared or composited. Avoid offset blits on 26.2 OpenGL.
            if (scratch == null)
                scratch = new TextureTarget("Clair scroll content",width,height,true,GpuFormat.RGBA8_UNORM);
            else if (scratch.width != width || scratch.height != height) scratch.resize(width,height);
            checked = true;
            return true;
        } catch (RuntimeException | LinkageError error) {
            disable(error);
            return false;
        }
    }

    private void disable(Throwable error) {
        finish();
        failed = true;
        McooLightIrisAddon.LOGGER.warn("滚动渐隐不可用，保留原始裁剪", error);
    }

    @Override public void close() {
        finish();
        if (scratch != null) scratch.destroyBuffers();
        scratch = null;
    }

    /** A per-window interval in the staged GUI draws. Each interval consumes the shared
     * scratch texture before the next starts, even when windows cover the same pixels. */
    public static final class Range {
        private final VisionSoftEdges owner;
        private final int gui, left, right, first, last, band, top, bottom;
        private int start, end;

        private Range(VisionSoftEdges owner, int gui, int left, int right, int first, int last,
                      int band, int top, int bottom) {
            this.owner = owner;
            this.gui = gui;
            this.left = left;
            this.right = right;
            this.first = first;
            this.last = last;
            this.band = band;
            this.top = top;
            this.bottom = bottom;
        }

        private void mark(boolean opening) {
            var state = Minecraft.getInstance().gameRenderer.gameRenderState().guiRenderState;
            state.nextStratum();
            state.addGuiElement(new Marker(this, opening));
            state.nextStratum();
        }
        public void open(int index) { start = index; }
        public boolean close(int index) { end = index; return end > start; }
        public int start() { return start; }
        public int end() { return end; }

        public RenderTarget clear() {
            if (owner.failed) return null;
            try {
                var dst = owner.scratch;
                RenderSystem.getDevice().createCommandEncoder().clearColorAndDepthTextures(
                        dst.getColorTexture(), GuiRenderer.CLEAR_COLOR, dst.getDepthTexture(), 0d,
                        left, dst.height-last, right-left, last-first);
                return dst;
            } catch (RuntimeException | LinkageError error) {
                owner.disable(error);
                return null;
            }
        }

        private void quad(VertexConsumer vertices, int y, int endY, int a, int b) {
            if (endY <= y) return;
            float x0 = left/(float)gui, x1 = right/(float)gui;
            float y0 = y/(float)gui, y1 = endY/(float)gui;
            vertices.addVertex(x0,y0,0).setUv(0,0).setColor(a);
            vertices.addVertex(x0,y1,0).setUv(0,1).setColor(b);
            vertices.addVertex(x1,y1,0).setUv(1,1).setColor(b);
            vertices.addVertex(x1,y0,0).setUv(1,0).setColor(a);
        }
    }

    public record Marker(Range range, boolean opening) implements GuiElementRenderState {
        private static final ScreenRectangle MARK = new ScreenRectangle(0,0,1,1);
        @Override public ScreenRectangle bounds() { return MARK; }
        @Override public ScreenRectangle scissorArea() { return null; }
        @Override public RenderPipeline pipeline() { return opening ? RenderPipelines.GUI : Pipeline.FADE; }
        @Override public TextureSetup textureSetup() {
            return opening ? TextureSetup.noTexture() : TextureSetup.singleTexture(
                    range.owner.scratch.getColorTextureView(),RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
        }
        @Override public void buildVertices(VertexConsumer out) {
            if (opening) return;
            int a = range.first, b = range.last;
            if (range.top > 0) {
                int color = 0xff000000 | range.top<<8;
                range.quad(out,a,a+range.band,color|0xff0000,color);
                a += range.band;
            }
            if (range.bottom > 0) {
                int color = 0xff000000 | range.bottom<<8;
                range.quad(out,b-range.band,b,color,color|0xff0000);
                b -= range.band;
            }
            range.quad(out,a,b,0xff000000,0xff000000);
        }
    }
}
