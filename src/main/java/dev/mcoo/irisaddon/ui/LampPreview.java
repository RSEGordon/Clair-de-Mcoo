package dev.mcoo.irisaddon.ui;

import dev.hiore.components.ComponentContext;
import dev.hiore.components.OreWidget;
import dev.hiore.components.platform.IRenderContext;
import dev.hiore.core.geom.Rect2f;
import dev.mcoo.irisaddon.LightStudy;
import dev.mcoo.irisaddon.McooLightIrisAddon;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** Two screen-owned textures. Only immutable optical settings and ordinary pixels cross threads. */
final class LampPreview extends OreWidget implements AutoCloseable {
    private static final Identifier[] IMAGES = {
            Identifier.fromNamespaceAndPath("clair_de_mcoo", "preview/lamp"),
            Identifier.fromNamespaceAndPath("clair_de_mcoo", "preview/lamp_alt")
    };
    private static final int BORDER = 4;
    private final int size;
    private final int[] pixels;
    private final DynamicTexture[] textures = new DynamicTexture[2];
    private int front;
    private float presence, blend = 1;
    private CompletableFuture<Void> task;
    private LightStudy submitted, displayed, previous;
    private LightStudy.Mode mode, submittedMode, displayedMode;
    private boolean failed;

    LampPreview(ComponentContext context, int size) {
        super(context);
        this.size = size;
        pixels = new int[size * size];
    }

    static boolean live() {
        return Minecraft.getInstance().gui.screen() instanceof IrisAddonPanelScreen panel && panel.livePreview();
    }

    boolean ready() {
        return visible() && presence == 1 && blend == 1 && LightStudy.capture(mode).equals(displayed);
    }

    boolean visible() {
        return !failed && mode != null && presence > 0;
    }

    float reveal() { return VisionDynamics.ease(presence); }

    @Override public void update(float seconds) {
        super.update(seconds);
        boolean show = mode != null && displayed != null && (mode == displayedMode || presence > 0);
        if (context.theme().reducedMotion()) {
            presence = show ? 1 : 0;
            blend = 1;
            return;
        }
        presence = Math.clamp(presence + seconds / (show ? .21f : -.16f), 0f, 1f);
        // Finish an interrupted dissolve before its outgoing texture is needed by a third mode.
        blend = Math.min(1, blend + seconds / (mode == displayedMode ? .2f : .075f));
    }

    void tick(LightStudy.Mode selected) {
        mode = selected;
        if (mode == null || failed) return;
        LightStudy settings = LightStudy.capture(mode);
        if (settings.equals(previous)) {
            // Reversing a transition reuses the exact frame already on the GPU.
            previous = displayed;
            displayed = settings;
            displayedMode = mode;
            front ^= 1;
            blend = presence == 0 || context.theme().reducedMotion() ? 1 : 1-blend;
        }
        // Coalesce slider motion. At most one frame is being computed for this screen.
        if (task != null) {
            if (!task.isDone()) return;
            if (submittedMode == mode && displayedMode != mode && blend < 1) return;
            try {
                // The user can switch pages while a different lamp is still being painted.
                if (submittedMode == mode && !settings.equals(displayed)) {
                    task.join();
                    if (displayed != null && displayedMode != mode) {
                        previous = displayed;
                        front ^= 1;
                        blend = presence == 0 || context.theme().reducedMotion() ? 1 : 0;
                    }
                    // Edits to the same lamp replace its texture directly, without a new dissolve.
                    upload();
                    displayed = submitted;
                    displayedMode = mode;
                }
            } catch (CompletionException | IllegalStateException failure) {
                failed = true;
                McooLightIrisAddon.LOGGER.warn("样灯预览不可用", failure);
                return;
            } finally {
                task = null;
            }
        }
        if (settings.equals(displayed)) return;
        submitted = settings;
        submittedMode = mode;
        float radius = size * (VisionLayout.RADIUS - BORDER) / (style().width() - 2 * BORDER);
        int n = size;
        int[] buffer = pixels;
        task = CompletableFuture.runAsync(() -> {
            settings.render(n, buffer);
            roundCorners(buffer, n, radius);
        });
    }

    private void upload() {
        DynamicTexture texture = textures[front];
        if (texture == null) {
            texture = new DynamicTexture("Clair lamp preview", size, size, false);
            Minecraft.getInstance().getTextureManager().register(IMAGES[front], texture);
            textures[front] = texture;
        }
        var image = texture.getPixels();
        if (image == null) throw new IllegalStateException("Preview texture was released");
        for (int y=0, i=0; y<size; y++)
            for (int x=0; x<size; x++, i++) image.setPixel(x, y, pixels[i]);
        texture.upload();
    }

    private static void roundCorners(int[] pixels, int n, float r) {
        for (int y=0; y<r; y++) for (int x=0; x<r; x++) {
            double d = Math.hypot(r-x-.5, r-y-.5);
            if (d <= r-.5) continue;
            int alpha = (int) (255 * Math.clamp(r+.5-d, 0, 1));
            int mask = (alpha << 24) | 0xffffff;
            pixels[y*n+x] &= mask;
            pixels[y*n+n-1-x] &= mask;
            pixels[(n-1-y)*n+x] &= mask;
            pixels[(n-y)*n-1-x] &= mask;
        }
    }

    @Override public void renderBackground(IRenderContext g) {
        if (presence <= 0 || failed) return;
        Rect2f b = bounds();
        if (presence == 1) {
            paint(g, b);
            return;
        }
        float opacity = reveal(), inset = .055f * (1-opacity);
        g.pushTransform((b.x()+b.width()/2)*inset, (b.y()+b.height()/2)*inset, 1-inset);
        g.pushOpacity(opacity);
        try {
            paint(g, b);
        } finally {
            g.popOpacity();
            g.popTransform();
        }
    }

    private void paint(IRenderContext g, Rect2f b) {
        VisionGlass.surface(g, b, PanelElements.Layer.MAIN);
        float x = b.x()+BORDER, y = b.y()+BORDER, w = b.width()-2*BORDER, h = b.height()-2*BORDER;
        if (blend == 1) {
            VisionGlass.texture(g, IMAGES[front].toString(), x, y, w, h);
            return;
        }
        // Normal source-over compositing already attenuates the old frame by (1 - alpha).
        VisionGlass.texture(g, IMAGES[front ^ 1].toString(), x, y, w, h);
        g.pushOpacity(VisionDynamics.ease(blend));
        try {
            VisionGlass.texture(g, IMAGES[front].toString(), x, y, w, h);
        } finally {
            g.popOpacity();
        }
    }

    @Override public void close() {
        if (task != null) task.cancel(false);
        for (int i=0; i<textures.length; i++) {
            if (textures[i] != null) Minecraft.getInstance().getTextureManager().release(IMAGES[i]);
            textures[i] = null;
        }
        task = null;
        submitted = displayed = previous = null;
        mode = submittedMode = displayedMode = null;
        presence = 0;
        blend = 1;
    }
}
