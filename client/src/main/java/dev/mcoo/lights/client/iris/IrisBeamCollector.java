package dev.mcoo.lights.client.iris;

import dev.mcoo.lights.client.BeamConfigStore;
import dev.mcoo.lights.client.BeamOcclusion;
import dev.mcoo.lights.client.SearchlightCone;

import java.util.ArrayList;
import java.util.List;

/**
 * Iris 光束候选队列（**无任何 {@code net.irisshaders.*} 依赖**，Iris 缺席时可安全加载）。
 *
 * <p>Display Submit 阶段不再把锥面提交给 {@code SubmitNodeCollector}，而是把本帧每盏灯的
 * {@link BeamCandidate} 登记到这里。真正的 GPU 绘制在
 * {@code IrisStageHooks#onAfterFinalPass} 中由 {@link IrisBeamRenderer} 完成。</p>
 *
 * <p>生命周期：</p>
 * <ul>
 *   <li>{@link #beginFrame()}：{@code IrisStageHooks#onBeginLevelRendering} 每帧调用，清掉上一帧
 *       残留，防止幽灵光束；</li>
 *   <li>{@link #clear()}：渲染结束、管线销毁、世界卸载、客户端退出时清空。</li>
 * </ul>
 *
 * <p>{@link #stageReady()} 由 {@code IrisStageHooks} 置位，表示 Iris 阶段钩子确实已经挂上。
 * 只有它为 {@code true} 时 {@code SearchlightCone#submit} 才走 Iris 收集路径，避免 Mixin 未应用
 * 时把光束“收集进黑洞”。</p>
 */
public final class IrisBeamCollector {
    private static final List<BeamCandidate> CANDIDATES = new ArrayList<>();
    private static volatile boolean stageReady;
    private static int frame;

    private IrisBeamCollector() {
    }

    public static void setStageReady(boolean ready) {
        stageReady = ready;
    }

    /** Iris 阶段钩子是否已经挂上（由 {@code IrisStageHooks} 置位）。 */
    public static boolean stageReady() {
        return stageReady;
    }

    /** 新的一帧：清空上一帧候选。 */
    public static void beginFrame() {
        CANDIDATES.clear();
        frame++;
    }

    public static void add(BeamCandidate candidate) {
        if (candidate != null) {
            CANDIDATES.add(candidate);
        }
    }

    public static List<BeamCandidate> candidates() {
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

    /**
     * 本帧一盏探照灯的全部绘制数据。
     *
     * @param x       实体渲染状态世界坐标 X（{@code DisplayEntityRenderState#x}）
     * @param y       实体渲染状态世界坐标 Y
     * @param z       实体渲染状态世界坐标 Z
     * @param beam    {@link SearchlightCone#extract} 得到的局部灯口/方向/开关
     * @param config  每灯射程/张角/亮度
     * @param sectors {@link BeamOcclusion#sectorsFor} 的扇区裁剪结果，{@code null} = 满射程白色
     */
    public record BeamCandidate(double x, double y, double z, SearchlightCone.BeamState beam,
                                BeamConfigStore.BeamConfig config, BeamOcclusion.Sector[] sectors) {
    }
}
