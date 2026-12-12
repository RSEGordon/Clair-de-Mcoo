package dev.mcoo.irisaddon.mixin.flyme;

import dev.flymetothemcoo.adapter262.client.state.ClientProxyStateRegistry;
import dev.flymetothemcoo.adapter262.proxy.ProxyClientHooks;
import dev.mcoo.irisaddon.IrisAddonConfig;
import dev.mcoo.irisaddon.IrisCompat;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 扩展 {@code flymetothemcoo} 载具代理实体的视锥剔除包围盒并防止背对飞机时灯光突然消失。
 *
 * <p>问题：{@code ProxyModelRenderer} 继承自 {@link EntityRenderer}，未覆盖
 * {@code getBoundingBoxForCulling}，因此当飞机本身位于玩家身后或视野边缘、但其前着陆灯光束与
 * 跑道光斑仍向前延伸 40~60 格进入玩家视野时，原版视锥剔除（以及 {@code entityculling} 模组）
 * 会把小小的代理实体直接剔掉，导致光束与机翼突然消失。</p>
 *
 * <p>本 Mixin 位于 {@code mcoo_light_iris_addon.flymetothemcoo.mixins.json}，仅在 Iris 与
 * {@code flymetothemcoo} 同时加载时应用，且只在 Iris 光影开启 + 飞机灯光适配启用时介入：</p>
 * <ul>
 *   <li>将开灯载具的剔除包围盒扩大 {@value #LIGHT_CULL_INFLATE} 格（关灯扩大 {@value #WING_CULL_INFLATE} 格
 *       覆盖宽机翼）；</li>
 *   <li>玩家 128 格内开灯载具在 {@code shouldRender} 直接放行，避免背对飞机站立在光柱中时
 *       光束与自身投影突然消失。</li>
 * </ul>
 */
@Mixin(EntityRenderer.class)
public abstract class ProxyEntityCullingMixin<T extends Entity> {
    private static final double LIGHT_CULL_INFLATE = 64.0D;
    private static final double WING_CULL_INFLATE = 16.0D;
    private static final double KEEP_RENDER_DISTANCE_SQ = 128.0D * 128.0D;

    @Inject(method = "getBoundingBoxForCulling", at = @At("RETURN"), cancellable = true, require = 0)
    private void mcooIris$expandFlymeCullingBox(T entity, CallbackInfoReturnable<AABB> cir) {
        if (entity == null || !IrisCompat.shadersActive() || !IrisAddonConfig.flymeEnabled()) {
            return;
        }
        if (!ProxyClientHooks.isManagedProxy(entity)) {
            return;
        }
        AABB box = cir.getReturnValue();
        if (box == null) {
            return;
        }
        ClientProxyStateRegistry.ClientProxyState state = ClientProxyStateRegistry.get(entity);
        double inflate = (state != null && state.lightsOn()) ? LIGHT_CULL_INFLATE : WING_CULL_INFLATE;
        cir.setReturnValue(box.inflate(inflate));
    }

    @Inject(method = "shouldRender", at = @At("HEAD"), cancellable = true, require = 0)
    private void mcooIris$keepLitFlymeRendered(T entity, Frustum frustum,
                                               double camX, double camY, double camZ,
                                               CallbackInfoReturnable<Boolean> cir) {
        if (entity == null || !IrisCompat.shadersActive() || !IrisAddonConfig.flymeEnabled()) {
            return;
        }
        if (!ProxyClientHooks.isManagedProxy(entity)) {
            return;
        }
        ClientProxyStateRegistry.ClientProxyState state = ClientProxyStateRegistry.get(entity);
        if (state == null || !state.lightsOn()) {
            return;
        }
        if (entity.distanceToSqr(camX, camY, camZ) <= KEEP_RENDER_DISTANCE_SQ) {
            cir.setReturnValue(true);
        }
    }
}
