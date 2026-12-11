package dev.mcoo.lights.mixin;

import dev.mcoo.lights.client.BeamConfigStore;
import dev.mcoo.lights.client.BeamOcclusion;
import dev.mcoo.lights.client.SearchlightCopyTool;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 客户端每 tick 的探照灯后台入口：光束配置残留清理 + 光柱方块遮挡。
 *
 * <p>本模组不依赖 Fabric API（client/AGENTS.md 铁律一），所以 tick 事件不用
 * {@code ClientTickEvents}，而是注入 {@link Minecraft#tick()} 的 TAIL。节流（清理每 3 秒、
 * 遮挡每 4 tick）和真正的逻辑分别在 {@link BeamConfigStore#tick} / {@link BeamOcclusion#tick}，
 * 这里只做转发。L 键面板在 {@code KeyboardHandlerMixin} 里拦截按键，不走 tick。</p>
 */
@Mixin(Minecraft.class)
public abstract class MinecraftTickMixin {
    @Inject(method = "tick()V", at = @At("TAIL"))
    private void mcoo$tickBeamBackground(CallbackInfo callback) {
        Minecraft minecraft = Minecraft.getInstance();
        BeamConfigStore.tick(minecraft);
        BeamOcclusion.tick(minecraft);
        SearchlightCopyTool.tick(minecraft);
    }
}
