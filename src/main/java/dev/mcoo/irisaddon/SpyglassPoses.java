package dev.mcoo.irisaddon;

import com.mojang.blaze3d.vertex.PoseStack;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.client.model.player.PlayerModel;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.entity.layers.CustomHeadLayer;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.world.entity.HumanoidArm;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/** Render-thread only. Keep the item's model-space transform, never a camera or world matrix. */
public final class SpyglassPoses {
    private static final Long2ObjectOpenHashMap<Matrix4f> poses = new Long2ObjectOpenHashMap<>();

    private SpyglassPoses() {}

    static void clear() {
        poses.clear();
    }

    public static Matrix4f resolve(PlayerModel model, AvatarRenderState state,
                                   HumanoidArm side, SubmitNodeCollector collector) {
        if (!IrisStageHooks.isInWorldRender()) return null;
        boolean left = side == HumanoidArm.LEFT;
        long key = ((long) state.id << 1) | (left ? 1 : 0);
        Matrix4f cached = poses.get(key);
        if (cached != null) return cached;
        // The shadow dispatcher re-evaluates the model. With EMF that pose can be
        // different even when the hand is already at the eye. Never seed from it.
        if (EntityModelShadowPass.isExtractingShadow() || !(collector instanceof SubmitNodeStorage)) return null;

        PoseStack eye = new PoseStack();
        model.root().translateAndRotate(eye);
        float pitch = model.head.xRot;
        try {
            model.head.xRot = Math.clamp(pitch, -(float) Math.PI / 6, (float) Math.PI / 2);
            model.head.translateAndRotate(eye);
        } finally {
            model.head.xRot = pitch;
        }
        CustomHeadLayer.translateToHead(eye, CustomHeadLayer.Transforms.DEFAULT);
        eye.translate((left ? -2.5f : 2.5f) / 16, -1f / 16, 0);
        Matrix4f pose = new Matrix4f(eye.last().pose());
        float armPitch = (left ? model.leftArm : model.rightArm).xRot;
        float reach = -armPitch / Math.clamp(1.9198622f - pitch, 1.3f, 2.4f);
        if (reach < .99f) {
            // Animated arms take several frames to reach the eye. Interpolate in
            // item space so the lens turns about the grip instead of the head.
            PoseStack palm = new PoseStack();
            model.translateToHand(state, side, palm);
            palm.translate((left ? 1f : -1f) / 16, 10f / 16, 0);
            float halfPi = (float) Math.PI / 2;
            Matrix4f hand = palm.last().pose().rotateX(-halfPi).rotateY(2 * halfPi).rotateX(2 * halfPi);
            pose.translate(0, 0, -1).rotateX(halfPi).scale(1.6f);
            Vector3f center = hand.getTranslation(new Vector3f())
                    .lerp(pose.getTranslation(new Vector3f()), ease(.78f, .99f, reach));
            Quaternionf rotation = hand.getUnnormalizedRotation(new Quaternionf()).normalize()
                    .slerp(pose.getUnnormalizedRotation(new Quaternionf()).normalize(), ease(.035f, .835f, reach));
            // ItemStackRenderState applies the HEAD display transform at submission.
            pose.translationRotateScale(center, rotation, .625f).rotateX(-halfPi).translate(0, 0, 1);
        }
        poses.put(key, pose);
        return pose;
    }

    private static float ease(float a, float b, float value) {
        float t = Math.clamp((value - a) / (b - a), 0f, 1f);
        return t * t * (3 - 2 * t);
    }
}
