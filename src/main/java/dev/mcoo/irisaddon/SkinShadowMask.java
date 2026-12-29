package dev.mcoo.irisaddon;

import com.mojang.blaze3d.platform.NativeImage;
import java.io.IOException;
import java.util.WeakHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.player.AvatarRenderer;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureContents;

/** Render-thread only. Never take ownership of a player's downloaded skin. */
public final class SkinShadowMask {
    @FunctionalInterface
    public interface VertexSink extends SkinCutout.VertexSink {}

    // Reloading a resource replaces the GPU texture, changing a skin replaces its
    // NativeImage. Weak keys let the game release both without a second lifecycle.
    private static final WeakHashMap<Object, SkinShadowMask> CACHE = new WeakHashMap<>();
    private final SkinCutout cutout;

    private SkinShadowMask(NativeImage image) {
        cutout = new SkinCutout(image.getWidth(), image.getHeight(), image.getPixelsABGR());
    }

    public static SkinShadowMask forAvatar(AvatarRenderState state) {
        if (state.skin == null) return null;
        try {
            Minecraft mc = Minecraft.getInstance();
            var renderer = mc.getEntityRenderDispatcher().getRenderer(state);
            var id = renderer instanceof AvatarRenderer<?> avatar ? avatar.getTextureLocation(state)
                    : state.skin.body().texturePath();
            var texture = mc.getTextureManager().getTexture(id);
            if (texture instanceof DynamicTexture downloaded) {
                NativeImage image = downloaded.getPixels();
                if (image == null || image.isClosed()) return null;
                return CACHE.computeIfAbsent(image, ignored -> new SkinShadowMask(image));
            }
            // Built-in, offline and resource-pack skins have no retained pixel buffer.
            var key = texture.getTexture();
            if (CACHE.containsKey(key)) return CACHE.get(key);
            try (TextureContents contents = TextureContents.load(mc.getResourceManager(), id)) {
                SkinShadowMask mask = new SkinShadowMask(contents.image());
                CACHE.put(key, mask);
                return mask;
            } catch (IOException | RuntimeException missing) {
                CACHE.put(key, null);
                return null;
            }
        } catch (RuntimeException unavailable) {
            // A custom renderer may expose only a GPU texture, or be reloading.
            return null;
        }
    }

    public boolean opaque(float u, float v) { return cutout.opaque(u, v); }

    public void clip(float[] xyz, float[] uv, VertexSink sink) { cutout.clip(xyz, uv, sink); }
}
