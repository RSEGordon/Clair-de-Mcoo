package dev.mcoo.irisaddon.mixin.mcoo_lights;

import java.util.List;
import java.util.Set;

import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * {@code mcoo_light_iris_addon.mcoo_lights.mixins.json} 的开关：
 * **只有同时装了 Iris 与官方 {@code mcoo_lights} 才应用**。
 *
 * <p>本类只依赖 Fabric Loader，不引用任何 {@code net.irisshaders.*} 或
 * {@code dev.mcoo.lights.*} 类型。真正的 {@code SearchlightConeIrisMixin} 列在配置的
 * {@code client} 数组里，由本插件统一拒绝。</p>
 *
 * <p>没装官方模组时：这份配置干净跳过，附加模组自己的 Block Display Bloom 仍然照常工作
 * （那是 {@code iris.mixins.json} 的事，与本配置无关）。</p>
 */
public final class McooLightsIrisMixinPlugin implements IMixinConfigPlugin {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcoo_light_iris_addon");

    private static final boolean IRIS_LOADED = isLoaded("iris");
    private static final boolean MCOO_LIGHTS_LOADED = isLoaded("mcoo_lights");

    private static boolean isLoaded(String modId) {
        try {
            return FabricLoader.getInstance().isModLoaded(modId);
        } catch (Throwable throwable) {
            return false;
        }
    }

    @Override
    public void onLoad(String mixinPackage) {
        if (IRIS_LOADED && MCOO_LIGHTS_LOADED) {
            LOGGER.info("[mcoo-lights-mixin] Iris + mcoo_lights detected, enabling searchlight hand-off ({})",
                    mixinPackage);
        } else {
            LOGGER.info("[mcoo-lights-mixin] Iris={} mcoo_lights={}, skipping official searchlight mixins "
                            + "(no ClassNotFoundException)",
                    IRIS_LOADED, MCOO_LIGHTS_LOADED);
        }
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return IRIS_LOADED && MCOO_LIGHTS_LOADED;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
        // No cross-config mapping required.
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        // no-op
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        // no-op
    }
}
