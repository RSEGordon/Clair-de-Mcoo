package dev.mcoo.irisaddon.mixin.iris;

import dev.mcoo.irisaddon.IrisBloomCollector;
import net.minecraft.client.renderer.entity.state.DisplayEntityRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * 给展示实体的渲染状态挂一个 Bloom 强度字段：extract 阶段按 {@code brightnessOverride}
 * 曲线算好，{@code BlockDisplayRenderer#submitInner} 阶段连同真实 BakedQuad 几何一起登记。
 *
 * <p>字段名统一 {@code mcooIris$} 前缀，绝不与官方 {@code mcoo-lights-client} 的
 * {@code mcoo$beamState} 冲突（两者可以同时装在同一个 {@code DisplayEntityRenderState} 上）。</p>
 */
@Mixin(DisplayEntityRenderState.class)
public abstract class DisplayEntityRenderStateMixin implements IrisBloomCollector.BloomCarrier {
    @Unique
    private float mcooIris$bloomIntensity;
    @Unique
    private int mcooIris$emissiveColor;
    @Unique private IrisBloomCollector.Lamp mcooIris$lamp;

    @Override public IrisBloomCollector.Lamp mcooIris$lamp() { return mcooIris$lamp; }
    @Override public void mcooIris$setLamp(IrisBloomCollector.Lamp lamp) { mcooIris$lamp = lamp; }

    @Override
    public float mcooIris$bloomIntensity() {
        return this.mcooIris$bloomIntensity;
    }

    @Override
    public void mcooIris$setBloomIntensity(float intensity) {
        this.mcooIris$bloomIntensity = intensity;
    }

    @Override
    public int mcooIris$emissiveColor() {
        return this.mcooIris$emissiveColor;
    }

    @Override
    public void mcooIris$setEmissiveColor(int argb) {
        this.mcooIris$emissiveColor = argb;
    }
}
