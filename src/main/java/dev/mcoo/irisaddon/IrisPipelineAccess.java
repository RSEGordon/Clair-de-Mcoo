package dev.mcoo.irisaddon;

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
import net.irisshaders.iris.shaderpack.ShaderPack;
import net.irisshaders.iris.shaderpack.option.ShaderPackOptions;
import net.irisshaders.iris.shaderpack.option.values.OptionValues;
import net.irisshaders.iris.shadows.ShadowRenderingState;
import net.irisshaders.iris.targets.RenderTarget;
import net.irisshaders.iris.targets.RenderTargets;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.ARBClipControl;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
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
    public static final Logger LOGGER = LoggerFactory.getLogger("Clair de Mcoo/probe");

    private static Boolean undoReverseZPresent;
    private static boolean activeZeroToOneClip;
    private static int cachedCloudVersion = Integer.MIN_VALUE;
    private static String cachedCloudPack = "";
    private static float cachedCloudHeight = 192.0F;

    /** 主流 Iris 光影包的云层高度选项名（优先 Complementary 的 CLOUD_ALT1）。 */
    private static final String[] CLOUD_HEIGHT_OPTION_KEYS = {
            "CLOUD_ALT1",
            "CLOUD_HEIGHT",
            "CLOUDS_HEIGHT",
            "CLOUD_ALTITUDE",
            "CLOUDS_ALTITUDE",
            "CLOUD_LAYER0_ALTITUDE",
            "VOLUMETRIC_CLOUDS_ALTITUDE",
            "CLOUD_CLEAR_ALTITUDE"
    };

    private IrisPipelineAccess() {
    }

    /**
     * 检查当前安装的 Iris 是否仍包含 1.11.2 的 {@code UndoReverseZFour} Mixin。
     * <p>注意：绝不能用 {@code Class.forName} 加载 {@code @Mixin} 类（SpongeMixin 会直接拦截抛异常），
     * 必须通过 {@code ClassLoader#getResource} 检查字节码资源是否存在。</p>
     * Iris 1.11.4+ 移除了它并改用 GLSL Depth Transformer，保留 MC 26.2 原生 Reverse-Z 深度缓冲。
     */
    private static boolean hasIrisUndoReverseZ() {
        Boolean cached = undoReverseZPresent;
        if (cached != null) {
            return cached;
        }
        boolean found = false;
        try {
            ClassLoader cl = Iris.class.getClassLoader();
            if (cl != null) {
                found = cl.getResource("net/irisshaders/iris/mixin/UndoReverseZFour.class") != null;
            }
        } catch (Throwable ignored) {
            found = false;
        }
        undoReverseZPresent = found;
        LOGGER.info("[clair_de_mcoo] Iris 深度约定探测：hasUndoReverseZ={} (Iris 1.11.2=true, Iris 1.11.4+=false)",
                found);
        return found;
    }

    private static boolean isClipControlZeroToOne() {
        try {
            if (GL.getCapabilities().GL_ARB_clip_control) {
                return GL11.glGetInteger(ARBClipControl.GL_CLIP_DEPTH_MODE)
                        == ARBClipControl.GL_ZERO_TO_ONE;
            }
        } catch (Throwable ignored) {
            // GL context or extension unavailable.
        }
        return false;
    }

    /**
     * 临时把 OpenGL clip depth mode 切到标准 {@code GL_NEGATIVE_ONE_TO_ONE}，
     * 避免 Iris 1.11.4+ 保留 MC 26.2 {@code GL_ZERO_TO_ONE} 时把使用 Forward-Z [-1, 1]
     * {@code gbufferProjection} 的自绘几何体近半截直接裁掉；返回先前模式供 {@link #popClipControl} 恢复。
     */
    public static int pushStandardClipControl() {
        try {
            if (GL.getCapabilities().GL_ARB_clip_control) {
                int prev = GL11.glGetInteger(ARBClipControl.GL_CLIP_DEPTH_MODE);
                if (prev == ARBClipControl.GL_ZERO_TO_ONE) {
                    activeZeroToOneClip = true;
                    ARBClipControl.glClipControl(ARBClipControl.GL_LOWER_LEFT,
                            ARBClipControl.GL_NEGATIVE_ONE_TO_ONE);
                    return prev;
                }
            }
        } catch (Throwable ignored) {
            // Extension not available or context not ready.
        }
        activeZeroToOneClip = false;
        return 0;
    }

    public static void popClipControl(int savedMode) {
        activeZeroToOneClip = false;
        if (savedMode == ARBClipControl.GL_ZERO_TO_ONE) {
            try {
                ARBClipControl.glClipControl(ARBClipControl.GL_LOWER_LEFT,
                        ARBClipControl.GL_ZERO_TO_ONE);
            } catch (Throwable ignored) {
                // Ignore during shutdown.
            }
        }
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
     * 读取当前激活光影包的云层高度（世界 Y 坐标，单位：格）。
     *
     * <p>直接通过 Iris 的 {@link ShaderPack#getShaderPackOptions()} 读取已合并默认 {@code #define}、
     * Profile 与用户自定义 {@code .txt} 后的实时生效值；若光影使用虚拟高空米制（如 Iteration 的 1700m
     * 超出主世界建筑高度）或未定义云高选项，则回落到主世界标准云高 {@code 192.0}。</p>
     */
    public static float shaderCloudHeight() {
        int version = shaderReloadVersion();
        String pack = packName();
        if (version == cachedCloudVersion && pack.equals(cachedCloudPack)) {
            return cachedCloudHeight;
        }
        cachedCloudVersion = version;
        cachedCloudPack = pack;
        float resolved = 192.0F;
        String matchedKey = "default";
        try {
            ShaderPack shaderPack = Iris.getCurrentPack().orElse(null);
            if (shaderPack != null) {
                ShaderPackOptions packOptions = shaderPack.getShaderPackOptions();
                OptionValues values = packOptions != null ? packOptions.getOptionValues() : null;
                if (values != null) {
                    for (String key : CLOUD_HEIGHT_OPTION_KEYS) {
                        String raw = values.getStringValue(key).orElse(null);
                        if (raw == null || raw.isBlank()) {
                            // 再试默认值（未改动选项时 getStringValue 可能为 empty，getStringValueOrDefault 会回落 #define 默认值）
                            try {
                                if (packOptions.getOptionSet() != null
                                        && packOptions.getOptionSet().getStringOptions().containsKey(key)) {
                                    raw = values.getStringValueOrDefault(key);
                                }
                            } catch (Throwable ignored) {
                                // Option key not present in this pack.
                            }
                        }
                        if (raw == null || raw.isBlank()) {
                            continue;
                        }
                        float parsed = Float.parseFloat(raw.trim());
                        if (Float.isFinite(parsed) && parsed >= 64.0F && parsed <= 420.0F) {
                            resolved = parsed;
                            matchedKey = key;
                            break;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // Fall back to standard MC overworld cloud height 192.
        }
        cachedCloudHeight = resolved;
        LOGGER.info("[clair_de_mcoo] 光影云层高度已解析：pack={} key={} cloudY={}（尾迹云触发高度 >= Y={}）",
                pack, matchedKey, resolved, resolved - 20.0F);
        return resolved;
    }

    public interface FinalInput {
        Boolean mcooIris$finalColorAlt();
    }

    // getFlippedAtLeastOnceFinal() describes writes, not ping-pong parity.
    // Two writes put the image back on the first texture.
    private static Boolean finalSide(IrisRenderingPipeline pipeline) {
        Object renderer = accessor(pipeline).mcooIris$finalPassRenderer();
        return renderer instanceof FinalInput input ? input.mcooIris$finalColorAlt() : null;
    }

    public static boolean finalColorUsesAlt(IrisRenderingPipeline pipeline) {
        return Boolean.TRUE.equals(finalSide(pipeline));
    }

    /** The Body Camera lens is applied by final.fsh. Light and scene must enter
     * that lens together. Never write to a guessed side or a scaled target. */
    static int lensInput(IrisRenderingPipeline pipeline, int width, int height) {
        if (!ShaderLayout.of(pipeline).finalLens()) return -1;
        Boolean alt = finalSide(pipeline);
        if (alt == null) return -1;
        RenderTarget target = renderTargets(pipeline).get(0);
        if (target == null || target.getWidth() != width || target.getHeight() != height) return -1;
        return alt ? target.getAltTexture() : target.getMainTexture();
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
     * Iris 的 {@code depthtex0 / depthtex1} 硬件深度纹理是否存储 Reverse-Z（近=1，远=0，即 {@code 1 - forwardDepth}）。
     *
     * <ul>
     *   <li><b>Iris 1.11.2</b>：通过 {@code UndoReverseZOne..Five} 把 MC 26.2 切回标准 Forward-Z（近=0，远=1），返回 {@code false}；</li>
     *   <li><b>Iris 1.11.4+</b>：移除 {@code UndoReverseZ} 并改用 GLSL Depth Transformer，保留 MC 26.2 原生 Reverse-Z
     *       深度缓冲（官方提交 {@code 08a344b}：{@code 1.0 - texture(depth, uv).r}），而 {@code gbufferProjection} 仍为
     *       标准 Forward-Z！因此必须同时检测 {@code !hasIrisUndoReverseZ()} 与 {@code GL_ZERO_TO_ONE}，返回 {@code true}。</li>
     * </ul>
     */
    public static boolean reverseZ(IrisRenderingPipeline pipeline) {
        Matrix4fc projection = CapturedRenderingState.INSTANCE.getGbufferProjection();
        if (projection != null && projection.m22() > 0.0F) {
            return true;
        }
        return !hasIrisUndoReverseZ() || activeZeroToOneClip || isClipControlZeroToOne();
    }

    /** 仅检查投影矩阵本身（而非深度纹理）是否为 Reverse-Z。 */
    public static boolean projectionReverseZ(Matrix4fc projection) {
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
     * 完整包含 相机的三轴滚转/俯仰与座舱偏移；首帧未初始化时回退到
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
        LOGGER.info("[Clair de Mcoo/probe] ================= Iris probe report =================");
        LOGGER.info("[Clair de Mcoo/probe] pack={} versionCounter={} scene={}x{} renderTargetCount={}",
                packName(), shaderReloadVersion(), width, height, targets.getRenderTargetCount());
        int count = Math.min(8, targets.getRenderTargetCount());
        for (int i = 0; i < count; i++) {
            RenderTarget target = targets.get(i);
            if (target == null) {
                LOGGER.info("[Clair de Mcoo/probe] colortex{} = <null>", i);
                continue;
            }
            LOGGER.info("[Clair de Mcoo/probe] colortex{}: format={} mainTex={} altTex={} {}x{}",
                    i, target.getInternalFormat(), target.getMainTexture(), target.getAltTexture(),
                    target.getWidth(), target.getHeight());
        }
        LOGGER.info("[Clair de Mcoo/probe] flips: beforeShadow={} afterPrepare={} afterTranslucent={} finalPassUsesAltForColortex0={}",
                pipeline.getFlippedBeforeShadow(), pipeline.getFlippedAfterPrepare(),
                pipeline.getFlippedAfterTranslucent(), finalColorUsesAlt(pipeline));
        LOGGER.info("[Clair de Mcoo/probe] depth: scene={} noTranslucents={} noHand={}",
                describeTexture(targets.getDepthTexture()),
                describeTexture(targets.getDepthTextureNoTranslucents()),
                describeTexture(targets.getDepthTextureNoHand()));
        LOGGER.info("[Clair de Mcoo/probe] projection: {} reverseZ={}",
                depthConvention(pipeline), reverseZ(pipeline));
        LOGGER.info("[Clair de Mcoo/probe] shadowPassNow={} (IrisApi={}, ShadowRenderingState={})",
                shadowPass(), safeIrisApiShadow(), safeShadowState());
        LOGGER.info("[Clair de Mcoo/probe] defaultFB={} defaultFBAlt={}",
                describeFramebuffer(defaultFramebuffer(pipeline)),
                describeFramebuffer(alternateFramebuffer(pipeline)));
        LOGGER.info("[Clair de Mcoo/probe] defaultFB colorAttachments: defaultFB[0]={} defaultFBAlt[0]={}",
                safeAttachment(defaultFramebuffer(pipeline)),
                safeAttachment(alternateFramebuffer(pipeline)));
        LOGGER.info("[Clair de Mcoo/probe] outputOverrides now: color={} depth={}",
                describeView(RenderSystem.outputColorTextureOverride),
                describeView(RenderSystem.outputDepthTextureOverride));
        LOGGER.info("[Clair de Mcoo/probe] glError={}", drainGlErrors());
        LOGGER.info("[Clair de Mcoo/probe] ==========================================================");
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
                "[Clair de Mcoo/probe] stage={} beforeTranslucent={} outputColor={} outputDepth={} sceneDepth={} noTranslucentDepth={} noHandDepth={} glError={}",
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
