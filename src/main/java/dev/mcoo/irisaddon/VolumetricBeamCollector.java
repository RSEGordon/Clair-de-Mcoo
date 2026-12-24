package dev.mcoo.irisaddon;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockPos;
import org.joml.Vector3f;

/**
 * 本帧体积光锥候选队列（**无任何 {@code net.irisshaders.*} / {@code dev.mcoo.lights.*} 依赖**）。
 *
 * <p>官方 {@code SearchlightCone#submit} 在 Iris 光影开启时不再把锥面提交给
 * {@code SubmitNodeCollector}（那会走 shaderpack 不认识的 {@code entityTranslucentEmissive}），
 * 而是由 {@code SearchlightConeIrisMixin} 把每盏灯转成 {@link VolumetricBeam} 登记到这里；
 * 真正的 GPU 绘制在 {@code IrisStageHooks#onAfterFinalPass} 里由
 * {@link VolumetricBeamRenderer} 完成。</p>
 *
 * <p>生命周期：</p>
 * <ul>
 *   <li>{@link #beginFrame()}：每帧 {@code IrisStageHooks#onBeginLevelRendering} 清空上一帧，
 *       防止残留幽灵光束；</li>
 *   <li>{@link #clear()}：管线销毁 / 世界卸载 / 客户端退出时清空。</li>
 * </ul>
 *
 * <p>{@link #stageReady()} 由 {@code IrisStageHooks} 静态初始化时置位，表示 Iris 阶段钩子确实
 * 已经挂上。只有它为 {@code true} 时 {@code SearchlightConeIrisMixin} 才接管光束，避免
 * Mixin 未应用时把光束“收集进黑洞”。</p>
 */
public final class VolumetricBeamCollector {
    private static final List<VolumetricBeam> CANDIDATES = new ArrayList<>();
    private static volatile boolean stageReady;
    private static int frame;
    private static final java.util.Set<BlockPos> submitted = new java.util.HashSet<>();
    private static final java.util.Set<BlockPos> previous = new java.util.HashSet<>();

    private VolumetricBeamCollector() {
    }

    public static void setStageReady(boolean ready) {
        stageReady = ready;
    }

    public static boolean stageReady() {
        return stageReady;
    }

    public static void beginFrame() {
        CANDIDATES.clear();
        submitted.clear();
        frame++;
    }

    public static void add(VolumetricBeam beam) {
        if (beam != null) {
            CANDIDATES.add(beam);
        }
    }

    /**
     * 官方探照灯入口（由 {@code SearchlightConeIrisMixin} 调用）。
     *
     * <p>参数全部是原始数值 / MC 类型：本类刻意不引用官方 {@code dev.mcoo.lights.*} 类型，
     * 这样即使玩家没装 {@code mcoo-lights-client}，{@code IrisStageHooks} 依然可以安全加载
     * （独立 Block Display Bloom 照常工作）。</p>
     *
     * @param pos              灯所在方块坐标（遮挡缓存键）
     * @param entityX/Y/Z      Display 实体世界坐标
     * @param localOrigin      灯口在实体局部坐标下的位置（{@code BeamState#origin}）
     * @param direction        光轴方向（{@code BeamState#direction}）
     * @param range            每灯射程（格）
     * @param angleDeg         每灯全张角（度）
     * @param brightnessPercent 每灯亮度百分比（10..150）
     */
    public static void addSearchlight(BlockPos pos, double entityX, double entityY, double entityZ,
                                      Vector3f localOrigin, Vector3f direction,
                                      float range, float angleDeg, float brightnessPercent) {
        addSearchlight(pos, entityX, entityY, entityZ, localOrigin, direction, range, angleDeg,
                brightnessPercent, 1f);
    }

    static void addSearchlight(BlockPos pos, double entityX, double entityY, double entityZ,
                               Vector3f localOrigin, Vector3f direction, float range, float angleDeg,
                               float brightnessPercent, float modelScale) {
        submitted.add(pos.immutable());
        Vector3f axis = new Vector3f(direction).normalize();
        // Lights reports the centre of a lens .0625 * scale blocks deep.
        // Start all paths on its forward face and preserve the configured far plane.
        float front = .03125f * modelScale;
        double originX = entityX + localOrigin.x() + front * axis.x;
        double originY = entityY + localOrigin.y() + front * axis.y;
        double originZ = entityZ + localOrigin.z() + front * axis.z;
        range -= front;
        float startOffset = SearchlightGeometry.startOffset(modelScale, angleDeg);
        // GPU 滑窗内（已上传且留有 8 格内边距覆盖灯前染色玻璃）走 GPU 精确 VoxelShape DDA；
        // 超出 GPU 滑窗（例如 120~208 格远或高空俯视地面机场）或区块尚未上传完成时，
        // 自动交由 CPU ConeOcclusion2D 兜底，保证远近高低颜色与方块遮挡完全一致！
        boolean useGpuForLamp = IrisAddonConfig.beamOcclusionGpu()
                && GpuVoxelGrid.activeCoversForBake(originX, originY, originZ);
        ConeOcclusion2D.Grid grid = useGpuForLamp
                ? null
                : ConeOcclusion2D.observe(pos, originX, originY, originZ,
                        axis, range, angleDeg, startOffset);
        float brightness = SearchlightGeometry.brightness(modelScale, brightnessPercent);
        add(new VolumetricBeam(originX, originY, originZ, axis, range, angleDeg, startOffset,
                1.0f, 1.0f, 1.0f, brightness, grid, -1, false, null, 0f, range, 0f,
                1f, null, null, false, SearchlightGeometry.apertureRadius(modelScale)));
    }

    /** Render-thread entry for parallel emitters. World-space front face, radius in blocks, RGB in [0,1]. */
    public static void addLaser(BlockPos pos, double x, double y, double z, Vector3f direction,
                                float range, float radius, float red, float green, float blue, float brightness) {
        if (pos == null || direction == null || !direction.isFinite() || !(direction.lengthSquared() > 1e-10f)
                || !Float.isFinite(direction.lengthSquared()) || !Double.isFinite(x) || !Double.isFinite(y)
                || !Double.isFinite(z) || !(range > 0f && radius > 0f && brightness > 0f)
                || !Float.isFinite(range + radius + brightness)
                || !(red >= 0 && red <= 1 && green >= 0 && green <= 1 && blue >= 0 && blue <= 1)) return;
        Vector3f axis = new Vector3f(direction).normalize();
        submitted.add(pos.immutable());
        boolean gpu = IrisAddonConfig.beamOcclusionGpu() && GpuVoxelGrid.activeCoversForBake(x, y, z);
        ConeOcclusion2D.Grid grid = gpu ? null :
                ConeOcclusion2D.observe(pos, x, y, z, axis, range, 0f, 0f, radius);
        add(new VolumetricBeam(x, y, z, axis, range, 0f, 0f, red, green, blue, brightness,
                grid, -1, false, null, 0f, range, radius, 1f, null, null, false, radius));
    }

    public static List<VolumetricBeam> candidates() {
        return CANDIDATES;
    }

    // A skipped display submission must not black out an entire bank of lights.
    // Remember only positions. Verify live entity, power, pose and config before drawing.
    static void recoverSearchlights() {
        if (!previous.isEmpty() && IrisAddonConfig.beamEnabled() && stageReady) {
            for (BlockPos pos : previous) {
                if (!submitted.contains(pos)) SearchlightRecovery.refresh(pos);
            }
        }
        previous.clear();
        previous.addAll(submitted);
    }

    static void forgetSearchlights() {
        previous.clear();
        submitted.clear();
    }

    public static int size() {
        return CANDIDATES.size();
    }

    public static int frame() {
        return frame;
    }

    public static void clear() {
        CANDIDATES.clear();
    }
}
