package dev.mcoo.irisaddon.mixin.iris;

import dev.mcoo.irisaddon.ConeOcclusion2D;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 每 tick 驱动 {@link ConeOcclusion2D} 的错峰更新（每 tick 最多 4 盏灯，含软时间预算）。
 *
 * <p>放进独立的 Iris 配置：没装 Iris 时这个 Mixin 根本不会应用，也就不会有人跑射线。
 * 装了 Iris 但没开光影时，{@link ConeOcclusion2D#tick(Minecraft)} 内部第一行就返回，
 * 原模组行为 100% 不变。</p>
 */
@Mixin(Minecraft.class)
public abstract class MinecraftTickIrisMixin {
    @Inject(method = "tick()V", at = @At("TAIL"), require = 0)
    private void mcooIris$tickConeOcclusion(CallbackInfo callbackInfo) {
        ConeOcclusion2D.tick(Minecraft.getInstance());
    }
}
