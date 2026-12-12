package dev.mcoo.irisaddon;

import java.util.Set;

import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.opengl.GlTextureView;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import dev.mcoo.irisaddon.mixin.iris.IrisRenderingPipelineAccessor;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.api.v0.IrisApi;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.irisshaders.iris.pipeline.CompositeRenderer;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.WorldRenderingPipeline;
import net.irisshaders.iris.shadows.ShadowRenderingState;
import net.irisshaders.iris.targets.RenderTarget;
import net.irisshaders.iris.targets.RenderTargets;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Iris 当前管线 / 目标 / 阶段状态的只读访问层。
 *
 * <p>所有“Iris 私有字段”都集中在本类，业务代码只看到 Phase 1 需要的几个概念：
 * 当前管线、RenderTargets、尺寸、colortex 清单、flip 集合、深度纹理、投影深度约定。
 * <b>任何写操作（绑定 FBO、绑定 program）都留给 {@link IrisProbePass}。</b></p>
 */
public final class IrisPipelineAccess {
    public static final Logger LOGGER = LoggerFactory.getLogger("mcoo_light_iris_addon/probe");

    private IrisPipelineAccess() {
    }

    /** 当前真正接管渲染的 Iris shaderpack 管线；未开光影 / 未装 Iris 时返回 null。 */
    public static IrisRenderingPipeline pipeline() {
        try {
            WorldRenderingPipeline pipeline = Iris.getPipelineManager().getPipelineNullable();
            if (pipeline instanceof IrisRenderingPipeline irisPipeline) {
                return irisPipeline;
            }
            return null;
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static IrisRenderingPipelineAccessor accessor(IrisRenderingPipeline pipeline) {
        return (IrisRenderingPipelineAccessor) (Object) pipeline;
    }

    public static RenderTargets renderTargets(IrisRenderingPipeline pipeline) {
        return accessor(pipeline).mcooIris$renderTargets();
    }

    public static CompositeRenderer compositeRenderer(IrisRenderingPipeline pipeline) {
        return accessor(pipeline).mcooIris$compositeRenderer();
    }

    public static GlFramebuffer defaultFramebuffer(IrisRenderingPipeline pipeline) {
        return accessor(pipeline).mcooIris$defaultFB();
    }

    public static GlFramebuffer alternateFramebuffer(IrisRenderingPipeline pipeline) {
        return accessor(pipeline).mcooIris$defaultFBAlt();
    }

    public static int width(IrisRenderingPipeline pipeline) {
        return renderTargets(pipeline).getCurrentWidth();
    }

    public static int height(IrisRenderingPipeline pipeline) {
        return renderTargets(pipeline).getCurrentHeight();
    }

    public static String packName() {
        try {
            String name = Iris.getCurrentPackName();
            return name == null || name.isBlank() ? "<none>" : name;
        } catch (Throwable throwable) {
            return "<unknown>";
        }
    }

    public static int shaderReloadVersion() {
        try {
            return Iris.getPipelineManager().getVersionCounterForSodiumShaderReload();
        } catch (Throwable throwable) {
            return -1;
        }
    }

    /**
     * 色调映射前，final pass 实际采样的 colortex0 是 main 还是 alt。
     *
     * <p>依据：{@code IrisRenderingPipeline} 构造器把
     * {@code compositeRenderer.getFlippedAtLeastOnceFinal()} 传给 {@code FinalPassRenderer}，
     * final pass 用它决定所有 colortex 采样 main/alt。因此这里与 final pass 的口径完全一致。</p>
     */
    public static boolean finalColorUsesAlt(IrisRenderingPipeline pipeline) {
        try {
            CompositeRenderer composite = compositeRenderer(pipeline);
            Set<Integer> flipped = composite.getFlippedAtLeastOnceFinal();
            return flipped.contains(0);
        } catch (Throwable throwable) {
            return false;
        }
    }

    /** 当前是否在 Iris 阴影 pass 内（两个官方/内部判据都检查）。 */
    public static boolean shadowPass() {
        try {
            if (IrisApi.getInstance().isRenderingShadowPass()) {
                return true;
            }
        } catch (Throwable ignored) {
            // fall through
        }
        try {
            return ShadowRenderingState.areShadowsCurrentlyBeingRendered();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 当前帧投影矩阵是标准 Z（近=0，远=1）还是 Reverse-Z（近=1，远=0）。
     *
     * <p>Phase 0 已从字节码确认：Iris 的 {@code UndoReverseZFour} 在 shaderpack 启用时
     * 交换 setPerspective/setOrtho 的 near/far，{@code UndoReverseZFive} 把深度清除值
     * 从 0 换成 1，{@code UndoReverseZThree} 反转 CompareOp。因此“Iris 开光影”时
     * 实际深度缓冲是标准 Z；这里再用运行时 m22 符号做一次实测确认。</p>
     */
    public static boolean reverseZ(IrisRenderingPipeline pipeline) {
        Matrix4fc projection = CapturedRenderingState.INSTANCE.getGbufferProjection();
        return projection != null && projection.m22() > 0.0F;
    }

    public static Matrix4fc projection() {
        return CapturedRenderingState.INSTANCE.getGbufferProjection();
    }

    public static Matrix4fc modelView() {
        Matrix4fc modelView = CapturedRenderingState.INSTANCE.getGbufferModelView();
        if (modelView != null) {
            return modelView;
        }
        return RenderSystem.getModelViewMatrixCopy();
    }

    /**
     * 当前帧渲染主世界使用的完整视图矩阵（优先使用 Iris 捕获的 {@code gbufferModelView}，
     * 完整包含 {@code flymetothemcoo} 的三轴滚转/俯仰与座舱偏移；首帧未初始化时回退到
     * {@link net.minecraft.client.Camera#getViewRotationMatrix}）。
     */
    public static org.joml.Matrix4f viewMatrix(net.minecraft.client.Camera camera) {
        Matrix4fc captured = CapturedRenderingState.INSTANCE.getGbufferModelView();
        if (captured != null && isFiniteMatrix(captured)) {
            return new org.joml.Matrix4f(captured);
        }
        return camera.getViewRotationMatrix(new org.joml.Matrix4f());
    }

    private static boolean isFiniteMatrix(Matrix4fc matrix) {
        float[] values = new float[16];
        new org.joml.Matrix4f(matrix).get(values);
        for (float v : values) {
            if (!Float.isFinite(v)) {
                return false;
            }
        }
        return true;
    }

    public static String depthConvention(IrisRenderingPipeline pipeline) {
        Matrix4fc projection = projection();
        if (projection == null) {
            return "UNKNOWN (projection=null)";
        }
        return (projection.m22() > 0.0F ? "REVERSE_Z" : "STANDARD_Z")
                + " (m22=" + projection.m22() + ", m23=" + projection.m23()
                + ", projectionType=" + safeProjectionType() + ")";
    }

    private static String safeProjectionType() {
        try {
            ProjectionType type = RenderSystem.getProjectionType();
            return String.valueOf(type);
        } catch (Throwable throwable) {
            return "?";
        }
    }

    /**
     * 强制真正绑定一个 Iris FBO。
     *
     * <p>Iris 的 {@code MixinGlCommandEncoder} 会在 {@code createRenderPass} 里把
     * {@code GlStateManager._glBindFramebuffer} 重定向到自己的 tempFBO，导致
     * GlStateManager 的 readFbo/writeFbo 缓存可能和实际 GL 绑定不一致。直接
     * {@code GlFramebuffer.bind()} 可能被缓存判定为“已绑定”而跳过。这里先绑 0
     * （把缓存改成 0 并真正绑 0），再绑目标，保证第二次一定真正执行。</p>
     */
    public static void forceBindFramebuffer(GlFramebuffer framebuffer) {
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
        framebuffer.bind();
    }

    /** 强制真正恢复 Iris 当前阶段应使用的默认 FBO。 */
    public static void forceBindDefault(IrisRenderingPipeline pipeline) {
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
        pipeline.bindDefault();
    }

    public static String describeTexture(GpuTexture texture) {        if (texture == null) {
            return "null";
        }
        String glId = "?";
        if (texture instanceof GlTexture glTexture) {
            glId = String.valueOf(glTexture.glId());
        }
        return texture.getLabel() + "[gl=" + glId + ", fmt=" + texture.getFormat()
                + ", " + texture.getWidth(0) + "x" + texture.getHeight(0) + "]";
    }

    public static String describeView(GpuTextureView view) {
        if (view == null) {
            return "null";
        }
        if (view instanceof GlTextureView glView) {
            return "GlTextureView[gl=" + glView.glId() + ", tex=" + describeTexture(glView.texture()) + "]";
        }
        return String.valueOf(view);
    }

    /** 读走并返回最后一个 GL 错误（0 表示没有错误）。 */
    public static int drainGlErrors() {
        int last = 0;
        for (int i = 0; i < 16; i++) {
            int error = GlStateManager._getError();
            if (error == 0) {
                break;
            }
            last = error;
        }
        return last;
    }

    /**
     * 每个 Shaderpack 打印一次完整诊断（probe 专用）。
     */
    public static void logDiagnostics(IrisRenderingPipeline pipeline) {
        RenderTargets targets = renderTargets(pipeline);
        int width = targets.getCurrentWidth();
        int height = targets.getCurrentHeight();
        LOGGER.info("[mcoo_light_iris_addon/probe] ================= Iris probe report =================");
        LOGGER.info("[mcoo_light_iris_addon/probe] pack={} versionCounter={} scene={}x{} renderTargetCount={}",
                packName(), shaderReloadVersion(), width, height, targets.getRenderTargetCount());
        int count = Math.min(8, targets.getRenderTargetCount());
        for (int i = 0; i < count; i++) {
            RenderTarget target = targets.get(i);
            if (target == null) {
                LOGGER.info("[mcoo_light_iris_addon/probe] colortex{} = <null>", i);
                continue;
            }
            LOGGER.info("[mcoo_light_iris_addon/probe] colortex{}: format={} mainTex={} altTex={} {}x{}",
                    i, target.getInternalFormat(), target.getMainTexture(), target.getAltTexture(),
                    target.getWidth(), target.getHeight());
        }
        LOGGER.info("[mcoo_light_iris_addon/probe] flips: beforeShadow={} afterPrepare={} afterTranslucent={} finalPassUsesAltForColortex0={}",
                pipeline.getFlippedBeforeShadow(), pipeline.getFlippedAfterPrepare(),
                pipeline.getFlippedAfterTranslucent(), finalColorUsesAlt(pipeline));
        LOGGER.info("[mcoo_light_iris_addon/probe] depth: scene={} noTranslucents={} noHand={}",
                describeTexture(targets.getDepthTexture()),
                describeTexture(targets.getDepthTextureNoTranslucents()),
                describeTexture(targets.getDepthTextureNoHand()));
        LOGGER.info("[mcoo_light_iris_addon/probe] projection: {} reverseZ={}",
                depthConvention(pipeline), reverseZ(pipeline));
        LOGGER.info("[mcoo_light_iris_addon/probe] shadowPassNow={} (IrisApi={}, ShadowRenderingState={})",
                shadowPass(), safeIrisApiShadow(), safeShadowState());
        LOGGER.info("[mcoo_light_iris_addon/probe] defaultFB={} defaultFBAlt={}",
                describeFramebuffer(defaultFramebuffer(pipeline)),
                describeFramebuffer(alternateFramebuffer(pipeline)));
        LOGGER.info("[mcoo_light_iris_addon/probe] defaultFB colorAttachments: defaultFB[0]={} defaultFBAlt[0]={}",
                safeAttachment(defaultFramebuffer(pipeline)),
                safeAttachment(alternateFramebuffer(pipeline)));
        LOGGER.info("[mcoo_light_iris_addon/probe] outputOverrides now: color={} depth={}",
                describeView(RenderSystem.outputColorTextureOverride),
                describeView(RenderSystem.outputDepthTextureOverride));
        LOGGER.info("[mcoo_light_iris_addon/probe] glError={}", drainGlErrors());
        LOGGER.info("[mcoo_light_iris_addon/probe] ==========================================================");
    }

    private static String describeFramebuffer(GlFramebuffer framebuffer) {
        if (framebuffer == null) {
            return "null";
        }
        int status;
        try {
            status = framebuffer.getStatus();
        } catch (Throwable throwable) {
            return "id=" + safeFramebufferId(framebuffer) + " status=<error " + throwable.getClass().getSimpleName() + ">";
        }
        return "id=" + safeFramebufferId(framebuffer) + " status=" + status
                + (status == 36053 ? " (FRAMEBUFFER_COMPLETE)" : " (INCOMPLETE)");
    }

    private static int safeAttachment(GlFramebuffer framebuffer) {
        if (framebuffer == null) {
            return -1;
        }
        try {
            return framebuffer.getColorAttachment(0);
        } catch (Throwable throwable) {
            return -1;
        }
    }

    private static int safeFramebufferId(GlFramebuffer framebuffer) {        try {
            return framebuffer.getId();
        } catch (Throwable throwable) {
            return -1;
        }
    }

    public static String safeIrisApiShadow() {
        try {
            return String.valueOf(IrisApi.getInstance().isRenderingShadowPass());
        } catch (Throwable throwable) {
            return "?";
        }
    }

    public static String safeShadowState() {
        try {
            return String.valueOf(ShadowRenderingState.areShadowsCurrentlyBeingRendered());
        } catch (Throwable throwable) {
            return "?";
        }
    }

    /**
     * 每个阶段打印一次（probe 专用），检查 output override、深度纹理、flip 与 GL 错误。
     */
    public static void logStage(IrisRenderingPipeline pipeline, String stage) {
        RenderTargets targets = renderTargets(pipeline);
        LOGGER.info(
                "[mcoo_light_iris_addon/probe] stage={} beforeTranslucent={} outputColor={} outputDepth={} sceneDepth={} noTranslucentDepth={} noHandDepth={} glError={}",
                stage,
                pipeline.isBeforeTranslucent,
                describeView(RenderSystem.outputColorTextureOverride),
                describeView(RenderSystem.outputDepthTextureOverride),
                describeTexture(targets.getDepthTexture()),
                describeTexture(targets.getDepthTextureNoTranslucents()),
                describeTexture(targets.getDepthTextureNoHand()),
                drainGlErrors());
    }
}
