package dev.mcoo.irisaddon.mixin.flyme;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.flymetothemcoo.adapter262.client.render.ProxyModelRenderer;
import dev.mcoo.irisaddon.EntityModelShadowPass;
import dev.mcoo.irisaddon.FlyMeLightBridge;
import dev.mcoo.irisaddon.IrisAddonConfig;
import dev.mcoo.irisaddon.IrisCompat;
import dev.mcoo.irisaddon.IrisStageHooks;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 追踪当前正在渲染灯光的 {@code flymetothemcoo} 载具根实体 ID，并在满帧率渲染阶段采集
 * 平滑插值的翼尖涡流轨迹点。
 *
 * <p>高速飞行时，飞机代理实体与机舱内飞行员的 tick 碰撞箱可能领先/滞后于平滑插值的机头模型，
 * 若不把发光源自身（及其乘客）从 {@code BeamEntityOccluder} 中精确排除，机身碰撞箱会以 20Hz
 * 跳进机头着陆灯锥内导致前灯光束剧烈闪烁。</p>
 */
@Mixin(value = ProxyModelRenderer.class, remap = false)
public abstract class ProxyModelRendererIrisMixin {
    @Inject(method = "submit(Ldev/flymetothemcoo/adapter262/client/render/ProxyModelRenderer$ProxyRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At("HEAD"), require = 0)
    private void mcooIris$beginVehicle(ProxyModelRenderer.ProxyRenderState<?> state, PoseStack poseStack,
                                       SubmitNodeCollector collector, CameraRenderState cameraState,
                                       CallbackInfo ci) {
        if (EntityModelShadowPass.isExtractingShadow()) {
            return;
        }
        FlyMeLightBridge.setCurrentVehicle(state != null ? state.entity : null,
                state != null ? state.proxyState : null);
        if (state != null && state.proxy && poseStack != null
                && IrisStageHooks.isInWorldRender()
                && !IrisCompat.shadowPass()
                && IrisCompat.shadersActive()
                && IrisAddonConfig.flymeEnabled()) {
            if (FlyMeLightBridge.isCurrentVehicleGround()) {
                if (IrisAddonConfig.flymeGroundEffectsEnabled()
                        || IrisAddonConfig.flymeTaillightTrailEnabled()) {
                    FlyMeLightBridge.beginGroundWheels(state, poseStack,
                            cameraState != null ? cameraState.pos : null);
                }
            } else if (IrisAddonConfig.flymeTrailEnabled() || IrisAddonConfig.flymeJetFlameEnabled()) {
                FlyMeLightBridge.beginNozzles(state);
            }
        }
    }

    @Inject(method = "submit(Ldev/flymetothemcoo/adapter262/client/render/ProxyModelRenderer$ProxyRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At("RETURN"), require = 0)
    private void mcooIris$endVehicle(ProxyModelRenderer.ProxyRenderState<?> state, PoseStack poseStack,
                                     SubmitNodeCollector collector, CameraRenderState cameraState,
                                     CallbackInfo ci) {
        if (EntityModelShadowPass.isExtractingShadow()) {
            return;
        }
        if (FlyMeLightBridge.isCurrentVehicleGround()) {
            if (state != null && state.proxy && poseStack != null
                    && IrisStageHooks.isInWorldRender()
                    && !IrisCompat.shadowPass()
                    && IrisCompat.shadersActive()
                    && IrisAddonConfig.flymeEnabled()
                    && (IrisAddonConfig.flymeGroundEffectsEnabled()
                            || IrisAddonConfig.flymeTaillightTrailEnabled())) {
                FlyMeLightBridge.sampleGroundEffects(state, poseStack);
            }
        } else {
            FlyMeLightBridge.finishNozzles(state, poseStack);
        }
        FlyMeLightBridge.setCurrentVehicle(null, null);
    }
}
