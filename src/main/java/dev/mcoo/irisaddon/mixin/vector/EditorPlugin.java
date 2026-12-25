package dev.mcoo.irisaddon.mixin.vector;

import java.util.List;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

public final class EditorPlugin implements IMixinConfigPlugin {
    public boolean shouldApplyMixin(String target, String mixin) {
        var loader = FabricLoader.getInstance();
        // Uniform slots and the Flashback menu are version-specific.
        String version = loader.getModContainer("vector3")
                .map(mod -> mod.getMetadata().getVersion().getFriendlyString()).orElse("");
        return (version.equals("1.4.1+mc26.2.r2") || version.equals("1.5.0+mc26.2.r1"))
                && loader.getModContainer("flashback").map(mod -> mod.getMetadata()
                        .getVersion().getFriendlyString().startsWith("0.43.6")).orElse(false);
    }
    public String getRefMapperConfig() { return null; }
    public List<String> getMixins() { return null; }
    public void onLoad(String pkg) {}
    public void acceptTargets(Set<String> targets, Set<String> others) {}
    public void preApply(String t, ClassNode n, String name, IMixinInfo i) {}
    public void postApply(String t, ClassNode n, String name, IMixinInfo i) {}
}
