package dev.mcoo.irisaddon.vector;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.mcoo.irisaddon.IrisAddonConfig;
import dev.mcoo.irisaddon.SkinShadowMask;
import java.util.List;
import ml.mypals.vectorthree.core.light.VoxelLayout;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.player.PlayerModel;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/** Vector3 direct lights intersect posed unit boxes. Cut skin faces before it inverts those boxes. */
public final class PlayerShadowParts implements ModelPart.Visitor {
    // Leave room for the body and equipment. Vector3 falls back to one AABB on buffer overflow.
    private static final int MAX_SKIN_PARTS = VoxelLayout.MAX_PARTS / 2 - 64;
    private static final float THICKNESS = 1f / 1024;

    private final PlayerModel player;
    private final SkinShadowMask mask;
    private final ModelPart.Visitor original;
    private final List<Matrix4f> parts;
    private final float[] xyz = new float[12], uv = new float[8];
    private final Vector3f low = new Vector3f(), high = new Vector3f(), point = new Vector3f();
    private Matrix4f pose;
    private int corner;
    private boolean whole;

    public static ModelPart.Visitor wrap(PlayerModel player, AvatarRenderState avatar,
                                         ModelPart.Visitor original, List<Matrix4f> parts) {
        // prepare(true) is set only for Clair's shadow grid. Native Vector3 calls prepare(false).
        if (!EditorLights.plantPalette() || !IrisAddonConfig.beamEntityOcclusionEnabled()
                || !IrisAddonConfig.beamEnabled() || EditorLights.samples() == 0) return original;
        return new PlayerShadowParts(player, SkinShadowMask.forAvatar(avatar), original, parts);
    }

    private PlayerShadowParts(PlayerModel player, SkinShadowMask mask, ModelPart.Visitor original,
                              List<Matrix4f> parts) {
        this.player = player;
        this.mask = mask;
        this.original = original;
        this.parts = parts;
    }

    @Override
    public void visit(PoseStack.Pose transform, String path, int index, ModelPart.Cube cube) {
        // ModelPart.visit traverses even hidden children, unlike ModelPart.render.
        boolean visible;
        switch (path) {
            case "/head/hat" -> visible = visible(player.head, player.hat);
            case "/body/jacket" -> visible = visible(player.body, player.jacket);
            case "/left_arm/left_sleeve" -> visible = visible(player.leftArm, player.leftSleeve);
            case "/right_arm/right_sleeve" -> visible = visible(player.rightArm, player.rightSleeve);
            case "/left_leg/left_pants" -> visible = visible(player.leftLeg, player.leftPants);
            case "/right_leg/right_pants" -> visible = visible(player.rightLeg, player.rightPants);
            default -> {
                original.visit(transform, path, index, cube);
                return;
            }
        }
        if (!visible) return;
        if (mask == null || !clip(transform.pose(), cube)) original.visit(transform, path, index, cube);
    }

    private static boolean visible(ModelPart parent, ModelPart layer) {
        return parent.visible && layer.visible && !layer.skipDraw;
    }

    private boolean clip(Matrix4f transform, ModelPart.Cube cube) {
        for (var polygon : cube.polygons) if (polygon.vertices().length != 4) return false;
        pose = transform;
        int first = parts.size();
        whole = cube.polygons.length == 6;
        for (var polygon : cube.polygons) {
            var vertices = polygon.vertices();
            for (int i = 0; i < 4; i++) {
                var v = vertices[i];
                xyz[3*i] = v.worldX();
                xyz[3*i + 1] = v.worldY();
                xyz[3*i + 2] = v.worldZ();
                uv[2*i] = v.u();
                uv[2*i + 1] = v.v();
            }
            int before = parts.size();
            corner = 0;
            mask.clip(xyz, uv, this::vertex);
            whole &= parts.size() == before + 1;
        }
        // A fully opaque jacket or hat still needs only the original solid box.
        if (whole) parts.subList(first, parts.size()).clear();
        return !whole;
    }

    private void vertex(float x, float y, float z) {
        if (parts.size() >= MAX_SKIN_PARTS) return;
        whole &= x == xyz[corner] && y == xyz[corner + 1] && z == xyz[corner + 2];
        if (corner == 0) {
            low.set(x, y, z);
            high.set(x, y, z);
        } else {
            point.set(x, y, z);
            low.min(point);
            high.max(point);
        }
        corner += 3;
        if (corner < 12) return;
        corner = 0;
        // Faces are axis aligned in cube coordinates. Give only the normal axis a
        // small thickness so the inverse used by Vector3's ray test is defined.
        high.sub(low);
        if (high.x == 0) { low.x -= THICKNESS / 2; high.x = THICKNESS; }
        if (high.y == 0) { low.y -= THICKNESS / 2; high.y = THICKNESS; }
        if (high.z == 0) { low.z -= THICKNESS / 2; high.z = THICKNESS; }
        Matrix4f part = new Matrix4f(pose).translate(low).scale(high);
        if (Math.abs(part.determinant3x3()) > 1e-9f) parts.add(part);
    }
}
