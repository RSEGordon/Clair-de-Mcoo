package dev.mcoo.irisaddon.mixin.iris;

import dev.mcoo.irisaddon.GpuVoxelGrid;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
abstract class VoxelChangesMixin {
    @Inject(method = "setBlocksDirty", at = @At("TAIL"))
    private void mcoo$dirty(BlockPos pos, BlockState oldState, BlockState state, CallbackInfo ci) {
        if (oldState != state) GpuVoxelGrid.dirtyBlock((ClientLevel)(Object)this, pos);
    }

    @Inject(method = "sendBlockUpdated", at = @At("TAIL"))
    private void mcoo$update(BlockPos pos, BlockState oldState, BlockState state, int flags, CallbackInfo ci) {
        if (oldState != state) GpuVoxelGrid.dirtyBlock((ClientLevel)(Object)this, pos);
    }

    @Inject(method = "onChunkLoaded", at = @At("TAIL"))
    private void mcoo$load(ChunkPos pos, CallbackInfo ci) {
        GpuVoxelGrid.dirtyChunk((ClientLevel)(Object)this, pos.x(), pos.z());
    }

    @Inject(method = "unload", at = @At("TAIL"))
    private void mcoo$unload(LevelChunk chunk, CallbackInfo ci) {
        ChunkPos pos = chunk.getPos();
        GpuVoxelGrid.dirtyChunk((ClientLevel)(Object)this, pos.x(), pos.z());
    }
}
