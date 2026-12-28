package dev.mcoo.irisaddon;

import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.textures.GpuTexture;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.RenderTargets;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Phase 3A Bloom 总调度：{@link EmissionMaskRenderer} → {@link BloomBlurPass} → {@link BloomCompositePass}。
 *
 * <p>执行时机与 Phase 2 光束一致：{@code IrisStageHooks#onAfterFinalPass}，即
 * {@code FinalPassRenderer.renderFinalPass()} 之后、HUD/GUI 之前，紧接
 * {@link IrisBeamRenderer#render} 之后。此时最终世界画面已经在
 * {@code mainRenderTarget().getColorTexture()}，Iris {@code depthtex1} 仍完好。</p>
 *
 * <p><b>空场景零开销</b>：{@link IrisBloomCollector#candidates()} 为空时直接
 * return，不初始化 program、不分配 FBO、不运行 Mask/Blur/Composite 任何 GPU Pass。
 * 也绝不修改原 Block Display 的渲染路径。</p>
 */
public final class IrisBloomRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Clair de Mcoo");

    private final EmissionMaskRenderer maskRenderer = new EmissionMaskRenderer();
    private final BloomBlurPass blurPass = new BloomBlurPass();
    private final BloomCompositePass compositePass = new BloomCompositePass();
    private final DisplayLightPass displayLights = new DisplayLightPass();
    private boolean loggedFirstDraw;
    private boolean loggedDepthFallback;
    private boolean loggedDepthUnavailable;
    private boolean loggedAtlasUnavailable;
    private boolean loggedFallbackProjection;
    private boolean loggedGlError;
    private boolean lastHadCandidates;
    private boolean preferSceneDepth;
    private long frameCount;

    public void render(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets) {
        render(pipeline, renderTargets, null);
    }

    public void render(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets, GpuVoxelGrid voxelGrid) {
        try {
            renderCandidates(pipeline, renderTargets, voxelGrid);
        } finally {
            IrisBloomCollector.clear();
            IrisLampFaceCollector.clear();
        }
    }

    void renderCandidates(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets, GpuVoxelGrid voxelGrid) {
        if (pipeline == null || renderTargets == null) return;
        boolean hasLaser = renderTargets.laserMaskReady;
        boolean screenDisplays = IrisAddonConfig.bloomEnabled();
        boolean photo = HdrPhotoFrame.bloom() != null;
        boolean includeDisplays = screenDisplays || photo;
        if (!includeDisplays && !hasLaser) return;
        boolean hasBlockDisplay = includeDisplays && !IrisBloomCollector.candidates().isEmpty()
                && IrisBloomCollector.hasGeometry();
        boolean hasLampFaces = includeDisplays && IrisLampFaceCollector.hasGeometry();
        if (!hasLaser && !hasBlockDisplay && !hasLampFaces) {
            if (lastHadCandidates) {
                lastHadCandidates = false;
                LOGGER.info("[clair_de_mcoo] Bloom Pass 已跳过：本帧无 Block Display / 自发光面候选"
                        + "（Mask/Blur/Composite 全部零 GPU 调用）");
            }
            return;
        }
        lastHadCandidates = true;

        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.gameRenderer == null) {
            return;
        }
        RenderTarget mainTarget = minecraft.gameRenderer.mainRenderTarget();
        Camera camera = minecraft.gameRenderer.mainCamera();
        if (mainTarget == null || camera == null || mainTarget.width <= 0 || mainTarget.height <= 0) {
            return;
        }
        RenderTargets irisTargets = IrisPipelineAccess.renderTargets(pipeline);
        if (irisTargets == null) {
            return;
        }
        GpuTexture depthTexture = selectDepthTexture(irisTargets);
        if (!(depthTexture instanceof GlTexture glDepth) || glDepth.glId() <= 0) {
            logDepthUnavailable("深度纹理不可用: " + IrisPipelineAccess.describeTexture(depthTexture));
            return;
        }
        int depthId = renderTargets.depth(glDepth, depthTexture == irisTargets.getDepthTexture());
        GpuTexture fullDepthTex = irisTargets.getDepthTexture();
        int fullDepthId = (fullDepthTex instanceof GlTexture glFull && !fullDepthTex.isClosed() && glFull.glId() > 0)
                ? renderTargets.depth(glFull,true) : depthId;
        String depthSource = depthTexture == irisTargets.getDepthTextureNoTranslucents()
                ? "depthtex1(noTranslucents)" : "depthtex0(scene)";
        if ("depthtex0(scene)".equals(depthSource) && !loggedDepthFallback) {
            loggedDepthFallback = true;
            LOGGER.warn("[clair_de_mcoo] IrisBloomRenderer: depthtex1 不可用，遮挡采样退回 depthtex0");
        }

        int blockAtlasId = hasBlockDisplay ? resolveBlockAtlasTexture(minecraft) : -1;
        if (hasBlockDisplay && blockAtlasId <= 0) {
            if (!loggedAtlasUnavailable) {
                loggedAtlasUnavailable = true;
                LOGGER.warn("[clair_de_mcoo] IrisBloomRenderer: 方块图集 GL 纹理不可用，跳过 Bloom");
            }
            return;
        }

        float resolutionScale = IrisAddonConfig.bloomResolutionScale();
        if (!renderTargets.ensureBloomTargets(mainTarget.width, mainTarget.height, resolutionScale)) {
            return;
        }

        Matrix4fc projection = IrisPipelineAccess.projection();
        boolean reverseZ = IrisPipelineAccess.reverseZ(pipeline);
        if (projection == null || !finite(projection)) {
            projection = fallbackProjection(camera, mainTarget.width, mainTarget.height);
            reverseZ = false;
            if (!loggedFallbackProjection) {
                loggedFallbackProjection = true;
                LOGGER.warn("[clair_de_mcoo] IrisBloomRenderer: Iris 捕获投影矩阵不可用，改用 Camera FOV 标准 Z 投影");
            }
        }
        Matrix4f inverseProjection;
        try {
            inverseProjection = new Matrix4f(projection).invert();
        } catch (Throwable throwable) {
            LOGGER.warn("[clair_de_mcoo] IrisBloomRenderer: 投影矩阵不可逆", throwable);
            return;
        }
        Matrix4f viewMatrix = IrisPipelineAccess.viewMatrix(camera);
        Matrix4f inverseView;
        try {
            inverseView = new Matrix4f(viewMatrix).invert();
        } catch (Throwable throwable) {
            viewMatrix = camera.getViewRotationMatrix(new Matrix4f());
            inverseView = new Matrix4f(viewMatrix).invert();
        }
        Matrix4f viewProjection = new Matrix4f(projection).mul(viewMatrix);

        int meshFloatCount = IrisBloomCollector.meshFloatCount();
        int vertexCount = IrisBloomCollector.meshVertexCount();
        if (IrisAddonConfig.bloomEnabled() && hasBlockDisplay && voxelGrid != null && voxelGrid.isReady()) {
            displayLights.render(renderTargets, mainTarget.width, mainTarget.height, fullDepthId,
                    viewProjection, camera.position(), voxelGrid, reverseZ);
        }

        try {
            // Blur leaves the input mask intact. Draw the laser alone before adding
            // photo-only displays, so neither output inherits the other's settings.
            boolean separateLaser = hasLaser && !screenDisplays && (hasBlockDisplay || hasLampFaces);
            if (separateLaser && (!blurPass.render(renderTargets)
                    || !compositePass.render(renderTargets, mainTarget.width, mainTarget.height, true, false))) {
                return;
            }
            if ((hasBlockDisplay || hasLampFaces) && !maskRenderer.render(renderTargets, IrisBloomCollector.mesh(), meshFloatCount, vertexCount,
                    IrisLampFaceCollector.mesh(), IrisLampFaceCollector.meshFloatCount(),
                    IrisLampFaceCollector.vertexCount(),
                    viewProjection, inverseProjection, inverseView, camera.position(),
                    depthId, fullDepthId, blockAtlasId, voxelGrid, reverseZ,
                    IrisBloomCollector.emissionHdrGain())) {
                return;
            }
            if (!blurPass.render(renderTargets)) {
                return;
            }
            if (!compositePass.render(renderTargets, mainTarget.width, mainTarget.height,
                    screenDisplays || (hasLaser && !separateLaser), photo)) {
                return;
            }
            int glError = IrisPipelineAccess.drainGlErrors();
            if (glError != 0 && !loggedGlError) {
                loggedGlError = true;
                LOGGER.warn("[clair_de_mcoo] Iris Bloom Pass 产生 GL 错误：0x{}", Integer.toHexString(glError));
            }
            frameCount++;
            if (!loggedFirstDraw) {
                loggedFirstDraw = true;
                LOGGER.info("[clair_de_mcoo] Iris Bloom Pass 已激活：candidates={} vertices={} "
                                + "mask={}x{} depthSource={} depthId={} atlasId={} reverseZ={} "
                                + "strength={} radius={} gamma={} resolutionScale={} glError={}",
                        IrisBloomCollector.size(), vertexCount,
                        renderTargets.emissionMaskWidth(), renderTargets.emissionMaskHeight(),
                        depthSource, depthId, blockAtlasId, reverseZ,
                        IrisAddonConfig.bloomStrength(), IrisAddonConfig.bloomRadius(),
                        IrisAddonConfig.bloomGamma(), resolutionScale, glError);
            }
        } catch (Throwable throwable) {
            LOGGER.error("[clair_de_mcoo] Iris Bloom Pass 绘制失败（已捕获，不影响 HUD/GUI）", throwable);
        }
    }

    private int resolveBlockAtlasTexture(Minecraft minecraft) {
        try {
            AbstractTexture atlas = minecraft.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
            if (atlas == null) {
                return -1;
            }
            GpuTexture texture = atlas.getTexture();
            if (texture instanceof GlTexture glTexture && !texture.isClosed()) {
                return glTexture.glId();
            }
        } catch (Throwable throwable) {
            LOGGER.debug("[clair_de_mcoo] 读取方块图集纹理失败", throwable);
        }
        return -1;
    }

    private GpuTexture selectDepthTexture(RenderTargets targets) {
        if (!preferSceneDepth) {
            GpuTexture noTranslucents = targets.getDepthTextureNoTranslucents();
            if (noTranslucents != null && !noTranslucents.isClosed()) {
                return noTranslucents;
            }
        }
        return targets.getDepthTexture();
    }

    private void logDepthUnavailable(String reason) {
        if (loggedDepthUnavailable) {
            return;
        }
        loggedDepthUnavailable = true;
        LOGGER.warn("[clair_de_mcoo] IrisBloomRenderer: 无法取得深度纹理，跳过 Bloom：{}", reason);
    }

    private static boolean finite(Matrix4fc matrix) {
        float[] values = new float[16];
        new Matrix4f(matrix).get(values);
        for (float value : values) {
            if (!Float.isFinite(value)) {
                return false;
            }
        }
        return true;
    }

    private static Matrix4f fallbackProjection(Camera camera, int width, int height) {
        float fov = camera.getFov();
        if (!Float.isFinite(fov) || fov <= 1.0F) {
            fov = 70.0F;
        }
        float aspect = (float) width / (float) height;
        return new Matrix4f().perspective((float) Math.toRadians(fov), aspect, 0.05F, 1024.0F, false);
    }

    public void destroy() {
        displayLights.destroy();
        maskRenderer.destroy();
        blurPass.destroy();
        compositePass.destroy();
        IrisBloomCollector.clear();
        loggedFirstDraw = false;
        loggedDepthFallback = false;
        loggedDepthUnavailable = false;
        loggedAtlasUnavailable = false;
        loggedFallbackProjection = false;
        lastHadCandidates = false;
        preferSceneDepth = false;
        frameCount = 0;
    }
}
