package dev.mcoo.irisaddon.ui;

import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.BlendFactor;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.hiore.core.geom.Rect2f;
import dev.hiore.components.platform.IRenderContext;
import dev.mcoo.irisaddon.McooLightIrisAddon;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.resources.Identifier;

/** Signed-distance lighting and shadows on the curved HUD. No extra render targets. */
final class VisionHighlight {
    enum Shape { PANEL, TOOLBAR, SELECTED, HOVER }
    private static final float SHADOW_PAD = 20;

    private static final class Pipeline {
        private static final Identifier SHADER = Identifier.fromNamespaceAndPath("clair_de_mcoo", "vision/highlight");
        static final RenderPipeline GLASS = builder("highlight", BlendFunction.TRANSLUCENT).build();
        static final RenderPipeline CUTOUT = builder("cutout",
                new BlendFunction(BlendFactor.ZERO, BlendFactor.ONE_MINUS_SRC_ALPHA))
                .withShaderDefine("CLAIR_CUTOUT").build();

        private static RenderPipeline.Builder builder(String name, BlendFunction blend) {
            return RenderPipeline.builder()
                    .withLocation(Identifier.fromNamespaceAndPath("clair_de_mcoo", "pipeline/vision/" + name))
                    .withVertexShader(SHADER).withFragmentShader(SHADER)
                    .withBindGroupLayout(BindGroupLayouts.MATRICES_PROJECTION)
                    .withColorTargetState(new ColorTargetState(blend))
                    .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP)
                    .withPrimitiveTopology(PrimitiveTopology.QUADS)
                    .withCull(false);
        }
    }

    private boolean ready, failed;
    private float scale, originX, originY, opacity, pointerX, pointerY, visibility;

    void begin(boolean drawing, float scale, float x, float y, float opacity) {
        this.scale = scale;
        originX = x;
        originY = y;
        this.opacity = opacity;
        ready = false;
        if (failed || !drawing) return;
        try {
            var device = RenderSystem.getDevice();
            ready = device.precompilePipeline(Pipeline.GLASS).isValid()
                    && device.precompilePipeline(Pipeline.CUTOUT).isValid();
            if (!ready) throw new IllegalStateException("Invalid glass highlight pipeline");
        } catch (RuntimeException | LinkageError error) {
            failed = true;
            McooLightIrisAddon.LOGGER.warn("玻璃高光不可用，保留基础材质", error);
        }
    }

    void window(float x, float y, float alpha) {
        pointerX = x;
        pointerY = y;
        visibility = opacity*alpha;
    }

    // Destination-out touches the isolated HUD only. Removing the previous panel's
    // premultiplied color AND coverage leaves the original blurred world for the
    // acrylic compositor, including where a lower window had opaque text.
    void cutout(Rect2f b, boolean dock, float alpha) {
        if (!ready || opacity*alpha < .002f || b.isEmpty()) return;
        int data = channel(opacity*alpha)<<24 | (dock ? Shape.TOOLBAR : Shape.PANEL).ordinal()<<6;
        submit(b.x(), b.y(), b.width(), b.height(), data, 0, Pipeline.CUTOUT);
        Minecraft.getInstance().gameRenderer.gameRenderState().guiRenderState.nextStratum();
    }

    // The curved pass bypasses HiOre's opacity stack. On flat screens the stack already
    // applies the exit and fold fades, leaving only the window's reveal to apply here.
    void shadow(IRenderContext g, Rect2f b, boolean dock, float lift, float alpha, float reveal) {
        float radius = VisionGlass.radius(b, dock);
        if (!ready) {
            PanelElements.rounded(g, b.x(), b.y()+1, b.width(), b.height(), radius,
                    channel(.105f*reveal)<<24 | 0x020916);
            return;
        }
        if (opacity*alpha < .002f || b.isEmpty()) return;
        int data = channel(opacity*alpha)<<24 | channel(lift)<<16 | Math.round(radius*8)<<8;
        submit(b.x(), b.y(), b.width(), b.height(), data, SHADOW_PAD, Pipeline.GLASS);
    }

    boolean panel(Rect2f b, boolean dock, float hot, float flight, float reflection) {
        float x = pointerX + flight*(b.x()+b.width()*(.5f+.3f*reflection)-pointerX);
        float y = pointerY + flight*(b.y()-pointerY);
        return draw(dock ? Shape.TOOLBAR : Shape.PANEL, b.x(), b.y(), b.width(), b.height(),
                x, y, Math.max(hot, flight), 1);
    }

    boolean link(float x, float y, float w, float h, float hover, boolean active, float arrival) {
        float sweep = active ? Math.clamp(1-arrival, 0f, 1f) : 0;
        return draw(active ? Shape.SELECTED : Shape.HOVER, x,y,w,h,
                pointerX+sweep*(x-pointerX), pointerY, Math.max(hover,sweep), active ? 1 : hover);
    }

    private boolean draw(Shape shape, float x, float y, float w, float h,
                         float mx, float my, float hot, float alpha) {
        if (!ready) return false;
        if (visibility*alpha < .002f || w <= 0 || h <= 0) return true;
        // RG holds the local light position, B the shape and intensity. UV2
        // carries half extents in sixteenths of a scene unit for stable curves.
        int data = Math.round(255*visibility*alpha)<<24 | channel((mx-x)/w)<<16 | channel((my-y)/h)<<8
                | shape.ordinal()<<6 | Math.round(63*Math.clamp(hot, 0f, 1f));
        submit(x, y, w, h, data, 0, Pipeline.GLASS);
        return true;
    }

    private void submit(float x, float y, float w, float h, int data, float padding, RenderPipeline pipeline) {
        var state = Minecraft.getInstance().gameRenderer.gameRenderState().guiRenderState;
        state.addGuiElement(new Highlight(originX+(x-padding)*scale, originY+(y-padding)*scale,
                (w+2*padding)*scale, (h+2*padding)*scale, Math.round(w*8), Math.round(h*8), data, padding, pipeline));
    }

    private static int channel(float value) { return Math.round(Math.clamp(value,0f,1f)*255); }

    private record Highlight(float x, float y, float w, float h, int halfW, int halfH, int data, float padding,
                             RenderPipeline pipeline)
            implements GuiElementRenderState {
        @Override public TextureSetup textureSetup() { return TextureSetup.noTexture(); }
        @Override public ScreenRectangle scissorArea() { return null; }
        @Override public ScreenRectangle bounds() {
            return new ScreenRectangle((int)Math.floor(x), (int)Math.floor(y),
                    (int)Math.ceil(w)+1, (int)Math.ceil(h)+1);
        }
        @Override public void buildVertices(VertexConsumer out) {
            vertex(out, x, y, -1,-1);
            vertex(out, x, y+h, -1,1);
            vertex(out, x+w, y+h, 1,1);
            vertex(out, x+w, y, 1,-1);
        }
        private void vertex(VertexConsumer out, float x, float y, float u, float v) {
            // Preserve the unexpanded shape in UV2. The magnitude of U encodes the outer margin.
            out.addVertex(x,y,0).setColor(data).setUv(u*(1+padding),v).setUv2(halfW,halfH);
        }
    }
}
