package dev.mcoo.irisaddon;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.Interaction;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;

/**
 * 光束的<b>实体遮挡收集器</b>（Round 4）。
 *
 * <p>体积光锥的方块遮挡来自 3D 体素 DDA（GPU）或 2D 圆盘射线（CPU）。实体（玩家 / 生物 / 载具）
 * 不在方块网格里，所以需要每帧/每 tick 单独从 {@link ClientLevel#getEntities} 查询光锥包围盒内的
 * 实体，再用解析 Slab Ray-AABB 求交把光束截断在实体表面：玩家走进光柱时，空气中的体积人影与
 * 墙面/地面光斑里的实时阴影都会跟随。</p>
 *
 * <h2>过滤规则</h2>
 * <ul>
 *   <li><b>排除</b> {@link Display}（探照灯自身的灯罩/展示实体）、{@link Interaction}（0 尺寸参数总线）、
 *       {@link Marker}、{@link AreaEffectCloud}、{@link ExperienceOrb}、{@link ItemEntity}
 *       ——这些小掉落物不应该挡光；</li>
 *   <li><b>防自遮挡</b>：包围盒中心距灯口 {@code origin} 小于 {@value #MIN_ORIGIN_DISTANCE} 格的实体排除，
 *       避免日蚀飞机/探照灯自身碰撞箱把自家灯挡死，也避免玩家紧贴灯口时异常全黑；</li>
 *   <li>按包围盒中心到灯口的距离由近到远排序，最多保留 {@value #MAX_ENTITIES} 个；</li>
 *   <li>包围盒微扩 {@value #INFLATE} 格，防止零厚度部件（盔甲架手臂、旗帜等）在 Slab 求交里漏掉。</li>
 * </ul>
 *
 * <p>本类<b>无 Iris 依赖</b>，GPU 与 CPU 两条遮挡路径共用同一份过滤结果，开关只有一个：
 * {@link IrisAddonConfig#beamEntityOcclusionEnabled()}。</p>
 */
public final class BeamEntityOccluder {
    /** GPU DDA 着色器里 uniform 数组的容量。 */
    public static final int MAX_ENTITIES = 32;
    /** 实体包围盒中心与灯口的最近距离（格）。 */
    public static final double MIN_ORIGIN_DISTANCE = 0.65D;
    /** 包围盒微扩（格）。 */
    public static final double INFLATE = 0.02D;

    private static final double MIN_ORIGIN_DISTANCE_SQ =
            MIN_ORIGIN_DISTANCE * MIN_ORIGIN_DISTANCE;

    private BeamEntityOccluder() {
    }

    /** 光锥世界包围盒（AABB query volume，不参与求交）。 */
    public static AABB coneBounds(VolumetricBeam beam) {
        return coneBounds(beam.originX(), beam.originY(), beam.originZ(), beam.axis(),
                beam.range(), beam.angleDeg(), beam.startOffset());
    }

    public static AABB coneBounds(double originX, double originY, double originZ, Vector3f axis,
                                  float range, float angleDeg, float startOffset) {
        Vector3f direction = new Vector3f(axis).normalize();
        float tanHalf = (float) Math.tan(Math.toRadians(angleDeg * 0.5D));
        float coneLength = Math.max(0.01F, range - startOffset);
        double radius = Math.max(0.05D, tanHalf * coneLength);
        double apexX = originX + direction.x() * startOffset;
        double apexY = originY + direction.y() * startOffset;
        double apexZ = originZ + direction.z() * startOffset;
        double farX = originX + direction.x() * range;
        double farY = originY + direction.y() * range;
        double farZ = originZ + direction.z() * range;
        return new AABB(
                Math.min(apexX, farX) - radius, Math.min(apexY, farY) - radius,
                Math.min(apexZ, farZ) - radius,
                Math.max(apexX, farX) + radius, Math.max(apexY, farY) + radius,
                Math.max(apexZ, farZ) + radius);
    }

    /**
     * 查询并过滤光锥内的实体遮挡盒（世界坐标）。
     *
     * @return 由近到远排序、最多 {@value #MAX_ENTITIES} 个、已微扩的 {@link AABB} 列表；
     *         开关关闭 / 没有世界 / 没有实体时返回空列表
     */
    public static List<AABB> collect(ClientLevel level, VolumetricBeam beam) {
        if (level == null || beam == null) {
            return List.of();
        }
        return collect(level, beam.originX(), beam.originY(), beam.originZ(), beam.axis(),
                beam.range(), beam.angleDeg(), beam.startOffset(), beam.ignoreRootEntityId());
    }

    public static List<AABB> collect(ClientLevel level, double originX, double originY, double originZ,
                                     Vector3f axis, float range, float angleDeg, float startOffset) {
        return collect(level, originX, originY, originZ, axis, range, angleDeg, startOffset, -1);
    }

    public static List<AABB> collect(ClientLevel level, double originX, double originY, double originZ,
                                     Vector3f axis, float range, float angleDeg, float startOffset,
                                     int ignoreRootEntityId) {
        if (level == null || axis == null || !IrisAddonConfig.beamEntityOcclusionEnabled()) {
            return List.of();
        }
        float partialTick = currentPartialTick();
        AABB bounds = coneBounds(originX, originY, originZ, axis, range, angleDeg, startOffset).inflate(2.0D);
        Vec3 origin = new Vec3(originX, originY, originZ);
        List<Entity> entities;
        try {
            entities = level.getEntities((Entity) null, bounds,
                    entity -> isBeamOccluder(entity, origin, ignoreRootEntityId, partialTick));
        } catch (Throwable throwable) {
            return List.of();
        }
        if (entities.isEmpty()) {
            return List.of();
        }
        List<AABB> boxes = new ArrayList<>(Math.min(entities.size(), MAX_ENTITIES));
        for (Entity entity : entities) {
            AABB box = interpolatedBox(entity, partialTick);
            if (box == null) {
                continue;
            }
            boxes.add(box.inflate(INFLATE));
        }
        if (boxes.size() > 1) {
            boxes.sort(Comparator.comparingDouble(box -> box.getCenter().distanceToSqr(origin)));
        }
        if (boxes.size() > MAX_ENTITIES) {
            return new ArrayList<>(boxes.subList(0, MAX_ENTITIES));
        }
        return boxes;
    }

    private static boolean isBeamOccluder(Entity entity, Vec3 origin, int ignoreRootEntityId, float partialTick) {
        if (entity == null || entity.isRemoved()) {
            return false;
        }
        if (ignoreRootEntityId >= 0) {
            Entity root = entity.getRootVehicle();
            if ((root != null ? root : entity).getId() == ignoreRootEntityId) {
                // 排除发光源载具自身以及机舱内的全部乘员，防止高速飞行/网络同步时自遮挡闪烁。
                return false;
            }
        }
        if (entity instanceof Display
                || entity instanceof Interaction
                || entity instanceof Marker
                || entity instanceof AreaEffectCloud
                || entity instanceof ExperienceOrb
                || entity instanceof ItemEntity) {
            return false;
        }
        AABB box = interpolatedBox(entity, partialTick);
        if (box == null || box.getXsize() <= 1.0E-4D || box.getYsize() <= 1.0E-4D
                || box.getZsize() <= 1.0E-4D) {
            return false;
        }
        // 防自遮挡：包围灯口或距灯口 < 0.65 格的实体不挡光，避免贴脸或高速穿模时整束光瞬间熄灭。
        if (box.contains(origin)) {
            return false;
        }
        return box.getCenter().distanceToSqr(origin) >= MIN_ORIGIN_DISTANCE_SQ;
    }

    /** 把实体的 tick 碰撞箱平移到当前渲染帧的平滑插值位置，消除 20Hz 实体影子抖动与穿模。 */
    private static AABB interpolatedBox(Entity entity, float partialTick) {
        AABB box = entity.getBoundingBox();
        if (box == null) {
            return null;
        }
        Vec3 interp = entity.getPosition(partialTick);
        double dx = interp.x - entity.getX();
        double dy = interp.y - entity.getY();
        double dz = interp.z - entity.getZ();
        if (dx * dx + dy * dy + dz * dz < 1.0E-8D) {
            return box;
        }
        return box.move(dx, dy, dz);
    }

    private static float currentPartialTick() {
        try {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft != null && minecraft.getDeltaTracker() != null) {
                return minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(false);
            }
        } catch (Throwable ignored) {
            // Fall back to tick-end position.
        }
        return 1.0F;
    }
}
