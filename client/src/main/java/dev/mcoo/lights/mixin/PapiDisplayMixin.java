package dev.mcoo.lights.mixin;

import com.mojang.math.Transformation;
import dev.mcoo.lights.client.RenderSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Client-side PAPI colouring.
 *
 * <p>The datapack stores each lamp head as a block_display whose block_state is
 * either white_concrete (white) or red_concrete (red). The server updates those
 * states for the nearest player only. This mixin replaces the block render state
 * during the per-frame extraction path using the local player's eye position, so
 * every player sees their own PAPI indication.</p>
 *
 * <p>规则代码取自 Mcoo Flight Simulator 26.4.0（MIT，作者 RSDPolarbear）。
 * 契约见 docs/PAPI-OVERRIDE.md；不要在这里改识别条件，除非数据包侧同步改。</p>
 */
@Mixin(Display.BlockDisplay.class)
public abstract class PapiDisplayMixin {
    private static final float PAPI_SCALE_X = 0.6f;
    private static final float PAPI_SCALE_Y = 0.6f;
    private static final float PAPI_SCALE_Z = 0.075f;
    private static final float PAPI_SCALE_EPSILON = 0.01f;
    private static final double PAPI_CENTER_OFFSET = 1.5;
    private static final float[] THRESHOLDS = {6.2f, 4.6f, 1.4f, -0.2f};
    private static final BlockState WHITE = Blocks.CONCRETE.white().defaultBlockState();
    private static final BlockState RED = Blocks.CONCRETE.red().defaultBlockState();
    private static final Display.BlockDisplay.BlockRenderState WHITE_STATE =
            new Display.BlockDisplay.BlockRenderState(WHITE);
    private static final Display.BlockDisplay.BlockRenderState RED_STATE =
            new Display.BlockDisplay.BlockRenderState(RED);
    private static final Map<UUID, Integer> HEAD_INDEX = new ConcurrentHashMap<>();
    private static final Map<UUID, BlockState> LAST_COLOUR = new ConcurrentHashMap<>();

    @Shadow
    private Display.BlockDisplay.BlockRenderState blockRenderState;

    @Inject(method = "blockRenderState", at = @At("HEAD"), cancellable = true)
    private void mcoo$renderPapi(CallbackInfoReturnable<Display.BlockDisplay.BlockRenderState> callback) {
        // L 键面板「PAPI灯」关掉时完全不介入：灯头保持服务端同步的红/白（= 没装模组的效果）。
        if (!RenderSettings.isPapiEnabled()) {
            return;
        }
        Display.BlockDisplay self = (Display.BlockDisplay) (Object) this;
        Display.BlockDisplay.BlockRenderState realState = this.blockRenderState;
        BlockState real = realState == null ? null : realState.blockState();
        if (real == null || !isPapiHead(self, real)) {
            return;
        }

        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) {
            return;
        }

        Transformation transformation = transformation(self);
        if (transformation == null) {
            return;
        }

        Vec3 eye = player.getEyePosition();
        Vec3 relative = eye.subtract(self.position());
        Quaternionf inverse = new Quaternionf(transformation.leftRotation()).conjugate();
        Vector3f local = inverse.transform(new Vector3f(
                (float) relative.x, (float) relative.y, (float) relative.z));

        double height = eye.y - (self.getY() + PAPI_CENTER_OFFSET);
        double forward = -local.z;
        if (forward <= 0.5) {
            BlockState last = LAST_COLOUR.get(self.getUUID());
            if (last != null) {
                callback.setReturnValue(renderState(last));
            }
            return;
        }

        int index = headIndex(self);
        double angle = Math.toDegrees(Math.atan2(height, forward));
        BlockState colour = angle > THRESHOLDS[index] ? WHITE : RED;
        LAST_COLOUR.put(self.getUUID(), colour);
        callback.setReturnValue(renderState(colour));
    }

    private static Display.BlockDisplay.BlockRenderState renderState(BlockState state) {
        return state == WHITE ? WHITE_STATE : RED_STATE;
    }

    private static boolean isPapiHead(Display.BlockDisplay display, BlockState state) {
        boolean colourState = state.is(Blocks.CONCRETE.white()) || state.is(Blocks.CONCRETE.red());
        if (!colourState) {
            return false;
        }
        Transformation transformation = transformation(display);
        if (transformation == null) {
            return false;
        }
        Vector3fc scale = transformation.scale();
        return Math.abs(scale.x() - PAPI_SCALE_X) <= PAPI_SCALE_EPSILON
                && Math.abs(scale.y() - PAPI_SCALE_Y) <= PAPI_SCALE_EPSILON
                && Math.abs(scale.z() - PAPI_SCALE_Z) <= PAPI_SCALE_EPSILON;
    }

    private static Transformation transformation(Display.BlockDisplay display) {
        try {
            return display.renderState().transformation().get(1.0f);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    /**
     * Finds the four heads belonging to this lamp and returns their local-X order.
     * Tags are not synchronised to the client, so the ordering has to be recovered
     * from the four nearby displays. i0 is the lowest local X and i3 the highest.
     */
    private static int headIndex(Display.BlockDisplay self) {
        Integer cached = HEAD_INDEX.get(self.getUUID());
        if (cached != null) {
            return cached;
        }
        int result;
        try {
            AABB area = self.getBoundingBox().inflate(5.0);
            List<Display.BlockDisplay> heads = new ArrayList<>(self.level().getEntities(
                    EntityTypeTest.forClass(Display.BlockDisplay.class),
                    area,
                    candidate -> {
                        if (candidate == self) {
                            return false;
                        }
                        Display.BlockDisplay.BlockRenderState state =
                                ((PapiBlockDisplayAccessor) candidate).mcoo$getBlockRenderState();
                        return state != null && isPapiHead(candidate, state.blockState());
                    }));
            heads.add(self);
            heads.sort(Comparator.comparingDouble(candidate -> candidate.distanceToSqr(self)));
            if (heads.size() > 4) {
                heads = new ArrayList<>(heads.subList(0, 4));
            }
            if (heads.size() < 4) {
                return 0;
            }
            heads.sort(Comparator.comparingDouble(candidate -> localX(self, candidate)));
            result = Math.max(0, Math.min(3, heads.indexOf(self)));
            HEAD_INDEX.put(self.getUUID(), result);
        } catch (RuntimeException exception) {
            result = 0;
        }
        return result;
    }

    private static double localX(Display.BlockDisplay reference, Display.BlockDisplay candidate) {
        Transformation transformation = transformation(reference);
        if (transformation == null) {
            return 0.0;
        }
        Quaternionf inverse = new Quaternionf(transformation.leftRotation()).conjugate();
        Vector3f delta = new Vector3f(
                (float) (candidate.getX() - reference.getX()),
                0.0f,
                (float) (candidate.getZ() - reference.getZ()));
        return inverse.transform(delta).x;
    }
}
