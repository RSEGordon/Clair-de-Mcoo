package dev.mcoo.irisaddon;

import java.lang.reflect.Field;
import java.util.IdentityHashMap;
import java.util.List;

import com.mojang.math.Transformation;
import dev.mcoo.irisaddon.mixin.iris.BlockModelRenderStateAccessor;
import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.BlockModelResolver;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.block.dispatch.SingleVariant;
import net.minecraft.client.renderer.block.model.BlockDisplayContext;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.DisplayRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.util.Brightness;
import net.minecraft.world.entity.Display;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.joml.Vector3fc;

/**
 * 机场高密度 BlockDisplay（3,000+ 实体）纯缓存加速层（零 LOD、零画质损失、零修改官方模组）：
 * <ol>
 *   <li><b>保守视锥剔除</b>：原版未显式设置 {@code width/height} 的 BlockDisplay 默认 {@code noCulling=true}，
 *       导致背对机场时所有 3,000+ 灯具仍在主视角与阴影 Pass 全量提取并提交；本层基于精确变换矩阵的
 *       8 顶点世界空间包围盒缓存（直接挂在实体字段上），在主视角与阴影视角实现 O(1) 视锥剔除（自动放行探照灯与动态插值实体）；</li>
 *   <li><b>阴影 Pass 微型发光灯泡跳过</b>：在 Iris Shadow Pass 中跳过微型自发光灯泡与远距亚纹素灯座，
 *       保留主视角 100% 完整模型、材质、光晕与星芒，并保留全部大型 BlockDisplay 建筑/家具/近距物体阴影；</li>
 *   <li><b>静态 BlockModelRenderState 模板缓存</b>：对 {@code BLOCK_DISPLAY_CONTEXT} 的纯静态无染色
 *       {@code SingleVariant} 方块，缓存构建好的只读 {@code BlockModelRenderState}（含 Sodium FRAPI Mesh），
 *       避免每帧对 3,000+ 个相同混凝土/灯笼方块重复构造 6,000+ 次 {@code MutableMeshImpl}。</li>
 * </ol>
 */
public final class BlockDisplayPerfCache {
    private static final float MAX_CULLABLE_SCALE = 16.0F;
    private static final double SHADOW_TINY_HOUSING_DIST_SQ = 16.0D * 16.0D;
    private static final int MAX_MODEL_TEMPLATES = 512;

    private static final Field FIELD_MESH = findMeshField();
    private static final IdentityHashMap<BlockState, ModelTemplate> MODEL_TEMPLATES = new IdentityHashMap<>();
    private static final ModelTemplate NOT_CACHEABLE = new ModelTemplate(null, null, null, null, 0);
    private static BlockStateModelSet cachedModelSet;
    private static boolean buildingTemplate;

    private static final boolean BENCH = Boolean.getBoolean("mcoo.irisaddon.benchLog");
    private static long cullMainSkipped, cullShadowSkipped, modelCacheHits, modelCacheBuilds;
    private static int benchFrame;

    /** 直接混入 {@link Display.BlockDisplay} 的轻量缓存字段（替代 WeakHashMap，O(1) 零哈希开销）。 */
    public interface Carrier {
        IrisBloomCollector.Lamp mcooIris$cachedLamp();

        void mcooIris$setCachedLamp(IrisBloomCollector.Lamp lamp);

        Display.RenderState mcooIris$nonBeamState();

        BlockState mcooIris$nonBeamBlock();

        void mcooIris$setNonBeam(Display.RenderState state, BlockState block);

        Display.RenderState mcooIris$cullState();

        AABB mcooIris$cullBox();

        float mcooIris$maxScale();

        boolean mcooIris$searchlightScale();

        boolean mcooIris$emissiveBulb();

        double mcooIris$cullX();

        double mcooIris$cullY();

        double mcooIris$cullZ();

        float mcooIris$cullYRot();

        float mcooIris$cullXRot();

        void mcooIris$setCullCache(Display.RenderState state, AABB box, float maxScale,
                                   boolean searchlightScale, boolean emissiveBulb,
                                   double x, double y, double z, float yRot, float xRot);
    }

    private record ModelTemplate(List<BlockStateModelPart> modelParts, Object frapiMesh,
                                 Matrix4fc transformation, RenderType renderType, int blockLightCoords) {
    }

    private BlockDisplayPerfCache() {
    }

    private static Field findMeshField() {
        try {
            Field f = BlockModelRenderState.class.getDeclaredField("mesh");
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void beginFrame() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.getModelManager() != null) {
            BlockStateModelSet current = mc.getModelManager().getBlockStateModelSet();
            if (current != cachedModelSet) {
                MODEL_TEMPLATES.clear();
                cachedModelSet = current;
            }
        }
        if (BENCH && ++benchFrame % 120 == 0) {
            McooLightIrisAddon.LOGGER.info(
                    "[DisplayPerf] 120f: mainCulled={} shadowCulled={} modelHits={} modelBuilds={} templates={}",
                    cullMainSkipped, cullShadowSkipped, modelCacheHits, modelCacheBuilds, MODEL_TEMPLATES.size());
            cullMainSkipped = cullShadowSkipped = modelCacheHits = modelCacheBuilds = 0;
        }
    }

    public static void reset() {
        MODEL_TEMPLATES.clear();
        cachedModelSet = null;
        buildingTemplate = false;
    }

    // ------------------------------------------------------------------
    // 1. 保守视锥剔除 + Iris Shadow Pass 微型灯泡跳过
    // ------------------------------------------------------------------

    /**
     * 在 {@code EntityRenderer#shouldRender} HEAD 调用：返回 {@code true} 表示可安全跳过渲染。
     * 仅在 Iris 光影启用时激活，非光影路径 100% 保持原版。
     */
    public static boolean shouldSkipRender(Display.BlockDisplay display, Frustum frustum,
                                           double camX, double camY, double camZ) {
        if (!IrisCompat.shadersActive() || display == null || frustum == null) {
            return false;
        }
        if (!(display instanceof Carrier carrier)) {
            return false;
        }
        Display.RenderState rs = display.renderState();
        if (rs == null) {
            return false;
        }
        // 只对固定朝向、非插值静止实体启用精确缓存剔除（动画/旋转/广告牌实体完全放行原版）
        if (rs.billboardConstraints() != Display.BillboardConstraints.FIXED) {
            return false;
        }
        double x = display.getX();
        double y = display.getY();
        double z = display.getZ();
        float yRot = display.getYRot();
        float xRot = display.getXRot();
        if (display.xOld != x || display.yOld != y || display.zOld != z
                || display.yRotO != yRot || display.xRotO != xRot) {
            return false;
        }
        if (display.calculateInterpolationProgress(1.0F) < 1.0F) {
            return false;
        }

        AABB box;
        float maxScale;
        boolean searchlightScale;
        boolean emissiveBulb;
        if (carrier.mcooIris$cullState() == rs
                && carrier.mcooIris$cullBox() != null
                && carrier.mcooIris$cullX() == x
                && carrier.mcooIris$cullY() == y
                && carrier.mcooIris$cullZ() == z
                && carrier.mcooIris$cullYRot() == yRot
                && carrier.mcooIris$cullXRot() == xRot) {
            box = carrier.mcooIris$cullBox();
            maxScale = carrier.mcooIris$maxScale();
            searchlightScale = carrier.mcooIris$searchlightScale();
            emissiveBulb = carrier.mcooIris$emissiveBulb();
        } else {
            Transformation tf = rs.transformation().get(1.0F);
            if (tf == null) {
                return false;
            }
            Vector3fc sc = tf.scale();
            float sx = Math.abs(sc.x());
            float sy = Math.abs(sc.y());
            float sz = Math.abs(sc.z());
            maxScale = Math.max(sx, Math.max(sy, sz));
            if (!Float.isFinite(maxScale) || maxScale > MAX_CULLABLE_SCALE) {
                return false;
            }
            // 匹配官方 SearchlightCone 的精确灯口尺寸（0.3125 × 0.3125 × 0.0625），绝不误剔探照灯！
            searchlightScale = Math.abs(sx - 0.3125F) <= 0.02F
                    && Math.abs(sy - 0.3125F) <= 0.02F
                    && Math.abs(sz - 0.0625F) <= 0.02F;
            int packed = rs.brightnessOverride();
            if (packed >= 0) {
                Brightness b = Brightness.unpack(packed);
                emissiveBulb = Math.max(b.block(), b.sky()) >= 12;
            } else {
                emissiveBulb = false;
            }
            box = computeWorldBox(x, y, z, yRot, xRot, tf);
            if (box == null) {
                return false;
            }
            carrier.mcooIris$setCullCache(rs, box, maxScale, searchlightScale, emissiveBulb,
                    x, y, z, yRot, xRot);
        }

        if (IrisCompat.shadowPass()) {
            // 阴影 Pass 1：发光灯泡本身是光源、不应投射黑影；远距亚纹素微型灯座不产生可见阴影。
            if (emissiveBulb && maxScale <= 0.65F) {
                if (BENCH) cullShadowSkipped++;
                return true;
            }
            if (maxScale <= 0.45F) {
                double dx = x - camX;
                double dy = y - camY;
                double dz = z - camZ;
                if (dx * dx + dy * dy + dz * dz > SHADOW_TINY_HOUSING_DIST_SQ) {
                    if (BENCH) cullShadowSkipped++;
                    return true;
                }
            }
            // 阴影 Pass 2：原版 noCulling 实体同样需要按阴影相机视锥剔除。
            if (!display.affectedByCulling() && !frustum.isVisible(box)) {
                if (BENCH) cullShadowSkipped++;
                return true;
            }
            return false;
        }

        // 主视角：探照灯留给原版 + LoadedSearchlightMixin 保持离屏光束不断。
        if (searchlightScale) {
            return false;
        }
        // 原版未设 width/height 时 affectedByCulling()==false，这里用精确变换 AABB 补上视锥剔除！
        if (!display.affectedByCulling() && !frustum.isVisible(box)) {
            if (BENCH) cullMainSkipped++;
            return true;
        }
        return false;
    }

    private static AABB computeWorldBox(double x, double y, double z,
                                        float yRot, float xRot, Transformation tf) {
        Quaternionf orient = new Quaternionf().rotationYXZ(
                -0.017453292F * yRot, 0.017453292F * xRot, 0.0F);
        Matrix4f mat = new Matrix4f().rotate(orient).mul(tf.getMatrix());
        float minX = Float.POSITIVE_INFINITY, minY = Float.POSITIVE_INFINITY, minZ = Float.POSITIVE_INFINITY;
        float maxX = Float.NEGATIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY, maxZ = Float.NEGATIVE_INFINITY;
        Vector3f tmp = new Vector3f();
        for (int corner = 0; corner < 8; corner++) {
            float cx = (corner & 1) != 0 ? 1.0F : 0.0F;
            float cy = (corner & 2) != 0 ? 1.0F : 0.0F;
            float cz = (corner & 4) != 0 ? 1.0F : 0.0F;
            mat.transformPosition(cx, cy, cz, tmp);
            if (!Float.isFinite(tmp.x) || !Float.isFinite(tmp.y) || !Float.isFinite(tmp.z)) {
                return null;
            }
            if (tmp.x < minX) minX = tmp.x;
            if (tmp.y < minY) minY = tmp.y;
            if (tmp.z < minZ) minZ = tmp.z;
            if (tmp.x > maxX) maxX = tmp.x;
            if (tmp.y > maxY) maxY = tmp.y;
            if (tmp.z > maxZ) maxZ = tmp.z;
        }
        // 额外留 0.5 格保守余量（与原版 EntityRenderer#shouldRender 的 inflate(0.5) 一致），杜绝边缘误剔！
        return new AABB(
                x + minX - 0.5D, y + minY - 0.5D, z + minZ - 0.5D,
                x + maxX + 0.5D, y + maxY + 0.5D, z + maxZ + 0.5D);
    }

    // ------------------------------------------------------------------
    // 2. BlockModelResolver#update 静态模板缓存（消灭 70% MutableMeshImpl 内存分配）
    // ------------------------------------------------------------------

    public static boolean tryApplyCachedModel(BlockModelResolver resolver,
                                              BlockModelRenderState target,
                                              BlockState state,
                                              BlockDisplayContext context) {
        if (buildingTemplate || context != DisplayRenderer.BLOCK_DISPLAY_CONTEXT
                || state == null || target == null || !IrisCompat.shadersActive()) {
            return false;
        }
        if (cachedModelSet == null) {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.getModelManager() == null) {
                return false;
            }
            cachedModelSet = mc.getModelManager().getBlockStateModelSet();
        }
        ModelTemplate template = MODEL_TEMPLATES.get(state);
        if (template == NOT_CACHEABLE) {
            return false;
        }
        if (template == null) {
            if (MODEL_TEMPLATES.size() >= MAX_MODEL_TEMPLATES
                    || !(cachedModelSet.get(state) instanceof SingleVariant)) {
                MODEL_TEMPLATES.put(state, NOT_CACHEABLE);
                return false;
            }
            template = buildTemplate(resolver, state, context);
            MODEL_TEMPLATES.put(state, template);
            if (template == NOT_CACHEABLE) {
                return false;
            }
            if (BENCH) modelCacheBuilds++;
        } else {
            if (BENCH) modelCacheHits++;
        }
        applyTemplate(target, template);
        return true;
    }

    private static ModelTemplate buildTemplate(BlockModelResolver resolver,
                                               BlockState state,
                                               BlockDisplayContext context) {
        BlockModelRenderState temp = new BlockModelRenderState();
        buildingTemplate = true;
        try {
            resolver.update(temp, state, context);
        } catch (Throwable ignored) {
            return NOT_CACHEABLE;
        } finally {
            buildingTemplate = false;
        }
        BlockModelRenderStateAccessor acc = (BlockModelRenderStateAccessor) (Object) temp;
        if (acc.mcooIris$specialRenderer() != null) {
            return NOT_CACHEABLE;
        }
        IntList tints = acc.mcooIris$tintLayers();
        if (tints != null && !tints.isEmpty()) {
            return NOT_CACHEABLE;
        }
        List<BlockStateModelPart> parts = acc.mcooIris$modelParts();
        Object mesh = null;
        if (FIELD_MESH != null) {
            try {
                mesh = FIELD_MESH.get(temp);
            } catch (Throwable ignored) {
                return NOT_CACHEABLE;
            }
        }
        if ((parts == null || parts.isEmpty()) && mesh == null) {
            return NOT_CACHEABLE;
        }
        List<BlockStateModelPart> frozenParts = (parts == null || parts.isEmpty())
                ? null : List.copyOf(parts);
        return new ModelTemplate(frozenParts, mesh, acc.mcooIris$transformation(),
                acc.mcooIris$renderType(), temp.blockLightCoords);
    }

    private static void applyTemplate(BlockModelRenderState target, ModelTemplate template) {
        BlockModelRenderStateAccessor acc = (BlockModelRenderStateAccessor) (Object) target;
        acc.mcooIris$setModelParts(template.modelParts());
        acc.mcooIris$setTransformation(template.transformation());
        acc.mcooIris$setRenderType(template.renderType());
        acc.mcooIris$setSpecialRenderer(null);
        acc.mcooIris$setSpecialRendererTransformation(null);
        IntList tints = acc.mcooIris$tintLayers();
        if (tints != null) {
            tints.clear();
        }
        target.blockLightCoords = template.blockLightCoords();
        if (FIELD_MESH != null) {
            try {
                FIELD_MESH.set(target, template.frapiMesh());
            } catch (Throwable ignored) {
                // Fall back cleanly if Sodium field layout ever changes.
            }
        }
    }
}
