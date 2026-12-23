package dev.mcoo.irisaddon.mixin.flyme;

import java.util.List;
import java.util.Set;

import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * {@code clair_de_mcoo.flymetothemcoo.mixins.json} 的开关：
 * <b>只有同时装了 Iris 与 {@code flymetothemcoo} 才应用</b>。
 *
 * <p>本类只依赖 Fabric Loader，不引用任何 {@code net.irisshaders.*} 或
 * {@code dev.flymetothemcoo.*} 类型。真正的 {@code GlowRenderTypesIrisMixin} /
 * {@code VehicleLightIrisMixin} 列在配置的 {@code client} 数组里，由本插件统一拒绝。</p>
 *
 * <p>没装飞机模组时：这份配置干净跳过，附加模组的探照灯光束与 Block Display Bloom
 * 仍然照常工作（那是另外两份配置的事）；飞机灯保持 100% 原样。</p>
 */
public final class FlyMeIrisMixinPlugin implements IMixinConfigPlugin {
    private static final Logger LOGGER = LoggerFactory.getLogger("Clair de Mcoo");

    private static final boolean IRIS_LOADED = isLoaded("iris");
    private static final boolean FLYME_LOADED = isLoaded("flymetothemcoo");

    private static boolean isLoaded(String modId) {
        try {
            return FabricLoader.getInstance().isModLoaded(modId);
        } catch (Throwable throwable) {
            return false;
        }
    }

    @Override
    public void onLoad(String mixinPackage) {
        if (IRIS_LOADED && FLYME_LOADED) {
            LOGGER.info("[mcoo-flyme-mixin] Iris + flymetothemcoo detected, enabling plane light hand-off ({})",
                    mixinPackage);
        } else {
            LOGGER.info("[mcoo-flyme-mixin] Iris={} flymetothemcoo={}, skipping plane light mixins "
                            + "(no ClassNotFoundException)",
                    IRIS_LOADED, FLYME_LOADED);
        }
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (!IRIS_LOADED || !FLYME_LOADED) {
            return false;
        }
        if (mixinClassName != null && (mixinClassName.endsWith("VehicleGroundEffectsIrisMixin")
                || mixinClassName.endsWith("VehicleUnderglowIrisMixin")
                || mixinClassName.endsWith("WingWakeIrisMixin"))) {
            // 仅当目标类存在于当前 flymetothemcoo 版本时才应用，兼容旧版
            String res = targetClassName.replace('.', '/') + ".class";
            return FlyMeIrisMixinPlugin.class.getClassLoader().getResource(res) != null;
        }
        return true;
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
