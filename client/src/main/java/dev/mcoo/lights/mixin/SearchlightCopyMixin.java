package dev.mcoo.lights.mixin;

import dev.mcoo.lights.client.SearchlightCopyTool;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 客户端左键手势：「灯光参数复制器」（紫水晶碎片 + 铁砧改名）对光束灯生效。
 *
 * <p>注入 {@link MultiPlayerGameMode#attack(Player, Entity)} HEAD：命中光束灯时取消原方法，
 * 服务端收不到攻击包，零副作用；没拿工具 / 没命中灯时完全放行（正常挖掘、攻击不受影响）。</p>
 *
 * <p><b>一次按下只处理一次</b>：按住左键时 {@code attack} 会每 tick 被调用，用
 * {@link SearchlightCopyTool#attackHandled()} + 每 tick 松开检测去抖，否则会连续复制/粘贴。
 * 潜行判定复用右键面板的三条件（shift / isCrouching / pose），Toggle Sneak 也算。</p>
 */
@Mixin(MultiPlayerGameMode.class)
public abstract class SearchlightCopyMixin {
    @Inject(
            method = "attack(Lnet/minecraft/world/entity/player/Player;"
                    + "Lnet/minecraft/world/entity/Entity;)V",
            at = @At("HEAD"),
            cancellable = true)
    private void mcoo$copyOrPasteSearchlight(Player player, Entity target, CallbackInfo callback) {
        if (!(player instanceof LocalPlayer localPlayer)) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null || minecraft.player != localPlayer) {
            return;
        }
        if (SearchlightCopyTool.heldTool(localPlayer) == null) {
            return;
        }
        SearchlightCopyTool.Lamp lamp = SearchlightCopyTool.findLamp(minecraft.level, target);
        if (SearchlightCopyTool.attackHandled()) {
            // 已经处理过这次按下；仍要拦下对灯的后续攻击包，但不重复复制/粘贴。
            if (lamp != null) {
                callback.cancel();
            }
            return;
        }
        // 手里拿着工具：本次按下不管点没点到灯都算用掉了，避免按住不放扫过灯时反复触发。
        SearchlightCopyTool.markAttackHandled();
        if (lamp == null) {
            return;
        }
        callback.cancel();
        boolean sneaking = localPlayer.isShiftKeyDown()
                || localPlayer.isCrouching()
                || localPlayer.getPose() == Pose.CROUCHING;
        if (sneaking) {
            SearchlightCopyTool.copy(lamp);
        } else {
            SearchlightCopyTool.paste(lamp);
        }
    }
}
