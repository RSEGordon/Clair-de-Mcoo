package dev.mcoo.lights.mixin;

import dev.mcoo.lights.McooLightsClient;
import dev.mcoo.lights.ui.SearchlightUi;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.EntityHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 客户端右键探照灯的交互箱 → 打开 HiOre 面板（不发交互包，服务端不会同时跑原生交互）。
 *
 * <p>潜行右键放行：那是数据包的回收路径。判定要同时看"按键"和"姿态"——
 * 只写 `isShiftKeyDown()` 会漏掉"切换潜行（Toggle Sneak）"和部分输入通道下的蹲姿，
 * 结果玩家蹲着点灯却弹出面板、回收不了（2026-12-10 修）。没装 HiOre 时也放行。</p>
 */
@Mixin(MultiPlayerGameMode.class)
public abstract class SearchlightPanelMixin {
    @Inject(
            method = "interact(Lnet/minecraft/world/entity/player/Player;"
                    + "Lnet/minecraft/world/entity/Entity;"
                    + "Lnet/minecraft/world/phys/EntityHitResult;"
                    + "Lnet/minecraft/world/InteractionHand;)Lnet/minecraft/world/InteractionResult;",
            at = @At("HEAD"),
            cancellable = true)
    private void mcoo$openSearchlightPanel(Player player, Entity entity, EntityHitResult hit,
                                           InteractionHand hand,
                                           CallbackInfoReturnable<InteractionResult> callback) {
        if (!(player instanceof LocalPlayer localPlayer)) {
            return;
        }
        boolean sneaking = localPlayer.isShiftKeyDown()
                || localPlayer.isCrouching()
                || localPlayer.getPose() == Pose.CROUCHING;
        if (SearchlightUi.isSearchlightBox(entity)) {
            McooLightsClient.LOGGER.debug("右键探照灯箱 shift={} crouching={} pose={} -> {}",
                    localPlayer.isShiftKeyDown(), localPlayer.isCrouching(), localPlayer.getPose(),
                    sneaking ? "放行（数据包回收）" : "开面板");
        }
        if (sneaking) {
            return;
        }
        if (!SearchlightUi.available() || !SearchlightUi.isSearchlightBox(entity)) {
            return;
        }
        SearchlightUi.open(entity.getId());
        callback.setReturnValue(InteractionResult.SUCCESS);
    }
}
