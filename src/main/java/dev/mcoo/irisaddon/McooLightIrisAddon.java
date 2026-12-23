package dev.mcoo.irisaddon;

import dev.mcoo.irisaddon.ui.HiOreBridge;
import dev.mcoo.irisaddon.ui.IrisAddonKeys;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Clair de Mcoo —— 纯客户端、**只在 Iris 光影开启时**接管的渲染增强附加模组。
 *
 * <p>设计目标（Round 1 架构升级）：</p>
 * <ul>
 *   <li>玩家保留官方未改动的 {@code mcoo-lights-client} 与 {@code flymetothemcoo}，
 *       只把本 JAR 放进 {@code mods/}；</li>
 *   <li>没装 Iris / 没开光影时，本模组<b>完全不介入</b>，原模组行为 100% 保持原样；</li>
 *   <li>所有对 Iris 的耦合都放在两套条件 Mixin 配置里（{@code IrisOnlyMixinPlugin} /
 *       {@code McooLightsIrisMixinPlugin}），依赖全部是 {@code compileOnly} + {@code suggests}。</li>
 *   <li><b>HiOre 面板是可选 UI</b>：直接引用 {@code dev.hiore.*} 的类（Java 25 / class 69）
 *       只由反射加载；未安装 HiOre 或版本过旧时跳过注册，渲染功能完全不受影响。</li>
 * </ul>
 *
 * <p>本类的 {@code onInitializeClient()} 负责：加载/生成配置、初始化可选的按键绑定、
 * 在 HiOre 可用时通过反射注册跨模组面板、打印加载日志。真正的渲染接管发生在条件 Mixin 配置里，
 * 由 Fabric Loader 依据 mod 列表决定是否应用。</p>
 */
public final class McooLightIrisAddon implements ClientModInitializer {
    public static final String MOD_ID = "clair_de_mcoo";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitializeClient() {
        IrisAddonConfig.load();
        IrisAddonKeys.init();
        registerHiOrePanel();
        if (loaded("iris") && loaded("flymetothemcoo")) {
            FlyMeExhaustApiBridge.registerIfAvailable();
            FlyMeSmokeApiBridge.registerIfAvailable();
        }
        LOGGER.info("Clair de Mcoo 已加载：iris={} mcoo_lights={} flymetothemcoo={} hiore={}；"
                        + "仅当 Iris 光影开启时接管渲染",
                loaded("iris"), loaded("mcoo_lights"), loaded("flymetothemcoo"), loaded("hiore"));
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
