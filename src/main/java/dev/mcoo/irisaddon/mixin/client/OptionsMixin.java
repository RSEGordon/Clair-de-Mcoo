package dev.mcoo.irisaddon.mixin.client;

import dev.mcoo.irisaddon.ui.IrisAddonKeys;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Options;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;

/**
 * 把 {@link IrisAddonKeys#OPEN_PANEL} 并进原版 {@code Options.keyMappings}。
 *
 * <p>原版按键绑定列表在 {@code Options} 构造时写死；Fabric API 的按键注册也走同一入口，
 * 但本模组不把 Fabric API 作为硬依赖，所以用常驻 Mixin 自己追加。注入
 * {@code Options.load()} 的 HEAD：此时数组已建好、尚未读取 options.txt 的 {@code key_*}，
 * 自定义按键既能显示在按键设置里，也能读回玩家自己绑定的快捷键。按对象身份去重，
 * 与其它模组/Fabric API 的追加逻辑可以共存。</p>
 */
@Mixin(Options.class)
public abstract class OptionsMixin {
    @Shadow
    @Final
    @Mutable
    public KeyMapping[] keyMappings;

    @Inject(method = "load()V", at = @At("HEAD"))
    private void mcooIrisAddon$registerKeyMappings(CallbackInfo callback) {
        KeyMapping mapping = IrisAddonKeys.OPEN_PANEL;
        for (KeyMapping existing : this.keyMappings) {
            if (existing == mapping) {
                return;
            }
        }
        KeyMapping[] extended = Arrays.copyOf(this.keyMappings, this.keyMappings.length + 1);
        extended[extended.length - 1] = mapping;
        this.keyMappings = extended;
    }
}
