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
 *   <li>{@code startOffset}：锥顶相对灯口的轴向偏移。光束灯按出光半径和张角反算；飞机灯按 {@code startRadius} 反算；</li>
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
 * <p>v1.10.1 新增光学连续性 / 椭圆截面元数据（均带合理默认值，主光锥保持旧行为）：</p>
 * <ul>
 *   <li>{@code axialPathOffset}：光从原始灯口到达当前次级光锥入口界面已经走过的世界距离；</li>
 *   <li>{@code totalRange}：原始灯的总射程，用于跨界面连续衰减（亮度零跳变）；</li>
 *   <li>{@code normOverride}：&gt;0 时覆盖 {@code max(0.45, tanHalf*2.5+0.35)}，防止斯涅尔收束
 *       导致亮度被人为放大；</li>
 *   <li>{@code aspectY}：沿 {@code side2}（入射面内）的椭圆拉伸系数，让掠射光束折射后与
 *       水面/玻璃表面的椭圆足迹严格吻合；</li>
 *   <li>{@code sideHint}：可选的首选单位 {@code side} 轴（垂直于入射面），{@link #basis()}
 *       会以 Gram-Schmidt 正交化后使用，确保 CPU 遮挡与 GPU 体积渲染坐标系完全一致。</li>
 *   <li>{@code clipPlane2}：可选第二世界空间裁剪平面（{@code dot(pWorld, n2) + d2 >= 0}），
 *       v1.10.2 让玻璃内部光束同时被入射面与出射面两个平面干净裁剪；默认 {@code null}；</li>
 *   <li>{@code glassInterior}：玻璃内部折射光束标记（默认 {@code false}），启用克制的
 *       光学玻璃内部辉光，并允许其 deferred {@code surfaceLight} 照亮紧贴玻璃背后的墙面
 *       （v1.10.4；不再因 {@code uClipPlane2} 误差裁掉贴墙光斑）。</li>
 * </ul>
 *
 * <p>{@code ux/uy} 归一化坐标基（{@code side, side2}）由 {@link #basis()} 统一提供，
 * CPU 射线方向与 GPU 圆盘采样必须用同一组基，否则遮挡会对不上光束。</p>
 */
public record VolumetricBeam(double originX, double originY, double originZ,
                             Vector3f axis, float range, float angleDeg, float startOffset,
                             float baseR, float baseG, float baseB, float brightness,
                             ConeOcclusion2D.Grid occlusion, int ignoreRootEntityId,
                             boolean underwater, Vector4f clipPlane,
                             float axialPathOffset, float totalRange, float normOverride,
                             float aspectY, Vector3f sideHint,
                             Vector4f clipPlane2, boolean glassInterior, float apertureRadius) {
    // Preserve the previous constructor. Vehicle lights and optical children have no emitter face.
    public VolumetricBeam(double originX, double originY, double originZ,
                          Vector3f axis, float range, float angleDeg, float startOffset,
                          float baseR, float baseG, float baseB, float brightness,
                          ConeOcclusion2D.Grid occlusion, int ignoreRootEntityId,
                          boolean underwater, Vector4f clipPlane,
                          float axialPathOffset, float totalRange, float normOverride,
                          float aspectY, Vector3f sideHint, Vector4f clipPlane2, boolean glassInterior) {
        this(originX, originY, originZ, axis, range, angleDeg, startOffset, baseR, baseG, baseB,
                brightness, occlusion, ignoreRootEntityId, underwater, clipPlane, axialPathOffset,
                totalRange, normOverride, aspectY, sideHint, clipPlane2, glassInterior, 0f);
    }

    /** 旧版普通光束灯的锥顶偏移。 */
    public static final float SEARCHLIGHT_START_OFFSET = -0.5f;

    public VolumetricBeam {
        axis = new Vector3f(axis).normalize();
        clipPlane = clipPlane == null ? null : new Vector4f(clipPlane);
        clipPlane2 = clipPlane2 == null ? null : new Vector4f(clipPlane2);
        axialPathOffset = Float.isFinite(axialPathOffset) ? Math.max(0.0f, axialPathOffset) : 0.0f;
        totalRange = (Float.isFinite(totalRange) && totalRange > 0.0f)
                ? totalRange : Math.max(range, 1.0f);
        normOverride = (Float.isFinite(normOverride) && normOverride > 0.0f) ? normOverride : 0.0f;
        aspectY = (Float.isFinite(aspectY) && aspectY > 0.0f) ? aspectY : 1.0f;
        if (sideHint != null && sideHint.lengthSquared() > 1.0e-10f && finite(sideHint)) {
            sideHint = new Vector3f(sideHint).normalize();
        } else {
            sideHint = null;
        }
    }

    public VolumetricBeam(double originX, double originY, double originZ,
                          Vector3f axis, float range, float angleDeg, float startOffset,
                          float baseR, float baseG, float baseB, float brightness,
                          ConeOcclusion2D.Grid occlusion) {
        this(originX, originY, originZ, axis, range, angleDeg, startOffset,
                baseR, baseG, baseB, brightness, occlusion, -1, false, null,
                0.0f, range, 0.0f, 1.0f, null, null, false);
    }

    public VolumetricBeam(double originX, double originY, double originZ,
                          Vector3f axis, float range, float angleDeg, float startOffset,
                          float baseR, float baseG, float baseB, float brightness,
                          ConeOcclusion2D.Grid occlusion, int ignoreRootEntityId) {
        this(originX, originY, originZ, axis, range, angleDeg, startOffset,
                baseR, baseG, baseB, brightness, occlusion, ignoreRootEntityId, false, null,
                0.0f, range, 0.0f, 1.0f, null, null, false);
    }

    /** 旧版 15 参数构造（v1.10.0 兼容）：光学连续性字段使用默认值。 */
    public VolumetricBeam(double originX, double originY, double originZ,
                          Vector3f axis, float range, float angleDeg, float startOffset,
                          float baseR, float baseG, float baseB, float brightness,
                          ConeOcclusion2D.Grid occlusion, int ignoreRootEntityId,
                          boolean underwater, Vector4f clipPlane) {
        this(originX, originY, originZ, axis, range, angleDeg, startOffset,
                baseR, baseG, baseB, brightness, occlusion, ignoreRootEntityId, underwater, clipPlane,
                0.0f, range, 0.0f, 1.0f, null, null, false);
    }

    /** 裸坐标 / 10 参数便利构造（视觉遮挡元数据全部默认）。 */
    public VolumetricBeam(double originX, double originY, double originZ,
                          Vector3f axis, float range, float angleDeg, float startOffset,
                          float baseR, float baseG, float baseB, float brightness,
                          ConeOcclusion2D.Grid occlusion, int ignoreRootEntityId,
                          boolean underwater, Vector4f clipPlane,
                          float axialPathOffset, float totalRange, float normOverride,
                          float aspectY, Vector3f sideHint) {
        this(originX, originY, originZ, axis, range, angleDeg, startOffset,
                baseR, baseG, baseB, brightness, occlusion, ignoreRootEntityId, underwater, clipPlane,
                axialPathOffset, totalRange, normOverride, aspectY, sideHint, null, false);
    }

    /** 锥顶到远端的轴向长度。 */
    public float coneLength() {
        return Math.max(0.01f, range - startOffset);
    }

    /** A parallel beam starts at its aperture, with no virtual apex. */
    public boolean isLaser() {
        return angleDeg == 0f && startOffset == 0f && apertureRadius > 0f;
    }

    /** 半角正切。 */
    public float tanHalf() {
        return (float) Math.tan(Math.toRadians(angleDeg * 0.5));
    }

    /**
     * 本束光的光学正交基：有 {@code sideHint} 时将其 Gram-Schmidt 正交化到 {@code axis}，
     * 否则退回与官方 {@code SearchlightCone.radials} 一致的默认基。
     *
     * @return 长度 2 的数组：{@code [side, side2]}
     */
    public Vector3f[] basis() {
        Vector3f a = new Vector3f(axis).normalize();
        if (sideHint != null) {
            Vector3f s = new Vector3f(sideHint);
            s.fma(-s.dot(a), a);
            if (s.lengthSquared() > 1.0e-8f && finite(s)) {
                s.normalize();
                Vector3f side2 = new Vector3f(a).cross(s);
                if (side2.lengthSquared() > 1.0e-8f && finite(side2)) {
                    side2.normalize();
                    return new Vector3f[]{s, side2};
                }
            }
        }
        return basis(a);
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

    private static boolean finite(Vector3f v) {
        return Float.isFinite(v.x) && Float.isFinite(v.y) && Float.isFinite(v.z);
    }
}
