package dev.mcoo.irisaddon.mixin.vector;

import dev.mcoo.irisaddon.vector.EditorLights;
import ml.mypals.vectorthree.core.light.ShapeGrid;
import ml.mypals.vectorthree.core.light.VoxelLayout;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(targets="ml.mypals.vectorthree.mc.light.BlockShapes", remap=false)
abstract class WaterMixin {
    @Shadow private static ShapeGrid model(BlockState state, boolean holes) { throw new AssertionError(); }
    @Shadow private static ShapeGrid full() { throw new AssertionError(); }
    @Shadow private static int intern(ShapeGrid shape, int header) { throw new AssertionError(); }

    // Reserve bit 26 outside Vector3's colour and opaque/full flags. White passes
    // through transparently in the ordinary shadow lookup.
    @Inject(method="compute", at=@At("HEAD"), cancellable=true)
    private static void clair$water(BlockState state, CallbackInfoReturnable<Integer> result) {
        // Empty collision boxes do not make a kelp leaf transparent. Keep its
        // alpha-tested mesh and its water medium independent in the same cell.
        if (EditorLights.plantPalette() && (state.is(Blocks.KELP) || state.is(Blocks.KELP_PLANT)
                || state.is(Blocks.SEAGRASS) || state.is(Blocks.TALL_SEAGRASS))) {
            result.setReturnValue(intern(model(state, true), (1 << 26) | VoxelLayout.SHAPE_OPAQUE));
        } else if (EditorLights.waterPalette() && state.is(Blocks.WATER))
            result.setReturnValue(intern(full(), (1 << 26) | 0xffffff));
    }
}
