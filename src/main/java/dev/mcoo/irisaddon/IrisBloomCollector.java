package dev.mcoo.irisaddon;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.WeakHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.SingleVariant;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.mcoo.irisaddon.mixin.iris.BlockModelRenderStateAccessor;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.entity.state.BlockDisplayEntityRenderState;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.util.ARGB;
import net.minecraft.util.Brightness;
import net.minecraft.world.entity.Display;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Iris 光影下的 Block Display Bloom 候选队列（<b>无任何 {@code net.irisshaders.*} 依赖</b>）。
 *
 * <p>本类只做三件事：</p>
 * <ol>
 *   <li>从 {@link BlockDisplayEntityRenderState#renderState} 读取
 *       {@code brightnessOverride()}，按连续亮度曲线算出本帧强度；</li>
 *   <li>在 {@code BlockDisplayRenderer#submitInner} 的 PoseStack 上，把
 *       {@link BlockModelRenderState} 里真实的 {@link BakedQuad} 顶点变换到
 *       “相机相对世界空间”，保留真实 UV 与 tint；</li>
 *   <li>把顶点流登记给 {@link EmissionMaskRenderer} 绘制。</li>
 * </ol>
 *
 * <h2>为什么不是包围盒</h2>
 * <p>26.2 的 Block Display 仍然走原版 {@code BlockModelRenderState#submit}：
 * {@code modelParts} 是真实的 {@link BlockStateModelPart} 列表，每个 part 按
 * {@link Direction}（外加 {@code null} 无朝向面）给出 {@link BakedQuad}。
 * 每个 quad 有 4 个 local position + 4 个 packed UV + {@code tintIndex}。
 * 这里按 {@code (PoseStack × BlockModelRenderState.transformation)} 变换后写入
 * 顶点流，所以栅栏、灯笼、火把、楼梯、末地烛等非立方体模型会保留真实轮廓。
 * 只有 {@code specialRenderer}、没有静态 quad 的模型（箱子/床等）自然得到 0 个
 * 三角形并被跳过，不会崩。</p>
 *
 * <h2>亮度曲线</h2>
 * <pre>
 *   effective &lt; minBrightness          → 不进入候选（4 在默认 8 下无光晕）
 *   L         = effective / 15
 *   threshold = max(0, (minBrightness - 0.5) / 15)
 *   norm      = clamp((L - threshold) / (1 - threshold), 0, 1)
 *   intensity = strength * pow(norm, gamma)
 * </pre>
 * <p>{@code effective} 取 {@code max(block, sky)}，两个分量都保留在
 * {@link #lastBlockLight()} / {@link #lastSkyLight()} 供诊断；阈值减 0.5 是为了
 * 让 {@code effective == minBrightness} 时仍有非零的柔和光晕。</p>
 *
 * <p>候选只在 Iris 光影开启、非 Shadow Pass、Bloom 配置开启且阶段钩子已经挂上时收集。
 * 原 Block Display 的渲染路径完全不动：本类只读状态。</p>
 *
 * <p><b>26.2 + Sodium / Fabric FRAPI 的真实运行期路径：</b>Sodium 0.9.1 的 FRAPI 会把方块模型预烘焙成
 * {@code BlockModelRenderState.mesh}（{@code MutableMeshImpl}），并把 {@code modelParts} 置空。
 * 这种情况下本类通过反射读取该 {@code MeshView} 的 {@code QuadView}（真实顶点位置、UV、tintIndex），
 * 再乘 submit 阶段的 PoseStack；没有 Sodium 时则直接读 {@code modelParts} 的 {@code BakedQuad}。
 * 两条路径都保留真实模型轮廓，绝不使用 1x1x1 包围盒；只有 specialRenderer 的模型安全跳过。
 */
public final class IrisBloomCollector {
    private static final Logger LOGGER = LoggerFactory.getLogger("Clair de Mcoo");
    /** 每个顶点：position(3) + uv(2) + tint(3) + intensity(1)。 */
    public static final int FLOATS_PER_VERTEX = 9;

    private static final float EMISSION_HDR_GAIN = 5.0F;

    /**
     * 反射兜底：26.2 的 {@code BlockModelRenderState} 字段在开发环境里没有混淆，
     * {@code @Accessor} 正常时优先走它；如果某些运行环境里 Accessor 返回 null
     * （字段被其他 Mixin 替换 / 类加载顺序异常），这里仍能读到真实字段。
     * 只读、只缓存 Field，不写原对象。
     */
    private static final Field FIELD_MODEL_PARTS = findField("modelParts");
    private static final Field FIELD_TRANSFORMATION = findField("transformation");
    private static final Field FIELD_MESH = findField("mesh");

    private static final List<BloomCandidate> CANDIDATES = new ArrayList<>();
    private static final WeakHashMap<Display, Lamp> LAMPS = new WeakHashMap<>();
    private static final IdentityHashMap<BlockState, Geometry> MODELS = new IdentityHashMap<>();
    private static BlockStateModelSet modelSet;
    private static int cacheGeneration = 1;
    private static final int[] NO_TINT = new int[0];
    private static final boolean BENCH = Boolean.getBoolean("mcoo.irisaddon.benchLog");
    private static long modelHits, modelMisses, poseHits, collectNanos;

    private record Geometry(float[] vertices, int quads, boolean frapi) {}

    public static final class Lamp {
        private int entityId;
        private int generation;
        private BlockState block;
        private int color;
        private long position;
        private Geometry model;
        private final Matrix4f rotation = new Matrix4f();
        private float[] oriented;
        private final float[] light = new float[7];
    }

    public static void extract(Display display, BloomCarrier carrier) {
        carrier.mcooIris$setLamp(null);
        carrier.mcooIris$setEmissiveColor(0);
        carrier.mcooIris$setBloomIntensity(0);
        if (!(display instanceof Display.BlockDisplay block) || display.renderState() == null
                || display.renderState().brightnessOverride() < 0
                || (!IrisAddonConfig.bloomEnabled() && !IrisAddonConfig.starburstEnabled() && ClairHdrApiV2.listeners.isEmpty())
                || !IrisCompat.shadersActive() || IrisCompat.shadowPass()) return;
        float intensity = computeIntensity(display);
        if (!(intensity > 0)) return;
        var current = block.blockRenderState();
        if (current == null || current.blockState() == null) return;
        Lamp lamp;
        if (display instanceof BlockDisplayPerfCache.Carrier perfCarrier) {
            lamp = perfCarrier.mcooIris$cachedLamp();
            if (lamp == null) {
                lamp = new Lamp();
                perfCarrier.mcooIris$setCachedLamp(lamp);
            }
        } else {
            lamp = LAMPS.computeIfAbsent(display, ignored -> new Lamp());
        }
        lamp.entityId = display.getId();
        long position = display.blockPosition().asLong();
        if (lamp.generation != cacheGeneration || lamp.block != current.blockState() || lamp.position != position) {
            lamp.generation = cacheGeneration;
            lamp.block = current.blockState();
            lamp.position = position;
            lamp.color = emissiveColor(display, lamp.block);
            lamp.model = null;
        }
        carrier.mcooIris$setBloomIntensity(intensity);
        carrier.mcooIris$setEmissiveColor(lamp.color);
        carrier.mcooIris$setLamp(lamp);
    }

    static void resetCache() {
        cacheGeneration++;
        LAMPS.clear();
        MODELS.clear();
        modelSet = null;
    }
    /** 同一帧同一个 renderState 只登记一次，避免 Iris 多 pass 时重复叠光。 */
    private static final Set<BlockDisplayEntityRenderState> SEEN =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private static float[] mesh = new float[4096 * FLOATS_PER_VERTEX];
    private static int meshFloatCount;
    private static volatile boolean stageReady;
    private static int frame;
    private static int lastBlockLight = -1;
    private static int lastSkyLight = -1;
    private static int lastEffectiveLight = -1;
    private static boolean loggedSpecialOnly;
    private static boolean loggedExtract;
    private static boolean loggedSubmit;
    private static boolean loggedSkipShaders;
    private static boolean loggedSkipConfig;
    private static boolean loggedSkipIntensity;
    private static boolean loggedSeen;
    private static boolean loggedEmptyModel;
    private static boolean loggedNoParts;
    private static boolean loggedNoVertices;
    private static boolean loggedFirstCandidate;
    private static boolean loggedMesh;
    private static boolean meshReflectionFailed;

    // Sodium / Fabric FRAPI（可选运行期存在）的 MeshView 反射入口；没有 Sodium 时为 null。
    private static Method meshForEach;
    private static Method meshSize;
    private static Method quadX;
    private static Method quadY;
    private static Method quadZ;
    private static Method quadU;
    private static Method quadV;
    private static Method quadColor;
    private static Method quadTintIndex;

    private IrisBloomCollector() {
    }

    private static Field findField(String name) {
        try {
            Field field = BlockModelRenderState.class.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static Object readField(Object target, Field field) {
        if (target == null || field == null) {
            return null;
        }
        try {
            return field.get(target);
        } catch (Throwable throwable) {
            return null;
        }
    }


    public static void setStageReady(boolean ready) {
        stageReady = ready;
    }

    /** Iris 阶段钩子是否已经挂上（由 {@code IrisStageHooks} 置位）。 */
    public static boolean stageReady() {
        return stageReady;
    }

    /** 新的一帧：清空上一帧候选与顶点流。 */
    public static void beginFrame() {
        var current = Minecraft.getInstance().getModelManager().getBlockStateModelSet();
        if (current != modelSet) {
            resetCache();
            modelSet = current;
        }
        if (BENCH && frame > 0 && frame % 120 == 0) {
            LOGGER.info("[Lamps] 120 frames: cachedModels={} modelHits={} modelBuilds={} poseHits={} collectUs/frame={}",
                    MODELS.size(), modelHits, modelMisses, poseHits, collectNanos / 120000);
            modelHits = modelMisses = poseHits = collectNanos = 0;
        }
        CANDIDATES.clear();
        SEEN.clear();
        meshFloatCount = 0;
        frame++;
    }

    public static void clear() {
        CANDIDATES.clear();
        SEEN.clear();
        meshFloatCount = 0;
    }

    public static List<BloomCandidate> candidates() {
        return CANDIDATES;
    }

    public static int size() {
        return CANDIDATES.size();
    }

    public static int frame() {
        return frame;
    }

    public static float[] mesh() {
        return mesh;
    }

    public static int meshFloatCount() {
        return meshFloatCount;
    }

    public static int meshVertexCount() {
        return meshFloatCount / FLOATS_PER_VERTEX;
    }

    public static boolean hasGeometry() {
        return meshFloatCount > 0;
    }

    public static int lastBlockLight() {
        return lastBlockLight;
    }

    public static int lastSkyLight() {
        return lastSkyLight;
    }

    public static int lastEffectiveLight() {
        return lastEffectiveLight;
    }

    public static float emissionHdrGain() {
        return EMISSION_HDR_GAIN;
    }

    /**
     * 连续亮度响应。{@code packed < 0} 表示 Display 没有设置 brightness override，
     * 不属于发光候选；否则按任务书 §6.2 的曲线返回强度。
     */
    public static float intensityFor(int packed) {
        if (packed < 0) {
            return 0.0F;
        }
        Brightness brightness = Brightness.unpack(packed);
        int block = brightness.block();
        int sky = brightness.sky();
        int effective = Math.max(block, sky);
        lastBlockLight = block;
        lastSkyLight = sky;
        lastEffectiveLight = effective;

        float minBrightness = IrisAddonConfig.bloomMinBrightness();
        if (effective < minBrightness) {
            return 0.0F;
        }
        float strength = IrisAddonConfig.bloomStrength();
        float gamma = IrisAddonConfig.bloomGamma();
        if (!(strength > 0.0F) || !(gamma > 0.0F)) {
            return 0.0F;
        }
        float l = effective / 15.0F;
        float threshold = Math.max(0.0F, (minBrightness - 0.5F) / 15.0F);
        float denominator = 1.0F - threshold;
        if (denominator <= 1.0E-6F) {
            return 0.0F;
        }
        float norm = clamp((l - threshold) / denominator, 0.0F, 1.0F);
        return strength * (float) Math.pow(norm, gamma);
    }

    /** 在提取阶段根据展示实体所在位置的实际天空光降低白昼辉光。 */
    public static float computeIntensity(Display display) {
        if (display == null) {
            return 0.0F;
        }
        Display.RenderState renderState = display.renderState();
        if (renderState == null) {
            return 0.0F;
        }
        int packed = renderState.brightnessOverride();
        if (!loggedExtract) {
            loggedExtract = true;
            String block = "?";
            if (display instanceof Display.BlockDisplay blockDisplay
                    && blockDisplay.blockRenderState() != null) {
                block = String.valueOf(blockDisplay.blockRenderState().blockState());
            }
            LOGGER.info("[clair_de_mcoo] Bloom extract 首次：display={} block={} brightnessOverride={} "
                            + "shadersActive={} shadow={} bloomEnabled={} stageReady={}",
                    display.getType(), block, packed, IrisCompat.shadersActive(), IrisCompat.shadowPass(),
                    IrisAddonConfig.bloomEnabled(), stageReady());
        }
        float intensity = intensityFor(packed);
        var level = display.level();
        if (intensity <= 0 || level.dimension() != net.minecraft.world.level.Level.OVERWORLD) return intensity;
        int daylight = level.getBrightness(net.minecraft.world.level.LightLayer.SKY, display.blockPosition())
                - level.getSkyDarken();
        return intensity * (1f - .45f * Math.clamp((daylight - 5f) / 10f, 0f, 1f));
    }

    /**
     * Round 4: 星芒用的发光强度（与 Bloom 的 {@code bloom.strength}/{@code gamma} 解耦）。
     *
     * <p>亮度 8 以上开始产生星芒，15 时达到满强度；即使 Bloom 被关掉，
     * 小灯的星芒也照常工作。</p>
     */
    public static float starburstIntensityFor(int packed) {
        if (packed < 0) {
            return 0.0F;
        }
        Brightness brightness = Brightness.unpack(packed);
        int effective = Math.max(brightness.block(), brightness.sky());
        float minB = IrisAddonConfig.starburstMinBrightness();
        if (effective < minB) {
            return 0.0F;
        }
        float denom = Math.max(1.0F, 15.0F - minB + 1.0F);
        float norm = clamp((effective - minB + 1.0F) / denom, 0.0F, 1.0F);
        return 0.40F + 0.60F * norm;
    }

    /**
     * 方块主色（{@code BlockState#getMapColor} 归一化提亮）与暖白混合，作为星芒色相。
     *
     * @return {@code 0xRRGGBB}；非 Block Display / 无方块状态时返回 {@code 0}（调用方用暖白兜底）
     */
    public static int computeEmissiveColor(Display display) {
        if (!(display instanceof Display.BlockDisplay blockDisplay)) {
            return 0;
        }
        try {
            Display.BlockDisplay.BlockRenderState renderState = blockDisplay.blockRenderState();
            if (renderState == null) {
                return 0;
            }
            BlockState blockState = renderState.blockState();
            if (blockState == null) {
                return 0;
            }
            return emissiveColor(display, blockState);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static int emissiveColor(Display display, BlockState blockState) {
        try {
            MapColor mapColor = blockState.getMapColor(display.level(), display.blockPosition());
            int rgb = mapColor == null ? 0 : (mapColor.col & 0xFFFFFF);
            if (rgb == 0) {
                return 0;
            }
            float r = ((rgb >> 16) & 0xFF) / 255.0F;
            float g = ((rgb >> 8) & 0xFF) / 255.0F;
            float b = (rgb & 0xFF) / 255.0F;
            // MapColor is deliberately dark (map shading); pull it toward a warm white light
            // colour without losing the block's hue (orange lantern, light-blue sea lantern...).
            r = r * 0.62F + 0.38F;
            g = g * 0.62F + 0.35F;
            b = b * 0.62F + 0.27F;
            float peak = Math.max(r, Math.max(g, b));
            if (peak <= 1.0E-4F) {
                return 0;
            }
            r /= peak;
            g /= peak;
            b /= peak;
            return ((int) Math.round(r * 255.0F) << 16)
                    | ((int) Math.round(g * 255.0F) << 8)
                    | (int) Math.round(b * 255.0F);
        } catch (Throwable throwable) {
            return 0;
        }
    }

    /**
     * 由 {@code BlockDisplayRenderer#submitInner} HEAD 调用。
     *
     * <p>{@code poseStack} 此时已经包含 Display 实体的位置、朝向（billboard/entity rotation）
     * 与 Display transformation，但还没有乘 {@code BlockModelRenderState.transformation}
     * （后者在 {@code BlockModelRenderState#submitModel} 内部才乘）。这里按原版顺序补上，
     * 因此提取到的每个顶点与屏幕上原模型的位置逐像素一致。</p>
     */
    public static void collect(BlockDisplayEntityRenderState state, PoseStack poseStack, float intensity) {
        if (!(intensity > 0)) return;
        long start = BENCH ? System.nanoTime() : 0;
        try {
            collectGeometry(state, poseStack, intensity);
        } finally {
            if (BENCH) collectNanos += System.nanoTime() - start;
        }
    }

    private static void collectGeometry(BlockDisplayEntityRenderState state, PoseStack poseStack, float intensity) {
        if (state == null || poseStack == null) {
            return;
        }
        if (!loggedSubmit) {
            loggedSubmit = true;
            int packed = state.renderState == null ? Integer.MIN_VALUE
                    : state.renderState.brightnessOverride();
            LOGGER.info("[clair_de_mcoo] Bloom submitInner 首次：brightnessOverride={} intensity={} "
                            + "shadersActive={} shadow={} bloomEnabled={} stageReady={}",
                    packed, intensity, IrisCompat.shadersActive(), IrisCompat.shadowPass(),
                    IrisAddonConfig.bloomEnabled(), stageReady());
        }
        if (!IrisCompat.shadersActive() || IrisCompat.shadowPass()) {
            if (!loggedSkipShaders) {
                loggedSkipShaders = true;
                LOGGER.info("[clair_de_mcoo] Bloom 候选跳过：shadersActive={} shadowPass={}",
                        IrisCompat.shadersActive(), IrisCompat.shadowPass());
            }
            return;
        }
        if ((!IrisAddonConfig.bloomEnabled() && !IrisAddonConfig.starburstEnabled() && ClairHdrApiV2.listeners.isEmpty()) || !stageReady()) {
            if (!loggedSkipConfig) {
                loggedSkipConfig = true;
                LOGGER.info("[clair_de_mcoo] Bloom 候选跳过：bloomEnabled={} starburstEnabled={} stageReady={}",
                        IrisAddonConfig.bloomEnabled(), IrisAddonConfig.starburstEnabled(), stageReady());
            }
            return;
        }
        if (!(intensity > 0.0F) || !Float.isFinite(intensity)) {
            if (!loggedSkipIntensity) {
                loggedSkipIntensity = true;
                LOGGER.info("[clair_de_mcoo] Bloom 候选跳过：intensity={}（brightnessOverride={}）",
                        intensity, state.renderState == null ? "null"
                                : state.renderState.brightnessOverride());
            }
            return;
        }
        if (!SEEN.add(state)) {
            if (!loggedSeen) {
                loggedSeen = true;
                LOGGER.info("[clair_de_mcoo] Bloom 候选跳过：同一 renderState 本帧已登记");
            }
            return;
        }
        BlockModelRenderState blockModel = state.blockModel;
        if (blockModel == null || blockModel.isEmpty()) {
            if (!loggedEmptyModel) {
                loggedEmptyModel = true;
                LOGGER.info("[clair_de_mcoo] Bloom 候选跳过：blockModel 空");
            }
            return;
        }
        BlockModelRenderStateAccessor accessor = (BlockModelRenderStateAccessor) (Object) blockModel;
        int[] tints = blockModel.tintLayers() == null || blockModel.tintLayers().isEmpty()
                ? NO_TINT : blockModel.tintLayers().toIntArray();
        Matrix4f pose = new Matrix4f(poseStack.last().pose());
        List<BlockStateModelPart> parts = accessor.mcooIris$modelParts();
        if (parts == null && readField(blockModel, FIELD_MODEL_PARTS) instanceof List<?> list) {
            @SuppressWarnings("unchecked")
            List<BlockStateModelPart> cast = (List<BlockStateModelPart>) list;
            parts = cast;
        }
        Lamp lamp = state instanceof BloomCarrier carrier ? carrier.mcooIris$lamp() : null;
        // Only share un-tinted, single-variant baked models. Dynamic and weighted
        // models keep the original per-submit geometry and tint path.
        if (lamp != null && modelSet != null && tints.length == 0 && modelSet.get(lamp.block) instanceof SingleVariant) {
            boolean frapi = parts == null || parts.isEmpty();
            Object source = frapi ? readField(blockModel, FIELD_MESH) : null;
            if (!frapi || source != null) {
                Matrix4fc transform = accessor.mcooIris$transformation();
                if (!frapi && transform != null) pose.mul(transform);
                if (collectCached(lamp, state, pose, intensity, parts, source)) return;
                if (!frapi && transform != null) pose.set(poseStack.last().pose());
            }
        }
        if (parts == null || parts.isEmpty()) {
            // Sodium / Fabric FRAPI 运行期会把真实模型烘焙进 BlockModelRenderState.mesh，
            // 并把 modelParts 置空。这里读取这个 Mesh 的 QuadView（真实位置/UV/tint），
            // 仍然不是包围盒，也不会影响原对象渲染。
            Object mesh = readField(blockModel, FIELD_MESH);
            if (mesh != null) {
                int firstFloat = meshFloatCount;
                int startVertex = meshFloatCount / FLOATS_PER_VERTEX;
                int addedVertexCount = appendMeshQuads(mesh, pose, tints, intensity);
                if (addedVertexCount > 0) {
                    int emCol = state instanceof BloomCarrier carrier ? carrier.mcooIris$emissiveColor() : 0;
                    CANDIDATES.add(new BloomCandidate(intensity, firstFloat, meshFloatCount - firstFloat,
                            startVertex, addedVertexCount, emCol, null));
                    registerStarburst(state, firstFloat, meshFloatCount);
                    if (!loggedFirstCandidate) {
                        loggedFirstCandidate = true;
                        LOGGER.info("[clair_de_mcoo] Bloom 候选首次登记（FRAPI Mesh）：intensity={} "
                                        + "vertices={} meshSize={} meshClass={}",
                                intensity, addedVertexCount, meshSize(mesh),
                                mesh.getClass().getName());
                    }
                    return;
                }
                meshFloatCount = firstFloat;
            }
            if (!loggedNoParts) {
                loggedNoParts = true;
                LOGGER.info("[clair_de_mcoo] Bloom 候选跳过：没有静态 quad（modelParts={}, mesh={}）",
                        parts == null ? "null" : String.valueOf(parts.size()),
                        mesh == null ? "null" : mesh.getClass().getName());
            }
            if (!loggedSpecialOnly) {
                loggedSpecialOnly = true;
                // 只有 specialRenderer / 无静态 quad 的模型：不生成 Bloom，但绝不影响原对象。
                // 这里不打 warn，避免箱子/床等模型刷屏。
            }
            return;
        }
        Matrix4fc transformation = accessor.mcooIris$transformation();
        if (transformation == null && readField(blockModel, FIELD_TRANSFORMATION) instanceof Matrix4fc reflected) {
            transformation = reflected;
        }
        if (transformation != null) {
            pose.mul(transformation);
        }

        int firstFloat = meshFloatCount;
        int startVertex = meshFloatCount / FLOATS_PER_VERTEX;
        int addedVertexCount = appendPartQuads(parts, pose, tints, intensity);
        if (addedVertexCount <= 0) {
            meshFloatCount = firstFloat;
            if (!loggedNoVertices) {
                loggedNoVertices = true;
                LOGGER.info("[clair_de_mcoo] Bloom 候选跳过：parts={} tints={} 但没有产生任何三角形",
                        parts.size(), tints.length);
            }
            return;
        }
        int emCol = state instanceof BloomCarrier carrier ? carrier.mcooIris$emissiveColor() : 0;
        CANDIDATES.add(new BloomCandidate(intensity, firstFloat, meshFloatCount - firstFloat,
                startVertex, addedVertexCount, emCol, null));
        registerStarburst(state, firstFloat, meshFloatCount);
        if (!loggedFirstCandidate) {
            loggedFirstCandidate = true;
            LOGGER.info("[clair_de_mcoo] Bloom 候选首次登记：intensity={} parts={} vertices={} "
                            + "blockLight={} skyLight={} effective={}",
                    intensity, parts.size(), addedVertexCount, lastBlockLight, lastSkyLight,
                    lastEffectiveLight);
        }
    }

    private static boolean collectCached(Lamp lamp, BlockDisplayEntityRenderState state, Matrix4f pose,
                                         float intensity, List<BlockStateModelPart> parts, Object source) {
        int start = meshFloatCount;
        if (source != null) initMeshReflection();
        int count = source == null ? -1 : meshSize(source);
        if (source != null && count <= 0) return false;
        Geometry model = MODELS.get(lamp.block);
        if (model == null || model.frapi != (source != null) || model.quads != count) {
            if (MODELS.size() >= 512 || count > 128) return false;
            Matrix4f identity = new Matrix4f();
            int n = source == null ? appendPartQuads(parts, identity, NO_TINT, 1)
                    : appendMeshQuads(source, identity, NO_TINT, 1);
            int end = meshFloatCount;
            meshFloatCount = start;
            if (n <= 0 || n > 768) return false;
            model = new Geometry(Arrays.copyOfRange(mesh, start, end), count, source != null);
            MODELS.put(lamp.block, model);
            modelMisses++;
        } else modelHits++;
        float tx = pose.m30(), ty = pose.m31(), tz = pose.m32();
        pose.setTranslation(0, 0, 0);
        int size = model.vertices.length;
        if (model != lamp.model || !pose.equals(lamp.rotation)) {
            lamp.model = model;
            lamp.rotation.set(pose);
            if (lamp.oriented == null || lamp.oriented.length != size) lamp.oriented = new float[size];
            System.arraycopy(model.vertices, 0, lamp.oriented, 0, size);
            Vector3f v = new Vector3f();
            for (int i = 0; i < size; i += FLOATS_PER_VERTEX) {
                float[] g = lamp.oriented;
                pose.transformPosition(g[i], g[i+1], g[i+2], v);
                g[i] = v.x; g[i+1] = v.y; g[i+2] = v.z;
            }
            measureLight(lamp.oriented, 0, size, lamp.color, lamp.light);
        } else poseHits++;
        ensureCapacity(start + size);
        System.arraycopy(lamp.oriented, 0, mesh, start, size);
        meshFloatCount += size;
        for (int i = start; i < meshFloatCount; i += FLOATS_PER_VERTEX) {
            mesh[i] += tx; mesh[i+1] += ty; mesh[i+2] += tz; mesh[i+8] = intensity;
        }
        float[] light = lamp.light;
        float x = tx + light[0], y = ty + light[1], z = tz + light[2];
        CANDIDATES.add(new BloomCandidate(intensity, start, size, start / FLOATS_PER_VERTEX,
                size / FLOATS_PER_VERTEX, lamp.color, new Light(x,y,z,light[3],light[4],light[5],light[6])));
        if ((IrisAddonConfig.starburstEnabled() || !ClairHdrApiV2.listeners.isEmpty()) && light[3] > 0.01f && light[3] <= 2 && state.renderState != null) {
            float star = starburstIntensityFor(state.renderState.brightnessOverride());
            if (star > 0) IrisPointLightCollector.addDisplay(new IrisPointLightCollector.PointLight(x,y,z,
                    0,0,1,light[3],light[3],light[4],light[5],light[6],star,1,true,true,false,lamp.entityId));
        }
        return true;
    }

    /**
     * Round 4: 把本帧这个小发光 BlockDisplay 登记成一颗星芒光源。
     *
     * <p>顶点已经按真实模型展开并写在 {@code mesh[firstFloat, endFloat)}；这里扫描这一小段顶点求
     * 真实模型 AABB 中心 + 包围球半径 + 平均 tint，再与方块主色相乘得到星芒色。真正的
     * “屏幕投影直径 ≤ 42 px 且 worldRadius ≤ 0.95” 过滤在
     * {@link IrisPointLightRenderer} 里做（那里才有投影矩阵）。</p>
     */
    private static void registerStarburst(BlockDisplayEntityRenderState state, int firstFloat, int endFloat) {
        if ((!IrisAddonConfig.starburstEnabled() && ClairHdrApiV2.listeners.isEmpty()) || state == null || endFloat <= firstFloat) {
            return;
        }
        int packed = state.renderState == null ? -1 : state.renderState.brightnessOverride();
        float intensity = starburstIntensityFor(packed);
        if (!(intensity > 0.0F)) {
            return;
        }
        float minX = Float.MAX_VALUE;
        float minY = Float.MAX_VALUE;
        float minZ = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE;
        float maxY = -Float.MAX_VALUE;
        float maxZ = -Float.MAX_VALUE;
        float sumR = 0.0F;
        float sumG = 0.0F;
        float sumB = 0.0F;
        int vertices = 0;
        for (int i = firstFloat; i + FLOATS_PER_VERTEX <= endFloat; i += FLOATS_PER_VERTEX) {
            float x = mesh[i];
            float y = mesh[i + 1];
            float z = mesh[i + 2];
            if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
                continue;
            }
            minX = Math.min(minX, x);
            minY = Math.min(minY, y);
            minZ = Math.min(minZ, z);
            maxX = Math.max(maxX, x);
            maxY = Math.max(maxY, y);
            maxZ = Math.max(maxZ, z);
            sumR += mesh[i + 5];
            sumG += mesh[i + 6];
            sumB += mesh[i + 7];
            vertices++;
        }
        if (vertices <= 0) {
            return;
        }
        float dx = maxX - minX;
        float dy = maxY - minY;
        float dz = maxZ - minZ;
        float radius = 0.5F * (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (!(radius > 0.01F) || radius > 2.0F) {
            return;
        }
        float centerX = (minX + maxX) * 0.5F;
        float centerY = (minY + maxY) * 0.5F;
        float centerZ = (minZ + maxZ) * 0.5F;

        int base = state instanceof BloomCarrier carrier ? carrier.mcooIris$emissiveColor() : 0;
        if (base == 0) {
            base = 0xFFE8C8; // warm white fallback
        }
        float tr = (sumR / vertices) * (((base >> 16) & 0xFF) / 255.0F);
        float tg = (sumG / vertices) * (((base >> 8) & 0xFF) / 255.0F);
        float tb = (sumB / vertices) * ((base & 0xFF) / 255.0F);
        float peak = Math.max(tr, Math.max(tg, tb));
        if (peak <= 1.0E-4F) {
            tr = 1.0F;
            tg = 0.91F;
            tb = 0.78F;
        } else {
            tr /= peak;
            tg /= peak;
            tb /= peak;
        }
        Lamp lamp = state instanceof BloomCarrier carrier ? carrier.mcooIris$lamp() : null;
        IrisPointLightCollector.addDisplay(new IrisPointLightCollector.PointLight(
                centerX, centerY, centerZ,
                0.0F, 0.0F, 1.0F,
                radius, radius,
                clamp(tr, 0.0F, 1.0F), clamp(tg, 0.0F, 1.0F), clamp(tb, 0.0F, 1.0F),
                intensity, 1.0F, true, true, false, lamp == null ? 0 : lamp.entityId));
    }

    private static void initMeshReflection() {
        if (meshForEach != null || meshReflectionFailed) {
            return;
        }
        try {
            Class<?> meshView = Class.forName("net.fabricmc.fabric.api.client.renderer.v1.mesh.MeshView");
            Class<?> quadView = Class.forName("net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadView");
            meshForEach = meshView.getMethod("forEach", Consumer.class);
            meshSize = meshView.getMethod("size");
            quadX = quadView.getMethod("x", int.class);
            quadY = quadView.getMethod("y", int.class);
            quadZ = quadView.getMethod("z", int.class);
            quadU = quadView.getMethod("u", int.class);
            quadV = quadView.getMethod("v", int.class);
            quadColor = quadView.getMethod("color", int.class);
            quadTintIndex = quadView.getMethod("tintIndex");
        } catch (Throwable throwable) {
            meshReflectionFailed = true;
            LOGGER.warn("[clair_de_mcoo] Bloom: FRAPI Mesh 反射不可用（将只走 BakedQuad 路径）", throwable);
        }
    }

    private static int meshSize(Object mesh) {
        if (mesh == null || meshSize == null) {
            return -1;
        }
        try {
            return (int) meshSize.invoke(mesh);
        } catch (Throwable throwable) {
            return -1;
        }
    }

    private static int appendMeshQuads(Object mesh, Matrix4f pose, int[] tints, float intensity) {
        initMeshReflection();
        if (meshForEach == null) {
            return 0;
        }
        MeshConsumer consumer = new MeshConsumer(pose, tints, intensity);
        try {
            meshForEach.invoke(mesh, consumer);
        } catch (Throwable throwable) {
            if (!loggedMesh) {
                loggedMesh = true;
                LOGGER.warn("[clair_de_mcoo] Bloom: 遍历 FRAPI Mesh 失败", throwable);
            }
            return 0;
        }
        if (!loggedMesh) {
            loggedMesh = true;
            LOGGER.info("[clair_de_mcoo] Bloom FRAPI Mesh：size={} vertices={}",
                    meshSize(mesh), consumer.addedVertices);
        }
        return consumer.addedVertices;
    }

    private static final class MeshConsumer implements Consumer<Object> {
        private final Matrix4f pose;
        private final int[] tints;
        private final float intensity;
        private int addedVertices;
private MeshConsumer(Matrix4f pose, int[] tints, float intensity) {
            this.pose = pose;
            this.tints = tints;
            this.intensity = intensity;
        }

        @Override
        public void accept(Object quad) {
            try {
                int tintIndex = (int) quadTintIndex.invoke(quad);
                int argb = (int) quadColor.invoke(quad, 0);
                if (argb == 0) {
                    argb = 0xFFFFFFFF;
                }
                if (tintIndex >= 0 && tintIndex < tints.length) {
                    argb = ARGB.multiply(argb, tints[tintIndex]);
                }
                float tr = ((argb >> 16) & 0xFF) / 255.0F;
                float tg = ((argb >> 8) & 0xFF) / 255.0F;
                float tb = (argb & 0xFF) / 255.0F;

                float[] xs = new float[4];
                float[] ys = new float[4];
                float[] zs = new float[4];
                float[] us = new float[4];
                float[] vs = new float[4];
                for (int i = 0; i < 4; i++) {
                    Vector3f world = pose.transformPosition(new Vector3f(
                            (float) quadX.invoke(quad, i),
                            (float) quadY.invoke(quad, i),
                            (float) quadZ.invoke(quad, i)));
                    xs[i] = world.x;
                    ys[i] = world.y;
                    zs[i] = world.z;
                    us[i] = (float) quadU.invoke(quad, i);
                    vs[i] = (float) quadV.invoke(quad, i);
                }
                putVertex(xs[0], ys[0], zs[0], us[0], vs[0], tr, tg, tb, intensity);
                putVertex(xs[1], ys[1], zs[1], us[1], vs[1], tr, tg, tb, intensity);
                putVertex(xs[2], ys[2], zs[2], us[2], vs[2], tr, tg, tb, intensity);
                putVertex(xs[0], ys[0], zs[0], us[0], vs[0], tr, tg, tb, intensity);
                putVertex(xs[2], ys[2], zs[2], us[2], vs[2], tr, tg, tb, intensity);
                putVertex(xs[3], ys[3], zs[3], us[3], vs[3], tr, tg, tb, intensity);
                addedVertices += 6;
            } catch (Throwable throwable) {
                // 单个 quad 异常不影响其他候选。
            }
        }
    }

    private static int appendPartQuads(List<BlockStateModelPart> parts, Matrix4f pose, int[] tints,
                                       float intensity) {
        int addedVertices = 0;
        Direction[] directions = Direction.values();
        for (BlockStateModelPart part : parts) {
            if (part == null) {
                continue;
            }
            for (Direction direction : directions) {
                addedVertices += appendQuads(part.getQuads(direction), pose, tints, intensity);
            }
            addedVertices += appendQuads(part.getQuads(null), pose, tints, intensity);
        }
        return addedVertices;
    }

    private static int appendQuads(List<BakedQuad> quads, Matrix4f pose, int[] tints, float intensity) {
        if (quads == null || quads.isEmpty()) {
            return 0;
        }
        int added = 0;
        for (BakedQuad quad : quads) {
            if (quad == null) {
                continue;
            }
            int tintIndex = quad.materialInfo() == null ? -1 : quad.materialInfo().tintIndex();
            int argb = 0xFFFFFFFF;
            if (tintIndex >= 0 && tintIndex < tints.length) {
                argb = ARGB.multiply(argb, tints[tintIndex]);
            }
            float tr = ((argb >> 16) & 0xFF) / 255.0F;
            float tg = ((argb >> 8) & 0xFF) / 255.0F;
            float tb = (argb & 0xFF) / 255.0F;

            float[] xs = new float[4];
            float[] ys = new float[4];
            float[] zs = new float[4];
            float[] us = new float[4];
            float[] vs = new float[4];
            for (int i = 0; i < 4; i++) {
                Vector3fc local = quad.position(i);
                Vector3f world = pose.transformPosition(new Vector3f(local.x(), local.y(), local.z()));
                xs[i] = world.x;
                ys[i] = world.y;
                zs[i] = world.z;
                long packedUv = quad.packedUV(i);
                us[i] = UVPair.unpackU(packedUv);
                vs[i] = UVPair.unpackV(packedUv);
            }
            // 两个三角形：0-1-2 + 0-2-3。Mask Pass 关闭 Cull，正反两面都保留。
            putVertex(xs[0], ys[0], zs[0], us[0], vs[0], tr, tg, tb, intensity);
            putVertex(xs[1], ys[1], zs[1], us[1], vs[1], tr, tg, tb, intensity);
            putVertex(xs[2], ys[2], zs[2], us[2], vs[2], tr, tg, tb, intensity);
            putVertex(xs[0], ys[0], zs[0], us[0], vs[0], tr, tg, tb, intensity);
            putVertex(xs[2], ys[2], zs[2], us[2], vs[2], tr, tg, tb, intensity);
            putVertex(xs[3], ys[3], zs[3], us[3], vs[3], tr, tg, tb, intensity);
            added += 6;
        }
        return added;
    }

    private static void putVertex(float x, float y, float z, float u, float v,
                                  float r, float g, float b, float intensity) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
            // 极端变换（NaN 四元数等）时填退化点，避免整个 Pass 崩掉。
            x = 0.0F;
            y = 0.0F;
            z = 0.0F;
        }
        ensureCapacity(meshFloatCount + FLOATS_PER_VERTEX);
        int i = meshFloatCount;
        mesh[i] = x;
        mesh[i + 1] = y;
        mesh[i + 2] = z;
        mesh[i + 3] = u;
        mesh[i + 4] = v;
        mesh[i + 5] = r;
        mesh[i + 6] = g;
        mesh[i + 7] = b;
        mesh[i + 8] = intensity;
        meshFloatCount += FLOATS_PER_VERTEX;
    }

    private static void ensureCapacity(int needed) {
        if (needed <= mesh.length) {
            return;
        }
        int newLength = mesh.length;
        while (newLength < needed) {
            newLength *= 2;
        }
        float[] grown = new float[newLength];
        System.arraycopy(mesh, 0, grown, 0, meshFloatCount);
        mesh = grown;
    }

    private static float clamp(float value, float min, float max) {
        if (Float.isNaN(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }

    /**
     * 采样某个发光 Block Display 的相机相对中心、包围半径与主发光色，供地面烟雾/扬尘做光晕散射联动。
     * {@code out7} 布局：{@code [cx, cy, cz, radius, r, g, b]}。
     */
    static boolean sampleCandidateLight(BloomCandidate candidate, float[] out7) {
        if (candidate == null || out7 == null || out7.length < 7) {
            return false;
        }
        Light cached = candidate.light();
        if (cached != null) {
            out7[0]=cached.x; out7[1]=cached.y; out7[2]=cached.z; out7[3]=cached.radius;
            out7[4]=cached.r; out7[5]=cached.g; out7[6]=cached.b;
            return true;
        }
        int start = candidate.firstFloat();
        int end = Math.min(meshFloatCount, start + candidate.floatCount());
        return measureLight(mesh, start, end, candidate.emissiveColor(), out7);
    }

    private static boolean measureLight(float[] mesh, int start, int end, int base, float[] out7) {
        if (end <= start) {
            return false;
        }
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        float sumR = 0.0F, sumG = 0.0F, sumB = 0.0F;
        int vertices = 0;
        for (int i = start; i + FLOATS_PER_VERTEX <= end; i += FLOATS_PER_VERTEX) {
            float x = mesh[i];
            float y = mesh[i + 1];
            float z = mesh[i + 2];
            if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
                continue;
            }
            if (x < minX) minX = x;
            if (y < minY) minY = y;
            if (z < minZ) minZ = z;
            if (x > maxX) maxX = x;
            if (y > maxY) maxY = y;
            if (z > maxZ) maxZ = z;
            sumR += mesh[i + 5];
            sumG += mesh[i + 6];
            sumB += mesh[i + 7];
            vertices++;
        }
        if (vertices <= 0) {
            return false;
        }
        float dx = maxX - minX, dy = maxY - minY, dz = maxZ - minZ;
        float radius = 0.5F * (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (base == 0) {
            base = 0xFFE8C8;
        }
        float tr = (sumR / vertices) * (((base >> 16) & 0xFF) / 255.0F);
        float tg = (sumG / vertices) * (((base >> 8) & 0xFF) / 255.0F);
        float tb = (sumB / vertices) * ((base & 0xFF) / 255.0F);
        float peak = Math.max(tr, Math.max(tg, tb));
        if (peak <= 1.0E-4F) {
            tr = 1.0F;
            tg = 0.91F;
            tb = 0.78F;
        } else {
            tr /= peak;
            tg /= peak;
            tb /= peak;
        }
        out7[0] = (minX + maxX) * 0.5F;
        out7[1] = (minY + maxY) * 0.5F;
        out7[2] = (minZ + maxZ) * 0.5F;
        out7[3] = radius;
        out7[4] = clamp(tr, 0.0F, 1.0F);
        out7[5] = clamp(tg, 0.0F, 1.0F);
        out7[6] = clamp(tb, 0.0F, 1.0F);
        return true;
    }

    /**
     * 本帧一个 Block Display 的几何区间。顶点已经按真实 BakedQuad 展开并写入
     * {@link IrisBloomCollector#mesh()}；这里只记录 offset/length，避免每帧复制大数组。
     */
    public record BloomCandidate(float intensity, int firstFloat, int floatCount,
                                 int firstVertex, int vertexCount, int emissiveColor, Light light) {
    }
    public record Light(float x,float y,float z,float radius,float r,float g,float b) {}

    /** 由 {@code DisplayEntityRenderStateMixin} 实现，把 extract 阶段算好的强度/颜色带到 submit。 */
    public interface BloomCarrier {
        Lamp mcooIris$lamp();
        void mcooIris$setLamp(Lamp lamp);
        float mcooIris$bloomIntensity();

        void mcooIris$setBloomIntensity(float intensity);

        int mcooIris$emissiveColor();

        void mcooIris$setEmissiveColor(int argb);
    }
}
