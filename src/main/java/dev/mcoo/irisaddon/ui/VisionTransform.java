package dev.mcoo.irisaddon.ui;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GlyphRenderState;
import org.joml.Matrix3x2f;

/**
 * Transform a short range of already shaped HUD geometry. HiOre measures text and
 * chooses the glyph atlas at native scale. Only positions and scissor edges move.
 * No extra framebuffer, font sizes, or texture copies are needed for an animation.
 */
public record VisionTransform(float scale, float dx, float dy) implements GuiElementRenderState {
    static final VisionTransform END = new VisionTransform(1, 0, 0);
    private static final ScreenRectangle MARK = new ScreenRectangle(0, 0, 1, 1);

    @Override public ScreenRectangle bounds() { return MARK; }
    @Override public ScreenRectangle scissorArea() { return null; }
    @Override public RenderPipeline pipeline() { return RenderPipelines.GUI; }
    @Override public TextureSetup textureSetup() { return TextureSetup.noTexture(); }
    @Override public void buildVertices(VertexConsumer vertices) {}

    public Batch batch() { return this == END ? null : new Batch(this); }

    // GuiRenderer consumes an element synchronously during addElementsToMeshes.
    // Reuse one adapter for all the glyphs, icons and SDF rectangles in this range.
    public static final class Batch implements GuiElementRenderState, VertexConsumer {
        private final VisionTransform map;
        private GuiElementRenderState source;
        private VertexConsumer buffer;
        private final Matrix3x2f glyphPose = new Matrix3x2f();
        private ScreenRectangle previous, clip;

        private Batch(VisionTransform map) { this.map = map; }

        public Batch wrap(GuiElementRenderState source) {
            this.source = source;
            return this;
        }

        @Override public ScreenRectangle bounds() { return source.bounds(); }
        @Override public RenderPipeline pipeline() { return source.pipeline(); }
        @Override public TextureSetup textureSetup() {
            var textures = source.textureSetup();
            // On a zooming label the native nearest sampler jumps a whole atlas
            // texel per step. Keep the original sampler for the other bindings.
            if (map.scale == 1 || textures.texure0() == null) return textures;
            var linear = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            if (linear == textures.sampler0()) return textures;
            return new TextureSetup(textures.texure0(), textures.texure1(), textures.texure2(),
                    linear, textures.sampler1(), textures.sampler2());
        }
        @Override public ScreenRectangle scissorArea() {
            var r = source.scissorArea();
            if (r == null) return null;
            if (r.equals(previous)) return clip;
            previous = r;
            int x = Math.round(map.dx + map.scale*r.left()), y = Math.round(map.dy + map.scale*r.top());
            int right = Math.round(map.dx + map.scale*r.right()), bottom = Math.round(map.dy + map.scale*r.bottom());
            clip = new ScreenRectangle(x,y,right-x,bottom-y);
            return clip;
        }

        @Override public void buildVertices(VertexConsumer out) {
            if (source instanceof GlyphRenderState glyph) {
                // Keep vanilla's writer for Sodium's batched font path. Compose a local
                // pose instead of modifying the matrix shared by the source glyphs.
                glyphPose.translation(map.dx, map.dy).scale(map.scale, map.scale).mul(glyph.pose());
                new GlyphRenderState(glyphPose, glyph.renderable(), scissorArea()).buildVertices(out);
                return;
            }
            buffer = out;
            try { source.buildVertices(this); }
            finally { buffer = null; }
        }

        @Override public VertexConsumer addVertex(float x, float y, float z) {
            buffer.addVertex(map.dx + map.scale*x, map.dy + map.scale*y, z);
            return this;
        }
        @Override public VertexConsumer setColor(int c) { buffer.setColor(c); return this; }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { buffer.setColor(r,g,b,a); return this; }
        @Override public VertexConsumer setUv(float u, float v) { buffer.setUv(u,v); return this; }
        @Override public VertexConsumer setUv1(int u, int v) { buffer.setUv1(u,v); return this; }
        @Override public VertexConsumer setUv2(int u, int v) { buffer.setUv2(u,v); return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { buffer.setNormal(x,y,z); return this; }
        @Override public VertexConsumer setLineWidth(float width) { buffer.setLineWidth(width); return this; }
    }
}
