package dev.mcoo.irisaddon;

import org.joml.Vector3f;
import org.joml.Vector4f;

/**
 * 通用体积光锥数据（探照灯 / 飞机探照灯 / 任何未来光源共用）。
 *
 * <p>几何约定与官方 {@code SearchlightCone} 完全一致：</p>
 * <ul>
 *   <li>{@code originX/Y/Z}：灯口（lens mouth）世界坐标；</li>
 *   <li>{@code axis}：单位光轴方向；</li>
 *   <li>{@code startOffset}：锥顶相对灯口的轴向偏移。探照灯为 {@value #SEARCHLIGHT_START_OFFSET}
 *       （锥顶在灯口后 0.5 格，锥面从灯口收敛到一点）；飞机灯按 {@code startRadius} 反算；</li>
 *   <li>{@code range}：灯口到远端的轴向长度；锥顶到远端长度 {@code coneLength() = range - startOffset}；</li>
 *   <li>{@code angleDeg}：全张角；半角 {@code tanHalf = tan(angleDeg/2)}；</li>
 *   <li>{@code baseR/G/B}：光源基色（探照灯 1,1,1；飞机灯可自定义 RGB）；</li>
 *   <li>{@code brightness}：每灯亮度系数（探照灯 = 服务端亮度百分比 / 100）；</li>
 *   <li>{@code occlusion}：{@link ConeOcclusion2D.Grid}，{@code null} 表示只用精确 {@code depthtex1} 遮挡；</li>
 *   <li>{@code underwater}：折射产生的次级水下光锥标记（即使边缘 voxel 不是 19 也启用水中散射/焦散）；</li>
 *   <li>{@code clipPlane}：可选世界空间裁剪平面 {@code dot(pWorld, n) + d >= 0}，让主光锥与折射光锥在
 *       水面 / 玻璃界面严丝合缝地拼接。</li>
 * </ul>
 *
 * <p>{@code ux/uy} 归一化坐标基（{@code side, side2}）由 {@link #basis(Vector3f)} 统一提供，
 * CPU 射线方向与 GPU 圆盘采样必须用同一组基，否则遮挡会对不上光束。</p>
 */
public record VolumetricBeam(double originX, double originY, double originZ,
                             Vector3f axis, float range, float angleDeg, float startOffset,
                             float baseR, float baseG, float baseB, float brightness,
                             ConeOcclusion2D.Grid occlusion, int ignoreRootEntityId,
                             boolean underwater, Vector4f clipPlane) {
    /** 官方探照灯的锥顶后缩量（{@code SearchlightCone.BEAM_START}，原版为 private）。 */
    public static final float SEARCHLIGHT_START_OFFSET = -0.5f;

    public VolumetricBeam(double originX, double originY, double originZ,
                          Vector3f axis, float range, float angleDeg, float startOffset,
                          float baseR, float baseG, float baseB, float brightness,
                          ConeOcclusion2D.Grid occlusion) {
        this(originX, originY, originZ, axis, range, angleDeg, startOffset,
                baseR, baseG, baseB, brightness, occlusion, -1, false, null);
    }

    public VolumetricBeam(double originX, double originY, double originZ,
                          Vector3f axis, float range, float angleDeg, float startOffset,
                          float baseR, float baseG, float baseB, float brightness,
                          ConeOcclusion2D.Grid occlusion, int ignoreRootEntityId) {
        this(originX, originY, originZ, axis, range, angleDeg, startOffset,
                baseR, baseG, baseB, brightness, occlusion, ignoreRootEntityId, false, null);
    }

    public VolumetricBeam {
        axis = new Vector3f(axis).normalize();
        clipPlane = clipPlane == null ? null : new Vector4f(clipPlane);
    }

    /** 锥顶到远端的轴向长度。 */
    public float coneLength() {
        return Math.max(0.01f, range - startOffset);
    }

    /** 半角正切。 */
    public float tanHalf() {
        return (float) Math.tan(Math.toRadians(angleDeg * 0.5));
    }

    /**
     * 与官方 {@code SearchlightCone.radials} 完全一致的正交基：
     * {@code side = axis × up}、{@code side2 = axis × side}，
     * 其中 {@code up = |axis.y| > 0.9 ? (1,0,0) : (0,1,0)}。
     *
     * @return 长度 2 的数组：{@code [side, side2]}
     */
    public static Vector3f[] basis(Vector3f axis) {
        Vector3f normalized = new Vector3f(axis).normalize();
        Vector3f up = Math.abs(normalized.y) > 0.9f
                ? new Vector3f(1.0f, 0.0f, 0.0f) : new Vector3f(0.0f, 1.0f, 0.0f);
        Vector3f side = new Vector3f(normalized).cross(up).normalize();
        Vector3f side2 = new Vector3f(normalized).cross(side).normalize();
        return new Vector3f[]{side, side2};
    }
}
