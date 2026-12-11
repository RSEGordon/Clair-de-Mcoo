package dev.mcoo.lights.mixin;

import dev.mcoo.lights.client.SearchlightCone;
import net.minecraft.client.renderer.entity.state.DisplayEntityRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * 给展示实体的渲染状态挂一个"光束参数"字段：extract 阶段算好，submit 阶段拿来画锥体。
 */
@Mixin(DisplayEntityRenderState.class)
public abstract class DisplayEntityRenderStateMixin implements SearchlightCone.BeamCarrier {
    @Unique
    private SearchlightCone.BeamState mcoo$beamState;

    @Override
    public SearchlightCone.BeamState mcoo$beamState() {
        return this.mcoo$beamState;
    }

    @Override
    public void mcoo$setBeamState(SearchlightCone.BeamState state) {
        this.mcoo$beamState = state;
    }
}
