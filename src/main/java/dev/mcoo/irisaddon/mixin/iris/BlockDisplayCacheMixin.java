package dev.mcoo.irisaddon.mixin.iris;

import dev.mcoo.irisaddon.BlockDisplayPerfCache;
import dev.mcoo.irisaddon.IrisBloomCollector;
import net.minecraft.world.entity.Display;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * 直接在 {@link Display.BlockDisplay} 实例上挂轻量缓存字段，彻底消除高频 WeakHashMap 查表开销。
 */
@Mixin(Display.BlockDisplay.class)
public abstract class BlockDisplayCacheMixin implements BlockDisplayPerfCache.Carrier {
    @Unique private IrisBloomCollector.Lamp mcooIris$cachedLamp;
    @Unique private Display.RenderState mcooIris$nonBeamState;
    @Unique private BlockState mcooIris$nonBeamBlock;
    @Unique private Display.RenderState mcooIris$cullState;
    @Unique private AABB mcooIris$cullBox;
    @Unique private float mcooIris$maxScale;
    @Unique private boolean mcooIris$searchlightScale;
    @Unique private boolean mcooIris$emissiveBulb;
    @Unique private double mcooIris$cullX;
    @Unique private double mcooIris$cullY;
    @Unique private double mcooIris$cullZ;
    @Unique private float mcooIris$cullYRot;
    @Unique private float mcooIris$cullXRot;

    @Override
    public IrisBloomCollector.Lamp mcooIris$cachedLamp() {
        return mcooIris$cachedLamp;
    }

    @Override
    public void mcooIris$setCachedLamp(IrisBloomCollector.Lamp lamp) {
        mcooIris$cachedLamp = lamp;
    }

    @Override
    public Display.RenderState mcooIris$nonBeamState() {
        return mcooIris$nonBeamState;
    }

    @Override
    public BlockState mcooIris$nonBeamBlock() {
        return mcooIris$nonBeamBlock;
    }

    @Override
    public void mcooIris$setNonBeam(Display.RenderState state, BlockState block) {
        mcooIris$nonBeamState = state;
        mcooIris$nonBeamBlock = block;
    }

    @Override
    public Display.RenderState mcooIris$cullState() {
        return mcooIris$cullState;
    }

    @Override
    public AABB mcooIris$cullBox() {
        return mcooIris$cullBox;
    }

    @Override
    public float mcooIris$maxScale() {
        return mcooIris$maxScale;
    }

    @Override
    public boolean mcooIris$searchlightScale() {
        return mcooIris$searchlightScale;
    }

    @Override
    public boolean mcooIris$emissiveBulb() {
        return mcooIris$emissiveBulb;
    }

    @Override
    public double mcooIris$cullX() {
        return mcooIris$cullX;
    }

    @Override
    public double mcooIris$cullY() {
        return mcooIris$cullY;
    }

    @Override
    public double mcooIris$cullZ() {
        return mcooIris$cullZ;
    }

    @Override
    public float mcooIris$cullYRot() {
        return mcooIris$cullYRot;
    }

    @Override
    public float mcooIris$cullXRot() {
        return mcooIris$cullXRot;
    }

    @Override
    public void mcooIris$setCullCache(Display.RenderState state, AABB box, float maxScale,
                                      boolean searchlightScale, boolean emissiveBulb,
                                      double x, double y, double z, float yRot, float xRot) {
        mcooIris$cullState = state;
        mcooIris$cullBox = box;
        mcooIris$maxScale = maxScale;
        mcooIris$searchlightScale = searchlightScale;
        mcooIris$emissiveBulb = emissiveBulb;
        mcooIris$cullX = x;
        mcooIris$cullY = y;
        mcooIris$cullZ = z;
        mcooIris$cullYRot = yRot;
        mcooIris$cullXRot = xRot;
    }
}
