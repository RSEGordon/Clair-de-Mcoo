package dev.mcoo.lights.mixin;

import dev.mcoo.lights.client.McooLightsKeys;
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
 * 把本模组的 {@link McooLightsKeys#OPEN_RENDER_PANEL} 并进原版 {@code Options.keyMappings}。
 *
 * <p>原版按键绑定列表是 {@code Options} 构造时写死的数组，改键界面/存档只认这个数组里的成员。
 * 注入 {@code Options.load()} 的 HEAD：这时 {@code keyMappings} 已建好、还没逐项读取 options.txt 里的
 * {@code key_*}，所以自定义按键既能显示在按键绑定界面，也能读回玩家改过的键位。</p>
 *
 * <p>与 Fabric API 的 {@code OptionsMixin}（同样在 {@code load()} HEAD 追加模组按键）可以共存：
 * 两边都只是把各自按键追加到当前数组，互不删除。重复调用时本类按对象身份去重。</p>
 */
@Mixin(Options.class)
public abstract class OptionsMixin {
    @Shadow
    @Final
    @Mutable
    public KeyMapping[] keyMappings;

    @Inject(method = "load()V", at = @At("HEAD"))
    private void mcoo$registerKeyMappings(CallbackInfo callback) {
        KeyMapping mapping = McooLightsKeys.OPEN_RENDER_PANEL;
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
