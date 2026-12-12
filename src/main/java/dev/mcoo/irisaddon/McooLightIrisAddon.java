package dev.mcoo.irisaddon;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Mcoo Light Iris Addon —— 纯客户端、**只在 Iris 光影开启时**接管的渲染增强附加模组。
 *
 * <p>设计目标（Round 1 架构升级）：</p>
 * <ul>
 *   <li>玩家保留官方未改动的 {@code mcoo-lights-client} 与 {@code flymetothemcoo}，
 *       只把本 JAR 放进 {@code mods/}；</li>
 *   <li>没装 Iris / 没开光影时，本模组<b>完全不介入</b>，原模组行为 100% 保持原样；</li>
 *   <li>所有对 Iris 的耦合都放在两套条件 Mixin 配置里（{@code IrisOnlyMixinPlugin} /
 *       {@code McooLightsIrisMixinPlugin}），依赖全部是 {@code compileOnly} + {@code suggests}。</li>
 * </ul>
 *
 * <p>本类的 {@code onInitializeClient()} 只做两件事：加载/生成配置、打印一行加载日志。
 * 真正的渲染接管发生在两个 Mixin 配置里，后者由 Fabric Loader 依据 mod 列表决定是否应用。</p>
 */
public final class McooLightIrisAddon implements ClientModInitializer {
    public static final String MOD_ID = "mcoo_light_iris_addon";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitializeClient() {
        IrisAddonConfig.load();
        LOGGER.info("Mcoo Light Iris Addon 已加载：iris={} mcoo_lights={} flymetothemcoo={} hiore={}；"
                        + "仅当 Iris 光影开启时接管渲染",
                loaded("iris"), loaded("mcoo_lights"), loaded("flymetothemcoo"), loaded("hiore"));
        if (!IrisCompat.available()) {
            LOGGER.info("未检测到 Iris API：全部 Iris 接管代码保持休眠，原模组行为 100% 不变");
        }
    }

    private static boolean loaded(String modId) {
        try {
            return FabricLoader.getInstance().isModLoaded(modId);
        } catch (Throwable throwable) {
            return false;
        }
    }
}
