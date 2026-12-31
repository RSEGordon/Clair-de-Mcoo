package dev.mcoo.irisaddon.ui;

import dev.hiore.adapter262.HiOreScreenRegistry;
import dev.hiore.components.IconKey;
import dev.hiore.components.LiteralText;
import dev.mcoo.irisaddon.McooLightIrisAddon;
import java.util.LinkedHashMap;
import java.util.Map;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;

/** The hub and switcher use the same Fabric id for each entry in the shared panel. */
public final class IrisAddonModSwitcher {
    public static final String SCREEN_ID = McooLightIrisAddon.MOD_ID;
    /** 排在 Mcoo Lights（100）之后，保持 Mcoo 系列相邻。 */
    private static final int PRIORITY = 110;
    record Brand(String id, String name, IconKey icon) {}
    static final Brand CLAIR = new Brand(SCREEN_ID, "Clair de Mcoo", IrisAddonPanelIcons.RADIANCE);
    private static final Map<String, Brand> BRANDS = new LinkedHashMap<>();

    private static boolean registered;

    private IrisAddonModSwitcher() {
    }

    static Brand brand(String id) {
        return BRANDS.getOrDefault(id, CLAIR);
    }

    public static IconKey hubIcon(String id) {
        if (SCREEN_ID.equals(id)) return IrisAddonPanelIcons.HUB_LOGO;
        Brand brand = BRANDS.get(id);
        return brand == null ? null : brand.icon();
    }

    private static void registerScreen(Brand brand, String title) {
        String id = brand.id();
        HiOreScreenRegistry.register(new HiOreScreenRegistry.Entry(
                id, new LiteralText(title), brand.icon(), id + ":assets/" + id + "/icon.png",
                PRIORITY + BRANDS.size(), HiOreBridge::available, () -> IrisAddonPanelUi.open(id)));
        BRANDS.put(id, brand);
    }

    /** HiOre 1.x only has the drawer. Resolve the optional 2.0 entry before laying out the rail. */
    static Runnable hubAction() {
        try {
            var open = Class.forName("dev.hiore.adapter262.HiOreModHubScreen").getMethod("open", Screen.class);
            return () -> {
                Screen parent = Minecraft.getInstance().level == null ? new TitleScreen() : null;
                try {
                    open.invoke(null, parent);
                } catch (ReflectiveOperationException | LinkageError failure) {
                    McooLightIrisAddon.LOGGER.warn("HiOre 模组中心打开失败", failure);
                }
            };
        } catch (ClassNotFoundException | NoSuchMethodException legacy) {
            return null;
        } catch (LinkageError failure) {
            McooLightIrisAddon.LOGGER.warn("HiOre 模组中心不可用，保留切换模组入口", failure);
            return null;
        }
    }

    /** 客户端 init 调用一次；失败只记日志，不影响面板/渲染的其它功能。 */
    public static void register() {
        if (registered || !HiOreBridge.available()) {
            return;
        }
        try {
            IrisAddonPanelIcons.ensureRegistered();
            registerScreen(CLAIR, CLAIR.name());
            registered = true;
            // Inspect the provider only. Construct extension pages lazily when the panel opens.
            for (var entry : FabricLoader.getInstance().getEntrypointContainers("clair:panel", ClairPanelExtension.class)) {
                var provider = entry.getProvider();
                String id = provider.getMetadata().getId();
                if (BRANDS.containsKey(id) || provider.findPath("assets/" + id + "/ui/brand.svg").isEmpty()) continue;
                try {
                    String title = provider.getMetadata().getName();
                    String prefix = CLAIR.name() + ": ";
                    String name = title.startsWith(prefix) ? title.substring(prefix.length()) : title;
                    registerScreen(new Brand(id, name, IrisAddonPanelIcons.extensionIcon(id + ":brand")), title);
                } catch (RuntimeException | LinkageError failure) {
                    McooLightIrisAddon.LOGGER.warn("HiOre 附属入口注册失败 {}", id, failure);
                }
            }
            try {
                var register = Class.forName("dev.hiore.adapter262.HiOreModCatalog")
                        .getMethod("registerLauncher", String.class, Runnable.class);
                for (String id : BRANDS.keySet()) {
                    register.invoke(null, id, (Runnable) () -> IrisAddonPanelUi.open(id));
                }
            } catch (ClassNotFoundException | NoSuchMethodException legacy) {
                // HiOre 1.x exposes the drawer only.
            } catch (ReflectiveOperationException | LinkageError failure) {
                McooLightIrisAddon.LOGGER.warn("HiOre 聚合页入口注册失败，保留抽屉入口", failure);
            }
            McooLightIrisAddon.LOGGER.info("HiOre 跨模组切换条目已注册：{}（priority={}）", SCREEN_ID, PRIORITY);
        } catch (Throwable throwable) {
            McooLightIrisAddon.LOGGER.warn("HiOre 跨模组切换条目注册失败（不影响其它功能）", throwable);
        }
    }
}
