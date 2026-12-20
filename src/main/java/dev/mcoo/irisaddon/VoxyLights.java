package dev.mcoo.irisaddon;

import java.lang.reflect.Field;
import java.util.*;
import java.util.function.BiConsumer;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Optional Voxy bridge. Capture lamps and occluders during meshing without loading terrain. */
public final class VoxyLights {
    private record Section(int x,int y,int z) {}
    private record Lamp(BlockPos pos,BlockState state) {}
    private static final Map<Section,List<Lamp>> cache = new LinkedHashMap<>();
    // Share the old 1024 * 128 lamp budget across sections. A single facade may
    // occupy all 32 rows; truncating in Y-major mesh order erased its upper floors.
    private static final int MAX_LAMPS = 131072;
    private static int cachedLamps;
    private record Occluders(BitSet full, Short2ObjectOpenHashMap<VoxelShape> partial) {}
    private static final Map<Section,Occluders> solids = new LinkedHashMap<>();
    private static volatile Object engine;
    private static volatile boolean failed;
    private static int frame = -1;

    public static synchronized void clear() {
        engine=null;
        frame=-1;
        cache.clear();
        cachedLamps=0;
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
            Short2ObjectOpenHashMap<VoxelShape> partial = null;
            VoxelShape shape = null;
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
                    shape = !opaque && state != null && state.canOcclude() ? state.getOcclusionShape() : null;
                    if (shape != null && shape.isEmpty()) shape = null;
                    if(!WorldLightBlockScanner.isEmissiveCandidate(state)) state=null;
                }
                if(opaque) solid.set(i);
                else if (shape != null) {
                    if (partial == null) partial = new Short2ObjectOpenHashMap<>();
                    partial.put((short)i, shape);
                }
                if(state!=null) lights.add(new Lamp(new BlockPos(x*32+(i&31),y*32+(i>>10),z*32+((i>>5)&31)),state));
            }
            synchronized(VoxyLights.class) {
                if(world!=engine) return;
                solids.remove(key);
                if(!solid.isEmpty() || partial != null) solids.put(key,new Occluders(solid,partial));
                if(solids.size()>4096) solids.remove(solids.keySet().iterator().next());
                List<Lamp> previous = cache.remove(key);
                if (previous != null) cachedLamps -= previous.size();
                if (!lights.isEmpty()) {
                    cache.put(key,List.copyOf(lights));
                    cachedLamps += lights.size();
                }
                while (cache.size()>1024 || cachedLamps>MAX_LAMPS) {
                    cachedLamps -= cache.remove(cache.keySet().iterator().next()).size();
                }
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
            double distance=eye.distanceToSqr(lamp.pos.getX()+.5,lamp.pos.getY()+.5,lamp.pos.getZ()+.5);
            if(distance>512*512) continue;
            BlockState state=lamp.state;
            LevelChunk chunk=level.getChunkSource().getChunkNow(lamp.pos.getX() >> 4,lamp.pos.getZ() >> 4);
            if(chunk!=null) {
                if (WorldLightBlockScanner.hasSection(lamp.pos)) continue;
                state=chunk.getBlockState(lamp.pos);
                if(!WorldLightBlockScanner.isEmissiveCandidate(state)) continue;
            }
            submit.accept(lamp.pos,state);
        }
    }

    // Start at the rendered flame, not the cell centre. For nearby lamps only test
    // the immediate surround, where the screen depth bias can hide thin occluders.
    static boolean blocked(ClientLevel level, BlockPos pos, Vec3 source, Vec3 eye, boolean distant) {
        int x=pos.getX(), y=pos.getY(), z=pos.getZ();
        double dx=eye.x-source.x, dy=eye.y-source.y, dz=eye.z-source.z;
        double sx=1/Math.abs(dx), sy=1/Math.abs(dy), sz=1/Math.abs(dz);
        double tx=firstBoundary(source.x,x,dx), ty=firstBoundary(source.y,y,dy), tz=firstBoundary(source.z,z,dz);
        double end = distant ? 1 : Math.min(1, 8 / source.distanceTo(eye));
        int cx=Integer.MIN_VALUE, cy=0, cz=0;
        Occluders cells=null;
        LevelChunk chunk=null;
        int chunkX=Integer.MIN_VALUE, chunkZ=0;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        while(true) {
            double t=Math.min(tx,Math.min(ty,tz));
            if(!(t<end)) return false;
            if(tx==t){x+=dx>0?1:-1;tx+=sx;}
            if(ty==t){y+=dy>0?1:-1;ty+=sy;}
            if(tz==t){z+=dz>0?1:-1;tz+=sz;}
            if (chunkX != (x>>4) || chunkZ != (z>>4)) {
                chunkX = x>>4; chunkZ = z>>4;
                chunk = level.getChunkSource().getChunkNow(chunkX,chunkZ);
            }
            VoxelShape shape;
            if (chunk != null) {
                BlockState state = chunk.getBlockState(cursor.set(x,y,z));
                if (state.isSolidRender()) return true;
                if (!state.canOcclude()) continue;
                shape = state.getOcclusionShape();
            } else {
                if (!distant) continue;
                if(cx!=(x>>5)||cy!=(y>>5)||cz!=(z>>5)) {
                    cx=x>>5; cy=y>>5; cz=z>>5;
                    synchronized(VoxyLights.class) { cells=solids.get(new Section(cx,cy,cz)); }
                }
                if (cells == null) continue;
                int index = ((y&31)<<10)|((z&31)<<5)|(x&31);
                if (cells.full.get(index)) return true;
                if (cells.partial == null) continue;
                shape = cells.partial.get((short)index);
            }
            if (shape != null && shape.clip(source,eye,cursor.set(x,y,z)) != null) return true;
        }
    }

    private static double firstBoundary(double origin, int cell, double direction) {
        if (direction == 0) return Double.POSITIVE_INFINITY;
        return ((direction > 0 ? cell + 1 : cell) - origin) / direction;
    }

    private static void disable(Exception e) {
        failed=true;
        clear();
        McooLightIrisAddon.LOGGER.warn("Voxy light mapping unavailable",e);
    }
}
