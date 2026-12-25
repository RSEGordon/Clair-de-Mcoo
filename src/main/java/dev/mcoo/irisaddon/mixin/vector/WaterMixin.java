package dev.mcoo.irisaddon.mixin.vector;

import dev.mcoo.irisaddon.vector.EditorLights;
import ml.mypals.vectorthree.core.light.ShapeGrid;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(targets="ml.mypals.vectorthree.mc.light.BlockShapes", remap=false)
abstract class WaterMixin {
    @Shadow private static ShapeGrid full() { throw new AssertionError(); }
    @Shadow private static int intern(ShapeGrid shape, int header) { throw new AssertionError(); }

    // Reserve bit 26 outside Vector3's colour and opaque/full flags. White passes
    // through transparently in the ordinary shadow lookup.
    @Inject(method="compute", at=@At("HEAD"), cancellable=true)
    private static void clair$water(BlockState state, CallbackInfoReturnable<Integer> result) {
        if (EditorLights.waterPalette() && state.is(Blocks.WATER))
            result.setReturnValue(intern(full(), (1 << 26) | 0xffffff));
    }
}
