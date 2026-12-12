package dev.mcoo.irisaddon.mixin.iris;

import java.util.List;
import java.util.Set;

import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * {@code mcoo_light_iris_addon.iris.mixins.json} 的开关：**只有装了 Iris 才应用**。
 *
 * <p>本类只依赖 Fabric Loader，绝不静态引用 {@code net.irisshaders.*}：Mixin 配置在
 * “没装 Iris”的客户端上也会被读取，插件类里如果出现 Iris 类型就会直接
 * {@link NoClassDefFoundError}。真正的 Iris 强类型 Mixin / Accessor 全部列在该配置的
 * {@code client} 数组里，由本插件统一拒绝。</p>
 *
 * <p>没装 Iris 时：整份配置干净跳过，零报错、零类加载，附加模组的其余部分（例如
 * Block Display Bloom 的候选队列）保持休眠。</p>
 */
public final class IrisOnlyMixinPlugin implements IMixinConfigPlugin {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcoo_light_iris_addon");

    private static final boolean IRIS_LOADED = detectIris();

    private static boolean detectIris() {
        try {
            return FabricLoader.getInstance().isModLoaded("iris");
        } catch (Throwable throwable) {
            return false;
        }
    }

    @Override
    public void onLoad(String mixinPackage) {
        if (IRIS_LOADED) {
            LOGGER.info("[iris-mixin] Iris detected, enabling Iris stage mixins ({})", mixinPackage);
        } else {
            LOGGER.info("[iris-mixin] Iris not installed, skipping all Iris mixins (no ClassNotFoundException)");
        }
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return IRIS_LOADED;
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
