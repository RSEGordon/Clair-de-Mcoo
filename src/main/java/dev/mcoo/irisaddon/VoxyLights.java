package dev.mcoo.irisaddon;

import java.lang.reflect.Field;
import java.util.*;
import java.util.function.BiConsumer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/** Optional Voxy 0.2.19 bridge. Copy only emissive positions during meshing, never acquire terrain from disk. */
public final class VoxyLights {
    private record Section(int x,int y,int z) {}
    private record Lamp(BlockPos pos,BlockState state) {}
    private static final Map<Section,List<Lamp>> cache = new LinkedHashMap<>();
    private static final Map<Section,BitSet> solids = new LinkedHashMap<>();
    private static volatile Object engine;
    private static volatile boolean failed;
    private static int frame = -1;

    public static synchronized void clear() {
        engine=null;
        frame=-1;
        cache.clear();
        solids.clear();
    }

    public static void visible(Object renderer) {
        if (failed || !IrisStageHooks.isInWorldRender() || !IrisCompat.shadersActive()) return;
        try {
            Object current=renderer.getClass().getMethod("getEngine").invoke(renderer);
            if (engine!=current) { clear(); engine=current; }
            frame=IrisLampFaceCollector.frame();
        } catch (ReflectiveOperationException | RuntimeException e) { disable(e); }
    }

    public static void mesh(Object factory,Object section) {
        Object world=engine;
        if (failed || world==null) return;
        try {
            var cls=section.getClass();
            // Coarser cells can represent a whole building. Never invent a bulb at their centre.
            if (cls.getField("lvl").getInt(section)!=0) return;
            Field field=factory.getClass().getDeclaredField("world");
            field.setAccessible(true);
            if (field.get(factory)!=world) return;
            int x=cls.getField("x").getInt(section), y=cls.getField("y").getInt(section), z=cls.getField("z").getInt(section);
            var key=new Section(x,y,z);
            Object mapper=world.getClass().getMethod("getMapper").invoke(world);
            var lookup=mapper.getClass().getMethod("getBlockStateFromBlockId",int.class);
            long[] data=(long[])cls.getMethod("_unsafeGetRawDataArray").invoke(section);
            if (data.length!=32768) return;
            List<Lamp> lights=new ArrayList<>();
            BitSet solid = new BitSet();
            boolean opaque = false;
            int last=-1;
            BlockState state=null;
            for(int i=0;i<data.length;i++) {
                int id=(int)(data[i]>>>27)&0xfffff;
                if(id==0) continue;
                if(id!=last) {
                    last=id;
                    state=(BlockState)lookup.invoke(mapper,id);
                    opaque=state!=null && state.isSolidRender();
                    if(!WorldLightBlockScanner.isEmissiveCandidate(state)) state=null;
                }
                if(opaque) solid.set(i);
                if(state!=null && lights.size()<128) lights.add(new Lamp(new BlockPos(x*32+(i&31),y*32+(i>>10),z*32+((i>>5)&31)),state));
            }
            synchronized(VoxyLights.class) {
                if(world!=engine) return;
                if(solid.isEmpty()) solids.remove(key);
                else solids.put(key,solid);
                if(solids.size()>4096) solids.remove(solids.keySet().iterator().next());
                if(lights.isEmpty()) cache.remove(key);
                else cache.put(key,List.copyOf(lights));
                if(cache.size()>1024) cache.remove(cache.keySet().iterator().next());
            }
        } catch (ReflectiveOperationException | RuntimeException e) { disable(e); }
    }

    static void collect(ClientLevel level,Vec3 eye,BiConsumer<BlockPos,BlockState> submit) {
        if(failed || frame!=IrisLampFaceCollector.frame()) return;
        List<List<Lamp>> nearby=new ArrayList<>();
        synchronized(VoxyLights.class) {
            cache.forEach((s,lights)->{
                if(eye.distanceToSqr(s.x*32+16,s.y*32+16,s.z*32+16)<540*540) nearby.add(lights);
            });
        }
        for(var list:nearby) for(var lamp:list) {
            if(lamp.state.getLightEmission()<IrisAddonConfig.starburstMinBrightness()) continue;
            double distance=eye.distanceToSqr(Vec3.atCenterOf(lamp.pos));
            if(distance>512*512) continue;
            BlockState state=lamp.state;
            if(level.getChunkSource().getChunkNow(lamp.pos.getX() >> 4,lamp.pos.getZ() >> 4)!=null) {
                if(distance<=84*84) continue;
                state=level.getBlockState(lamp.pos);
                if(!WorldLightBlockScanner.isEmissiveCandidate(state)) continue;
            }
            submit.accept(lamp.pos,state);
        }
    }

    // Traverse the full-resolution Voxy cells from the lamp towards the camera.
    // Skip the emitter's own cell. Iris still handles near geometry and entities.
    static boolean blocked(BlockPos pos, Vec3 eye) {
        int x=pos.getX(), y=pos.getY(), z=pos.getZ();
        double dx=eye.x-x-.5, dy=eye.y-y-.5, dz=eye.z-z-.5;
        double sx=1/Math.abs(dx), sy=1/Math.abs(dy), sz=1/Math.abs(dz);
        double tx=sx*.5, ty=sy*.5, tz=sz*.5;
        int cx=Integer.MIN_VALUE, cy=0, cz=0;
        BitSet cells=null;
        while(true) {
            double t=Math.min(tx,Math.min(ty,tz));
            if(!(t<1)) return false;
            if(tx==t){x+=dx>0?1:-1;tx+=sx;}
            if(ty==t){y+=dy>0?1:-1;ty+=sy;}
            if(tz==t){z+=dz>0?1:-1;tz+=sz;}
            if(cx!=(x>>5)||cy!=(y>>5)||cz!=(z>>5)) {
                cx=x>>5; cy=y>>5; cz=z>>5;
                synchronized(VoxyLights.class) { cells=solids.get(new Section(cx,cy,cz)); }
            }
            if(cells!=null && cells.get(((y&31)<<10)|((z&31)<<5)|(x&31))) return true;
        }
    }

    private static void disable(Exception e) {
        failed=true;
        clear();
        McooLightIrisAddon.LOGGER.warn("Voxy light mapping unavailable",e);
    }
}
