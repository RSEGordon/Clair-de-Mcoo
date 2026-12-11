package dev.mcoo.lights.client;

import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.DepthStencilState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.CompareOp;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Transformation;
import dev.mcoo.lights.McooLightsClient;
import dev.mcoo.lights.client.iris.IrisAddonConfig;
import dev.mcoo.lights.client.iris.IrisBeamCollector;
import dev.mcoo.lights.mixin.RenderPipelinesInvoker;
import dev.mcoo.lights.mixin.RenderTypeInvoker;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.core.BlockPos;
import net.minecraft.client.renderer.entity.state.BlockDisplayEntityRenderState;
import net.minecraft.client.renderer.entity.state.DisplayEntityRenderState;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Brightness;
import net.minecraft.world.entity.Display;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.joml.Vector3fc;

/**
 * 探照灯的客户端锥形光束：从灯口一点向远端张开的"发光锥面"。
 *
 * <p>渲染走**自建无雾管线**：自带的 {@code core/searchlight_beam} 顶点/片元着色器（内容与
 * 原版 {@code core/position_color} 等价：只用 Position + Color，不采样材质、不加光照、不加雾），
 * 管线只绑原版 {@link BindGroupLayouts#MATRICES_PROJECTION}（DynamicTransforms + Projection
 * 同一 bind group，和原版 {@code SUNRISE_SUNSET} / {@code DEBUG_*} 一致），顶点格式
 * {@link DefaultVertexFormat#POSITION_COLOR}、QUADS 拓扑、半透明混合、深度测试开 / 深度写关。</p>
 *
 * <p>两个必须记住的点（2026-12-09 实机踩过）：
 * ① {@code ShaderManager} 只给**登记过**的管线编译 program，所以管线在客户端 init 里用
 * {@link RenderPipelinesInvoker} 登记，且必须早于首次资源重载；
 * ② 26.2 的深度是 **reverse-Z**（{@code DepthStencilState.DEFAULT} = {@code GREATER_THAN_OR_EQUAL}），
 * 深度比较写成 {@code LESS_THAN_OR_EQUAL} 会让整条光束被深度测试丢掉。</p>
 *
 * <p>自建管线创建失败时回退到原来的 {@code entityTranslucent}（有雾/有光照，能看但发灰）。</p>
 *
 * <p>几何：每层是一个"灯口顶点 → 射程处圆周"的锥面，顶点 alpha 高、圆周 alpha 0，
 * 多层嵌套出"中心亮、边缘淡"的体积感；用 QUADS 的退化四边形提交三角形。
 * 圆周每段的长度各自可裁剪（由 {@link BeamOcclusion} 做方块遮挡裁剪，见该类），
 * 段数由 L 键面板「探照灯 → 光束精度」决定（{@link RenderSettings#SEGMENT_OPTIONS}，默认 32）：
 * 没有遮挡数据时每段都走满射程；穿过玻璃的扇区还会按玻璃交界面切成几段、后段乘上玻璃的染色。</p>
 *
 * <p>识别只用客户端同步数据：灯罩 = 黄混凝土 + scale ≈ (0.3125, 0.3125, 0.0625)，
 * 亮度 ≥ 10 视为开着；方向 = 灯罩 left_rotation 的局部 −Z。</p>
 *
 * <p>光影路径（Phase 2 起）：Iris 正在用 shaderpack 时，<b>不再</b>把自建管线 / 原版自发光
 * RenderType 交给 {@code SubmitNodeCollector}。这里只把本帧光束登记为
 * {@link IrisBeamCollector.BeamCandidate}，由 {@link dev.mcoo.lights.client.iris.IrisBeamRenderer}
 * 在 Iris final pass 之后用自己的 GPU Pass 画进主渲染目标；阴影 pass 仍然严格跳过。
 * 没装 Iris / 没开光影时走原来的自建无雾管线，行为 100% 不变。</p>
 */
public final class SearchlightCone {
    public static final float LENS_SCALE_X = 0.3125f;
    public static final float LENS_SCALE_Y = 0.3125f;
    public static final float LENS_SCALE_Z = 0.0625f;
    public static final float SCALE_EPSILON = 0.01f;
    public static final int ON_BLOCK_LIGHT = 10;

    /**
     * 锥面圆周分段数 = 遮挡射线数。**运行时可变**（L 键面板「探照灯 → 光束精度」，六档
     * {@link RenderSettings#SEGMENT_OPTIONS}，默认 32）：渲染和射线都读这个值，必须一致，
     * 否则裁剪点对不上画出来的扇区。
     */
    public static int segments() {
        return RenderSettings.segments();
    }
    /** 灯口顶点在轴向上的后缩量（t = {@code BEAM_START} 时锥面收敛到灯口一点）。 */
    public static final float BEAM_START = -0.50f;

    /** 某盏灯的射程/张角；服务端还没给值就是默认值（共享总线缓存见 {@link BeamConfigStore}）。 */
    public static BeamConfigStore.BeamConfig configFor(BlockPos lampPos) {
        return BeamConfigStore.get(lampPos);
    }

    /**
     * 面板调参后的乐观写入（射程 10..200 格、张角 5..80°、亮度 10..150%）：本机光柱立刻按新值画，
     * 权威值仍由数据包写进交互箱 {@code CustomName}（见 {@link BeamConfigStore}、D61/D63）。
     */
    public static void setConfig(BlockPos lampPos, float range, float angleDeg, float brightness) {
        BeamConfigStore.setLocal(lampPos, range, angleDeg, brightness);
    }

    /** 轴向长度 {@code axialLength} 处的锥面半径 = tan(半角) ×（长度 + 顶点后缩量）。 */
    static float radiusAt(BeamConfigStore.BeamConfig config, float axialLength) {
        return (float) (Math.tan(Math.toRadians(config.angleDeg() * 0.5f))
                * (axialLength + Math.abs(BEAM_START)));
    }

    /** 远端圆环半径 = tan(半角) ×（射程 + 顶点后缩量）；与 26.26.0 的几何完全一致。 */
    private static float outerRadius(BeamConfigStore.BeamConfig config) {
        return radiusAt(config, config.range());
    }

    /**
     * 锥面圆周的 {@link #segments()} 个径向单位向量（{@code radial[i] = side·cosθ + side2·sinθ}）。
     *
     * <p>渲染的 rim 和 {@link BeamOcclusion} 的射线方向用的是**同一组**径向，所以每条射线都精确
     * 落在画出来的锥面母线上：改了段数/角度起点/旋转方向，遮挡会跟着对齐，不用两边各改一遍。</p>
     */
    public static Vector3f[] radials(Vector3f direction) {
        int segments = segments();
        Vector3f axis = new Vector3f(direction).normalize();
        Vector3f up = Math.abs(axis.y) > 0.9f ? new Vector3f(1.0f, 0.0f, 0.0f) : new Vector3f(0.0f, 1.0f, 0.0f);
        Vector3f side = new Vector3f(axis).cross(up).normalize();
        Vector3f side2 = new Vector3f(axis).cross(side).normalize();
        Vector3f[] radials = new Vector3f[segments];
        for (int i = 0; i < segments; i++) {
            double angle = Math.PI * 2.0 * i / segments;
            radials[i] = new Vector3f(side).mul((float) Math.cos(angle))
                    .fma((float) Math.sin(angle), side2);
        }
        return radials;
    }

    /** 每层：远端半径系数、灯口 alpha。Iris 光束 Pass 复用同一组层参数。 */
    public static final float[][] LAYERS = {
            {1.00f, 0.10f},
            {0.88f, 0.11f},
            {0.74f, 0.12f},
    };
    /** 没有遮挡数据（或该扇区没有玻璃）时用的空交界面、纯白颜色。 */
    private static final float[] NO_CROSSINGS = new float[0];
    private static final int[] WHITE_ONLY = {BeamOcclusion.WHITE};
    private static final float CULL_PADDING = 4.5f;
    private static final int FULL_BRIGHT = 0xF000F0;

    private static final Identifier CUSTOM_PIPELINE =
            Identifier.fromNamespaceAndPath(McooLightsClient.MOD_ID, "pipeline/searchlight_beam");
    private static final Identifier CUSTOM_SHADER =
            Identifier.fromNamespaceAndPath(McooLightsClient.MOD_ID, "core/searchlight_beam");

    private static final Identifier FLASH_TEXTURE =
            Identifier.fromNamespaceAndPath("minecraft", "textures/particle/flash.png");
    /** 回退：原版实体半透明（有雾/有光照，发灰但一定能画）。只在无光影且自建管线失败时使用。 */
    private static final RenderType FALLBACK_TYPE = RenderTypes.entityTranslucent(FLASH_TEXTURE);

    /** 开发开关：-Dmcoo.searchlight.custom=false 强制走 entityTranslucent 回退（A/B 对比用）。 */
    private static final boolean USE_CUSTOM =
            !"false".equalsIgnoreCase(System.getProperty("mcoo.searchlight.custom", "true"));
    /** 开发开关：-Dmcoo.searchlight.alpha=N 把三层灯口 alpha 乘 N（调试可见性用）。 */
    private static final float ALPHA_SCALE = alphaScale();

    private static RenderType customType;
    private static RenderPipeline pipeline;
    private static boolean customTried;
    private static boolean customActive;
    private static boolean announced;
    private static boolean irisPathAnnounced;

    private static float alphaScale() {
        String raw = System.getProperty("mcoo.searchlight.alpha", "1.0");
        try {
            return Math.max(0.0f, Math.min(16.0f, Float.parseFloat(raw)));
        } catch (NumberFormatException exception) {
            return 1.0f;
        }
    }

    /**
     * 启动时（客户端 init）构建并**登记**无雾管线。
     *
     * <p>登记是必须的：{@code ShaderManager} 只给 {@code RenderPipelines.getStaticPipelines()}
     * 里的管线编译 shader program；运行时临时 build 而不登记的管线，画的时候没有 program，
     * 表现就是"提交了但什么都不显示"。</p>
     */
    public static void registerPipeline() {
        if (!USE_CUSTOM) {
            McooLightsClient.LOGGER.info("探照灯光束：按 -Dmcoo.searchlight.custom=false 保持 entityTranslucent 回退");
            return;
        }
        try {
            pipeline = RenderPipeline.builder()
                    .withLocation(CUSTOM_PIPELINE)
                    .withVertexShader(CUSTOM_SHADER)
                    .withFragmentShader(CUSTOM_SHADER)
                    .withBindGroupLayout(BindGroupLayouts.MATRICES_PROJECTION)
                    .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR)
                    .withPrimitiveTopology(PrimitiveTopology.QUADS)
                    .withCull(false)
                    // 26.2 用 reverse-Z：DepthStencilState.DEFAULT 就是 GREATER_THAN_OR_EQUAL + 深度写。
                    // 光束半透明不写深度，但比较方向必须是 GREATER（否则整个光束被深度测试丢掉）。
                    .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
                    .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
                    .build();
            RenderPipelinesInvoker.mcoo$register(pipeline);
            // Phase 1：用 Iris 官方 assignPipeline 把这条自建管线登记到 shaderpack 的 BEACON_BEAM
            // 程序上，消掉 “Missing program mcoo_lights:pipeline/searchlight_beam in override list”。
            // Phase 2 起光影下不再使用这条管线（改为 IrisBeamRenderer 自建 GPU Pass），
            // 但无光影路径仍需要它，保留登记以兼容旧日志/旧行为。
            IrisCompat.assignPipeline(pipeline, "BEACON_BEAM");
            McooLightsClient.LOGGER.info(
                    "探照灯自建无雾管线已登记（mcoo_lights:core/searchlight_beam + MATRICES_PROJECTION）");
        } catch (Throwable throwable) {
            pipeline = null;
            McooLightsClient.LOGGER.error("探照灯自建无雾管线登记失败，回退 entityTranslucent", throwable);
        }
    }

    /**
     * 光束 RenderType（**仅无光影路径使用**）。
     *
     * <p>Iris 开 shaderpack 时 {@link #submit} 会在调用本方法之前就改走
     * {@link IrisBeamCollector}，因此这里不再需要任何 shaderpack 分支。</p>
     */
    private static RenderType renderType() {
        if (!customTried) {
            customTried = true;
            if (!USE_CUSTOM || pipeline == null) {
                customActive = false;
                return FALLBACK_TYPE;
            }
            try {
                customType = RenderTypeInvoker.mcoo$create("mcoo_lights_searchlight_beam",
                        RenderSetup.builder(pipeline).createRenderSetup());
                customActive = true;
            } catch (Throwable throwable) {
                McooLightsClient.LOGGER.error("探照灯自建无雾管线创建失败，回退 entityTranslucent", throwable);
                customType = null;
                customActive = false;
            }
        } else {
            customActive = customType != null;
        }
        return customType != null ? customType : FALLBACK_TYPE;
    }

    private SearchlightCone() {
    }

    /** 由实体状态算出光束参数（实体局部坐标）；不是灯罩返回 null。 */
    public static BeamState extract(Display display) {
        if (!(display instanceof Display.BlockDisplay blockDisplay))
            return null;
        // tick 路径（残留清理）可能在实体刚同步、首帧渲染还没跑时调用，renderState 可能还没建好。
        Display.RenderState renderState = display.renderState();
        if (renderState == null)
            return null;
        Display.BlockDisplay.BlockRenderState state = blockDisplay.blockRenderState();
        if (state == null)
            return null;
        BlockState block = state.blockState();
        if (!block.is(Blocks.CONCRETE.yellow()))
            return null;
        Transformation transformation = transformation(renderState);
        if (transformation == null)
            return null;
        Vector3fc scale = transformation.scale();
        if (Math.abs(scale.x() - LENS_SCALE_X) > SCALE_EPSILON
                || Math.abs(scale.y() - LENS_SCALE_Y) > SCALE_EPSILON
                || Math.abs(scale.z() - LENS_SCALE_Z) > SCALE_EPSILON)
            return null;
        int packed = renderState.brightnessOverride();
        boolean on = packed >= 0 && Brightness.unpack(packed).block() >= ON_BLOCK_LIGHT;

        Quaternionf rotation = new Quaternionf(transformation.leftRotation());
        Vector3fc translation = transformation.translation();
        Vector3f half = rotation.transform(new Vector3f(scale).mul(0.5f));
        Vector3f origin = new Vector3f(
                translation.x() + half.x,
                translation.y() + half.y,
                translation.z() + half.z);
        Vector3f direction = rotation.transform(new Vector3f(0.0f, 0.0f, -1.0f)).normalize();
        return new BeamState(origin, direction, on, display.blockPosition());
    }

    /** 灯罩的剔除包围盒扩成整条光束，避免灯在身后时光束被剔除（见 DisplayCullingMixin）。
     *  L 键面板「探照灯」关掉时不扩（不画光束，也就没必要多渲染这盏灯）。 */
    public static AABB cullingBox(Display display) {
        if (!RenderSettings.isSearchlightEnabled())
            return null;
        BeamState beam = extract(display);
        if (beam == null)
            return null;
        BeamConfigStore.BeamConfig config = configFor(display.blockPosition());
        Vector3f start = beam.origin();
        Vector3f end = new Vector3f(start).fma(config.range(), beam.direction());
        // cullingBox 的坐标系是"世界坐标"：extract 给的是实体局部坐标，这里补上实体位置
        double ex = display.getX();
        double ey = display.getY();
        double ez = display.getZ();
        double minX = ex + Math.min(start.x, end.x) - CULL_PADDING - outerRadius(config);
        double minY = ey + Math.min(start.y, end.y) - CULL_PADDING - outerRadius(config);
        double minZ = ez + Math.min(start.z, end.z) - CULL_PADDING - outerRadius(config);
        double maxX = ex + Math.max(start.x, end.x) + CULL_PADDING + outerRadius(config);
        double maxY = ey + Math.max(start.y, end.y) + CULL_PADDING + outerRadius(config);
        double maxZ = ez + Math.max(start.z, end.z) + CULL_PADDING + outerRadius(config);
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    public static void submit(DisplayEntityRenderState state, PoseStack poseStack, SubmitNodeCollector collector) {
        if (!RenderSettings.isSearchlightEnabled())
            return;
        if (!(state instanceof BlockDisplayEntityRenderState))
            return;
        if (!(state instanceof BeamCarrier carrier))
            return;
        // Iris 的阴影贴图 pass 不画光束：既避免"自建管线没有 program"的报错，也避免巨大的锥面投影。
        if (IrisCompat.shadowPass())
            return;
        BeamState beam = carrier.mcoo$beamState();
        if (beam == null || !beam.on())
            return;
        // Iris 开 shaderpack：不再提交任何 RenderType，只把本帧数据登记给 IrisBeamRenderer。
        if (IrisCompat.shadersActive()) {
            if (!IrisAddonConfig.beamEnabled()) {
                // 配置关闭：Iris 光束与旧 RenderType 回退都不画。
                return;
            }
            if (!IrisBeamCollector.stageReady()) {
                // Iris 适配层没挂上（Mixin 未应用）：宁可不画，也不回退到 shaderpack 不认识的自定义 RenderType。
                return;
            }
            try {
                BeamConfigStore.BeamConfig config = configFor(beam.pos());
                BeamOcclusion.Sector[] sectors = BeamOcclusion.sectorsFor(beam.pos(), config);
                IrisBeamCollector.add(new IrisBeamCollector.BeamCandidate(
                        state.x, state.y, state.z, beam, config, sectors));
                if (!irisPathAnnounced) {
                    irisPathAnnounced = true;
                    McooLightsClient.LOGGER.info(
                            "探照灯光束：Iris 光影路径已接管，改为登记 BeamCandidate（不再提交 SubmitNodeCollector / 不再使用 entityTranslucentEmissive）");
                }
            } catch (Throwable throwable) {
                McooLightsClient.LOGGER.error("探照灯光束登记 Iris 候选失败", throwable);
            }
            return;
        }
        try {
            collector.submitCustomGeometry(poseStack, renderType(),
                    (pose, consumer) -> emitCone(pose, consumer, beam));
            if (!announced) {
                announced = true;
                McooLightsClient.LOGGER.info("探照灯锥形光束已绘制（{}）",
                        customActive ? "自建无雾 position_color 管线" : "entityTranslucent 回退");
            }
        } catch (Throwable throwable) {
            McooLightsClient.LOGGER.error("探照灯光束提交失败", throwable);
        }
    }

    private static void emitCone(PoseStack.Pose pose, VertexConsumer consumer, BeamState beam) {
        Vector3f direction = new Vector3f(beam.direction());
        BeamConfigStore.BeamConfig config = configFor(beam.pos());
        // 方块遮挡 + 玻璃透光/染色：N 个扇区的裁剪结果，由 BeamOcclusion 每 4 tick 算一次；
        // null = 满射程的白色光柱（26.26.0 的老行为）。
        BeamOcclusion.Sector[] sectors = BeamOcclusion.sectorsFor(beam.pos(), config);
        Vector3f[] radials = radials(direction);
        int segments = radials.length;
        float range = config.range();
        float tanHalf = (float) Math.tan(Math.toRadians(config.angleDeg() * 0.5f));
        // 亮度是全服共享的每灯参数（D63）：直接乘在灯口 alpha 上，10..150%（100 = 原效果）。
        float brightness = config.brightness() / 100.0f;
        if (brightness <= 0.0f || Float.isNaN(brightness)) {
            return;
        }

        for (float[] layer : LAYERS) {
            float layerFactor = layer[0];
            float apexAlpha = Math.min(1.0f, layer[1] * ALPHA_SCALE * brightness);
            for (int i = 0; i < segments; i++) {
                BeamOcclusion.Sector sector = sectors == null ? null : sectors[i];
                float cut = sector == null ? range : sector.length();
                if (cut <= BEAM_START) {
                    continue;
                }
                // 这个扇区的凸面按玻璃交界面切成几段：玻璃前白色，过后乘上玻璃颜色。
                float[] crossings = sector == null ? NO_CROSSINGS : sector.crossings();
                int[] colors = sector == null ? WHITE_ONLY : sector.colors();
                Vector3f right = radials[i];
                Vector3f left = radials[(i + segments - 1) % segments];
                float t0 = BEAM_START;
                for (int k = 0; k < colors.length; k++) {
                    float t1 = k < crossings.length ? crossings[k] : cut;
                    if (t1 > t0) {
                        band(consumer, pose, beam.origin(), direction, right, left, tanHalf, layerFactor,
                                apexAlpha, cut, t0, t1, colors[k]);
                        t0 = t1;
                    }
                }
            }
        }
    }

    /** 锥面上的一个轴向区间（t0→t1）在角度 left→right 之间的一小片。t = −0.5 时收敛到灯口顶点。 */
    private static void band(VertexConsumer consumer, PoseStack.Pose pose, Vector3f origin, Vector3f axis,
                             Vector3f right, Vector3f left, float tanHalf, float layerFactor,
                             float apexAlpha, float cut, float t0, float t1, int rgb) {
        float alpha0 = alphaAt(apexAlpha, cut, t0);
        float alpha1 = alphaAt(apexAlpha, cut, t1);
        vertex(consumer, pose, conePoint(origin, axis, right, tanHalf, layerFactor, t0), axis, rgb, alpha0);
        vertex(consumer, pose, conePoint(origin, axis, left, tanHalf, layerFactor, t0), axis, rgb, alpha0);
        vertex(consumer, pose, conePoint(origin, axis, left, tanHalf, layerFactor, t1), axis, rgb, alpha1);
        vertex(consumer, pose, conePoint(origin, axis, right, tanHalf, layerFactor, t1), axis, rgb, alpha1);
    }

    /** 轴向长度 axial 处的锥面点：origin + axis*t + radial*tan(半角)*(t+0.5)*层系数。 */
    private static Vector3f conePoint(Vector3f origin, Vector3f axis, Vector3f radial,
                                      float tanHalf, float layerFactor, float axial) {
        float radius = tanHalf * (axial - BEAM_START) * layerFactor;
        return new Vector3f(origin).fma(axial, axis).fma(radius, radial);
    }

    /** 灯口 alpha 到该扇区末端 0 的线性衰减（和 26.26.0 的单三角形插值一致）。Iris 光束 Pass 复用。 */
    public static float alphaAt(float apexAlpha, float cut, float axial) {
        float alpha = apexAlpha * (cut - axial) / (cut - BEAM_START);
        return Math.max(0.0f, Math.min(1.0f, alpha));
    }

    private static void vertex(VertexConsumer consumer, PoseStack.Pose pose, Vector3f p, Vector3f normal,
                               int rgb, float alpha) {
        VertexConsumer vertex = consumer.addVertex(pose, p.x, p.y, p.z)
                .setColor(((rgb >> 16) & 0xFF) / 255.0f, ((rgb >> 8) & 0xFF) / 255.0f,
                        (rgb & 0xFF) / 255.0f, Math.max(0.0f, Math.min(1.0f, alpha)));
        if (!customActive) {
            // 回退的 entityTranslucent 需要 UV / overlay / 光照 / 法线；自建管线只有 Position + Color，
            // 多写的属性会被 BufferBuilder 当成不存在而跳过（这里直接不写，省一次判空）。
            vertex.setUv(0.5f, 0.5f)
                    .setOverlay(OverlayTexture.NO_OVERLAY)
                    .setLight(FULL_BRIGHT)
                    .setNormal(pose, normal.x, normal.y, normal.z);
        }
    }

    private static Transformation transformation(Display.RenderState renderState) {
        try {
            return renderState.transformation().get(1.0f);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    /** 实体局部坐标下的光束参数。 */
    public record BeamState(Vector3f origin, Vector3f direction, boolean on, BlockPos pos) {
    }

    /** 由 {@code DisplayEntityRenderStateMixin} 实现，用来把 extract 结果带到 submit。 */
    public interface BeamCarrier {
        BeamState mcoo$beamState();

        void mcoo$setBeamState(BeamState state);
    }
}
