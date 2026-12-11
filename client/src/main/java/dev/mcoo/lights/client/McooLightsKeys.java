package dev.mcoo.lights.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.mcoo.lights.McooLightsClient;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;

/**
 * 本模组的原版按键绑定。
 *
 * <p>默认 {@code L} 打开「客户端渲染」面板。按键用原版 {@link KeyMapping} 注册
 * （默认显示在「选项 → 控制 → 按键绑定」的 Mcoo Lights 分类里、可改键、随 options.txt 保存），
 * 但**不依赖 Fabric API**：{@code KeyMapping} 构造时自动进原版 {@code ALL}/{@code MAP}，
 * 再由 {@code OptionsMixin} 在 {@code Options.load()} 头部把它并进 {@code Options.keyMappings}
 * （Fabric API 的 KeyMappingHelper 也是在同一位置做同一件事）。</p>
 *
 * <p>本类必须在 {@code Options} 构造之前初始化（{@link McooLightsClient#onInitializeClient()} 里
 * 调 {@link #init()}），否则按键不会进入按键绑定列表。</p>
 */
public final class McooLightsKeys {
    /** 自定义分类：按键绑定界面里的「Mcoo Lights」。 */
    private static final KeyMapping.Category CATEGORY =
            KeyMapping.Category.register(Identifier.fromNamespaceAndPath(McooLightsClient.MOD_ID, "client"));
    /** 默认快捷键 L：打开客户端渲染面板。 */
    public static final KeyMapping OPEN_RENDER_PANEL = new KeyMapping(
            "key.mcoo_lights.open_render_panel", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_L, CATEGORY);

    private McooLightsKeys() {
    }

    /** 触发本类静态初始化（注册分类 + 按键）。 */
    public static void init() {
        // 静态字段本身就是注册动作，这里只负责让类初始化。
    }
}
