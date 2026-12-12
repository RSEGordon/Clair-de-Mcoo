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
        double originX = entityX + localOrigin.x();
        double originY = entityY + localOrigin.y();
        double originZ = entityZ + localOrigin.z();
        Vector3f axis = new Vector3f(direction).normalize();
        float startOffset = VolumetricBeam.SEARCHLIGHT_START_OFFSET;
        // Round 2A: the default GPU backend bakes the occlusion map from the 3D voxel
        // window every frame, so the CPU disk raycaster is only fed in cpu mode.
        ConeOcclusion2D.Grid grid = IrisAddonConfig.beamOcclusionGpu()
                ? null
                : ConeOcclusion2D.observe(pos, originX, originY, originZ,
                        axis, range, angleDeg, startOffset);
        float brightness = brightnessPercent / 100.0f;
        add(new VolumetricBeam(originX, originY, originZ, axis, range, angleDeg, startOffset,
                1.0f, 1.0f, 1.0f, brightness, grid));
    }

    public static List<VolumetricBeam> candidates() {
        return CANDIDATES;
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
