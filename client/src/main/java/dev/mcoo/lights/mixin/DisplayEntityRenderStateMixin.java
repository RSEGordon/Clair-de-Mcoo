package dev.mcoo.lights.mixin;

import dev.mcoo.lights.client.SearchlightCone;
import dev.mcoo.lights.client.iris.IrisBloomCollector;
import net.minecraft.client.renderer.entity.state.DisplayEntityRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * 给展示实体的渲染状态挂两个字段：
 * <ul>
 *   <li>光束参数：extract 阶段算好，submit 阶段拿来画锥体；</li>
 *   <li>Bloom 强度：extract 阶段按 {@code brightnessOverride} 曲线算好，
 *       {@code BlockDisplayRenderer#submitInner} 阶段连同真实 BakedQuad 几何一起登记。</li>
 * </ul>
 */
@Mixin(DisplayEntityRenderState.class)
public abstract class DisplayEntityRenderStateMixin implements SearchlightCone.BeamCarrier,
        IrisBloomCollector.BloomCarrier {
    @Unique
    private SearchlightCone.BeamState mcoo$beamState;

    @Unique
    private float mcoo$bloomIntensity;

    @Override
    public SearchlightCone.BeamState mcoo$beamState() {
        return this.mcoo$beamState;
    }

    @Override
    public void mcoo$setBeamState(SearchlightCone.BeamState state) {
        this.mcoo$beamState = state;
    }

    @Override
    public float mcoo$bloomIntensity() {
        return this.mcoo$bloomIntensity;
    }

    @Override
    public void mcoo$setBloomIntensity(float intensity) {
        this.mcoo$bloomIntensity = intensity;
    }
}
