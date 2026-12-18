package dev.mcoo.irisaddon.ui;

import com.mojang.blaze3d.platform.InputConstants;
import dev.mcoo.irisaddon.McooLightIrisAddon;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;

/**
 * 本模组唯一的按键绑定：打开 Clair de Mcoo 面板。
 *
 * <p>默认值故意是 {@link InputConstants#UNKNOWN}（未绑定），避免与 Mcoo Lights /
 * Fly Me to the Mcoo 的 {@code L} 键及 Iris 的 {@code K}/{@code R}/{@code I} 冲突。
 * 玩家既可以从任意 Mcoo 面板左上角汉堡抽屉切换过来，也可以自己在「按键设置」里绑定快捷键。</p>
 *
 * <p>该按键通过常驻的 {@code OptionsMixin} 加入原版按键列表，并由
 * {@code KeyboardHandlerMixin} 在按键进入原版逻辑前截获。</p>
 */
public final class IrisAddonKeys {
    private static final KeyMapping.Category CATEGORY = KeyMapping.Category.register(
            Identifier.fromNamespaceAndPath(McooLightIrisAddon.MOD_ID, "client"));

    public static final KeyMapping OPEN_PANEL = new KeyMapping(
            "key.mcoo_light_iris_addon.open_panel",
            InputConstants.Type.KEYSYM,
            InputConstants.UNKNOWN.getValue(),
            CATEGORY);

    private IrisAddonKeys() {
    }

    /** 触发静态初始化；Fabric 客户端初始化时调用一次。 */
    public static void init() {
        // KeyMapping 构造器会把自己登记进原版 KeyMapping.ALL；真正的 options 列表由 OptionsMixin 追加。
    }
}
