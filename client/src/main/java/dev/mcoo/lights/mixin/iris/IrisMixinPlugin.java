package dev.mcoo.lights.mixin.iris;

import java.util.List;
import java.util.Set;

import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Iris 专用 Mixin 配置的开关。
 *
 * <p>这里**只**依赖 Fabric Loader，不引用任何 {@code net.irisshaders.*} 类型：
 * 配置本身在 Iris 缺席时也会被 Mixin 读取，如果这个类静态引用 Iris，就会在
 * “没装 Iris” 的客户端上直接 {@link NoClassDefFoundError}。真正引用 Iris 的
 * Mixin / Accessor 全部在这个配置的 {@code client} 列表里，由本插件统一拒绝。</p>
 */
public final class IrisMixinPlugin implements IMixinConfigPlugin {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcoo_lights");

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
            LOGGER.info("[iris-mixin] 检测到 Iris，启用独立的 Iris 渲染阶段 Mixin 配置（{}）", mixinPackage);
        } else {
            LOGGER.info("[iris-mixin] 未安装 Iris，跳过全部 Iris Mixin（无 ClassNotFoundException / NoClassDefFoundError）");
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
        // 不需要跨配置的引用映射。
    }

    @Override
    public List<String> getMixins() {
        // 全部 Mixin 都列在 JSON 的 client 数组里。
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
