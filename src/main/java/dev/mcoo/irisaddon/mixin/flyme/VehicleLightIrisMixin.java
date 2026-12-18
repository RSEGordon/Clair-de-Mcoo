package dev.mcoo.irisaddon.mixin.flyme;

import dev.flymetothemcoo.adapter262.client.render.bbmodel.BBBone;
import dev.flymetothemcoo.adapter262.client.render.bbmodel.BBFaceContainer;
import dev.flymetothemcoo.adapter262.client.render.bbmodel.BBModel;
import dev.flymetothemcoo.adapter262.client.render.bbmodel.LodSelection;
import dev.flymetothemcoo.adapter262.client.render.bbmodel.ModelPartContext;
import dev.flymetothemcoo.adapter262.client.render.bbmodel.ModelPartRenderHandler;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.mcoo.irisaddon.EntityModelShadowPass;
import dev.mcoo.irisaddon.FlyMeLightBridge;
import dev.mcoo.irisaddon.IrisAddonConfig;
import dev.mcoo.irisaddon.IrisCompat;
import dev.mcoo.irisaddon.IrisLampFaceCollector;
import dev.mcoo.irisaddon.IrisPointLightCollector;
import dev.mcoo.irisaddon.IrisStageHooks;
import dev.mcoo.irisaddon.VolumetricBeamCollector;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 挂钩 {@code flymetothemcoo} 的 {@code VehicleLightRenderer$LightPass}（内部类，包私有）。
 *
 * <h2>反查确认的精确签名（26.35.67+26.2 字节码）</h2>
 * <pre>
 *   private void renderLampFaces(BBFaceContainer, Matrix4f pose, float r, float g, float b, float brightness)
 *   private void submitFlare(Matrix4f pose, Vector3f localPos, float[] axis,
 *                            float flareWidth, float flareHeight, float r, float g, float b, float brightness)
 *   private void submitBeam(Matrix4f pose, Vector3f localPos, float[] axis,
 *                           float beamLength, float beamDiameter, float r, float g, float b, float brightness)
 * </pre>
 * <p>{@code pose} 是“模型局部 → 相机相对”矩阵；{@code axis} 是局部空间朝向；
 * {@code beamLength} / {@code beamDiameter} / {@code flareWidth} / {@code flareHeight} 都是模型局部单位
 * （由 pose 的缩放带到世界）。</p>
 *
 * <h2>接管策略</h2>
 * <ul>
 *   <li>{@code !IrisCompat.shadersActive()} → <b>完全不介入</b>（无光影时 flymetothemcoo 100% 原样）；</li>
 *   <li>{@code IrisCompat.shadowPass()} → cancel，飞机灯光绝不污染阴影贴图；</li>
 *   <li>光影下且 {@code flyme.enabled} 与阶段钩子就绪 → 登记本模组候选后 cancel：</li>
 *   <li>① 光束 → {@link VolumetricBeamCollector}（GPU 3D 体素 DDA 阴影 + 延迟光斑伪照亮）；</li>
 *   <li>② 光晕 → {@link IrisPointLightCollector}（9 点小圆盘深度可见性，消灭半月形硬边）；</li>
 *   <li>③ 灯罩面 → {@link IrisLampFaceCollector}（自发光面 + HDR Bloom）。</li>
 * </ul>
 * <p>任何一步抛异常都只记录一次并<b>放行原版</b>，绝不把飞机渲染打断。</p>
 */
@Mixin(targets = "dev.flymetothemcoo.adapter262.client.render.VehicleLightRenderer$LightPass", remap = false)
public abstract class VehicleLightIrisMixin {
    private static final Logger LOGGER = LoggerFactory.getLogger("Clair de Mcoo");

    private static boolean mcooIris$flareErrorLogged;
    private static boolean mcooIris$beamErrorLogged;
    private static boolean mcooIris$lampErrorLogged;

    private static boolean mcooIris$intercept() {
        return IrisStageHooks.isInWorldRender()
                && IrisCompat.shadersActive()
                && IrisAddonConfig.flymeEnabled()
                && VolumetricBeamCollector.stageReady()
                && IrisPointLightCollector.stageReady()
                && IrisLampFaceCollector.stageReady();
    }

    @Inject(method = "onFaceContainer", at = @At("HEAD"), require = 0)
    private void mcooIris$beginFaceContainer(BBModel model, BBFaceContainer container, PoseStack poseStack,
                                             float partialTick, LodSelection selection,
                                             ModelPartContext context, ModelPartRenderHandler parts,
                                             CallbackInfo callbackInfo) {
        FlyMeLightBridge.setCurrentObjectName(container != null ? container.getName() : null);
    }

    @Inject(method = "onFaceContainer", at = @At("RETURN"), require = 0)
    private void mcooIris$endFaceContainer(BBModel model, BBFaceContainer container, PoseStack poseStack,
                                           float partialTick, LodSelection selection,
                                           ModelPartContext context, ModelPartRenderHandler parts,
                                           CallbackInfo callbackInfo) {
        FlyMeLightBridge.setCurrentObjectName(null);
    }

    @Inject(method = "onBone", at = @At("HEAD"), require = 0)
    private void mcooIris$beginBone(BBModel model, BBBone bone, PoseStack poseStack,
                                    float partialTick, LodSelection selection,
                                    ModelPartContext context, ModelPartRenderHandler parts,
                                    CallbackInfo callbackInfo) {
        FlyMeLightBridge.setCurrentObjectName(bone != null ? bone.name : null);
    }

    @Inject(method = "onBone", at = @At("RETURN"), require = 0)
    private void mcooIris$endBone(BBModel model, BBBone bone, PoseStack poseStack,
                                  float partialTick, LodSelection selection,
                                  ModelPartContext context, ModelPartRenderHandler parts,
                                  CallbackInfo callbackInfo) {
        FlyMeLightBridge.setCurrentObjectName(null);
    }

    @Inject(method = "submitFlare", at = @At("HEAD"), cancellable = true, require = 0)
    private void mcooIris$submitFlare(Matrix4f pose, Vector3f localPos, float[] axis,
                                      float flareWidth, float flareHeight,
                                      float r, float g, float b, float brightness,
                                      CallbackInfo callbackInfo) {
        if (!IrisCompat.shadersActive()) {
            return; // no shaderpack: vanilla/official path is byte-for-byte unchanged
        }
        if (EntityModelShadowPass.isExtractingShadow() || IrisCompat.shadowPass()) {
            callbackInfo.cancel();
            return;
        }
        if (!mcooIris$intercept()) {
            return;
        }
        try {
            FlyMeLightBridge.submitFlare(pose, localPos, axis, flareWidth, flareHeight,
                    r, g, b, brightness);
        } catch (Throwable throwable) {
            if (!mcooIris$flareErrorLogged) {
                mcooIris$flareErrorLogged = true;
                LOGGER.error("飞机灯 flare 登记失败（本帧放行原版）", throwable);
            }
            return;
        }
        callbackInfo.cancel();
    }

    @Inject(method = "submitBeam", at = @At("HEAD"), cancellable = true, require = 0)
    private void mcooIris$submitBeam(Matrix4f pose, Vector3f localPos, float[] axis,
                                     float beamLength, float beamDiameter,
                                     float r, float g, float b, float brightness,
                                     CallbackInfo callbackInfo) {
        if (!IrisCompat.shadersActive()) {
            return;
        }
        if (EntityModelShadowPass.isExtractingShadow() || IrisCompat.shadowPass()) {
            callbackInfo.cancel();
            return;
        }
        if (!mcooIris$intercept()) {
            return;
        }
        try {
            FlyMeLightBridge.submitBeam(pose, localPos, axis, beamLength, beamDiameter,
                    r, g, b, brightness);
        } catch (Throwable throwable) {
            if (!mcooIris$beamErrorLogged) {
                mcooIris$beamErrorLogged = true;
                LOGGER.error("飞机灯 beam 登记失败（本帧放行原版）", throwable);
            }
            return;
        }
        callbackInfo.cancel();
    }

    @Inject(method = "renderLampFaces", at = @At("HEAD"), cancellable = true, require = 0)
    private void mcooIris$renderLampFaces(BBFaceContainer container, Matrix4f pose,
                                          float r, float g, float b, float brightness,
                                          CallbackInfo callbackInfo) {
        if (!IrisCompat.shadersActive()) {
            return;
        }
        if (EntityModelShadowPass.isExtractingShadow() || IrisCompat.shadowPass()) {
            callbackInfo.cancel();
            return;
        }
        if (!mcooIris$intercept()) {
            return;
        }
        try {
            FlyMeLightBridge.collectLampFaces(container, pose, r, g, b, brightness);
        } catch (Throwable throwable) {
            if (!mcooIris$lampErrorLogged) {
                mcooIris$lampErrorLogged = true;
                LOGGER.error("飞机灯罩面登记失败（本帧放行原版）", throwable);
            }
            return;
        }
        callbackInfo.cancel();
    }
}
