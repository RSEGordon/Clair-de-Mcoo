package dev.mcoo.irisaddon;

import com.mojang.blaze3d.vertex.PoseStack;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.entity.HumanoidArm;
import org.joml.Matrix4f;

/** Render thread only. An Iris sun-shadow submission must never supply a camera pose. */
public final class HeldItemPoses {
    private record Grip(ItemStackRenderState model, Matrix4f local) {}
    private static final Grip EMPTY = new Grip(null, null);
    private static final Long2ObjectOpenHashMap<Grip> grips = new Long2ObjectOpenHashMap<>();

    private HeldItemPoses() {}

    static void clear() {
        grips.clear();
    }

    private static long key(AvatarRenderState player, HumanoidArm arm) {
        return ((long) player.id << 1) | (arm == HumanoidArm.LEFT ? 1 : 0);
    }

    public static boolean visible(SubmitNodeCollector nodes) {
        return IrisStageHooks.isInWorldRender() && IrisAddonConfig.beamEntityOcclusionEnabled()
                && nodes instanceof SubmitNodeStorage && !IrisPipelineAccess.shadowPass();
    }

    public static void empty(AvatarRenderState player, HumanoidArm arm) {
        grips.put(key(player, arm), EMPTY);
    }

    public static void record(AvatarRenderState player, HumanoidArm arm, ItemStackRenderState model,
                              Matrix4f parent, Matrix4f current) {
        // Keep the final grip, attack and charge in model space. The camera and
        // entity transforms differ between the two collectors.
        Matrix4f local = parent.invert().mul(current);
        if (local.isFinite()) grips.put(key(player, arm), new Grip(model, local));
    }

    public static boolean replay(AvatarRenderState player, HumanoidArm arm, PoseStack pose,
                                 SubmitNodeCollector nodes, int light) {
        Grip grip = grips.get(key(player, arm));
        if (grip == null) return false; // Off screen: let vanilla submit the item.
        if (grip == EMPTY) return true;
        // Equipment can change after the visible state was extracted. Submit that
        // same state for this frame instead of applying an old grip to a new item.
        pose.pushPose();
        try {
            pose.mulPose(grip.local);
            grip.model.submit(pose, nodes, light, OverlayTexture.NO_OVERLAY, player.outlineColor);
        } finally {
            pose.popPose();
        }
        return true;
    }
}
