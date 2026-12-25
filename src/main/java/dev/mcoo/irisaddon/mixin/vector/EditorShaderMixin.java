package dev.mcoo.irisaddon.mixin.vector;

import com.mojang.blaze3d.shaders.ShaderType;
import dev.mcoo.irisaddon.vector.EditorShaders;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ShaderManager.class)
abstract class EditorShaderMixin {
    @Inject(method="getShader", at=@At("RETURN"), cancellable=true)
    private void clair$shader(Identifier id, ShaderType type, CallbackInfoReturnable<String> cir) {
        if (type != ShaderType.FRAGMENT || !"vector3".equals(id.getNamespace())) return;
        String pass = switch (id.getPath()) {
            case "post/light_shadow" -> "shadow";
            case "post/light_surface" -> "surface";
            case "post/light_visibility" -> "visibility";
            case "post/light_volume" -> "volume";
            default -> null;
        };
        if (pass == null) return;
        String source = cir.getReturnValue();
        if (source == null) return;
        String patched = EditorShaders.patch(pass, source);
        if (patched == source) org.slf4j.LoggerFactory.getLogger("Clair").warn("Unknown Vector3 lighting shader, keeping original");
        else {
            org.slf4j.LoggerFactory.getLogger("Clair").info("Installed Vector3 {} kernel", pass);
            cir.setReturnValue(patched);
        }
    }
}
