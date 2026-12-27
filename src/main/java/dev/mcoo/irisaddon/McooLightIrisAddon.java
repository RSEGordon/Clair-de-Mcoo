package dev.mcoo.irisaddon;

import dev.mcoo.irisaddon.ui.HiOreBridge;
import dev.mcoo.irisaddon.ui.IrisAddonKeys;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class McooLightIrisAddon implements ClientModInitializer {
    public static final String MOD_ID = "clair_de_mcoo";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitializeClient() {
        IrisAddonConfig.installExtensions(ClairExtensions.ALL);
        IrisAddonConfig.load();
        ClairExtensions.ALL.forEach(ClairExtension::initialize);
        IrisAddonKeys.init();
        registerHiOrePanel();
        LOGGER.info("Clair de Mcoo 已加载，iris={} mcoo_lights={} hiore={} 扩展数={}",
                loaded("iris"), loaded("mcoo_lights"), loaded("hiore"), ClairExtensions.ALL.size());
        if (!IrisCompat.available()) {
            LOGGER.info("未检测到 Iris API：全部 Iris 接管代码保持休眠，原模组行为 100% 不变");
        }
    }

    /**
     * HiOre 注册必须经反射：{@code IrisAddonModSwitcher} 直接引用 class 69 的 HiOre 类型，
     * 未安装 HiOre 的 JVM 不应加载该类的常量池。注册失败只降级，不影响渲染。
     */
    private static void registerHiOrePanel() {
        if (!HiOreBridge.available()) {
            return;
        }
        try {
            Class<?> type = Class.forName("dev.mcoo.irisaddon.ui.IrisAddonModSwitcher");
            type.getMethod("register").invoke(null);
        } catch (Throwable throwable) {
            LOGGER.warn("HiOre 配置面板注册失败（渲染功能不受影响）", throwable);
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
