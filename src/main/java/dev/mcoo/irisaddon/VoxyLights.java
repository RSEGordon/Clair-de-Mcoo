package dev.mcoo.irisaddon;

import java.lang.reflect.Field;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.concurrent.CompletableFuture;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Optional Voxy bridge. Only the Voxy cache is queried, never vanilla chunk loading. */
public final class VoxyLights {
    private record Section(int x,int y,int z) {}
    private record Lamp(BlockPos pos,BlockState state) {}
    private static final Map<Section,List<Lamp>> cache = new LinkedHashMap<>();
    // Share the old 1024 * 128 lamp budget across sections. A single facade may
    // occupy all 32 rows; truncating in Y-major mesh order erased its upper floors.
    private static final int MAX_LAMPS = 131072;
    private static final int MAX_SECTIONS = 4096;
    private static int cachedLamps;
    private record Occluders(BitSet full, Short2ObjectOpenHashMap<VoxelShape> partial) {}
    // A missing entry has never been tested (or was evicted). Only a completed
    // level-zero lookup may declare an unobstructed section along a sightline.
    private static final Occluders EMPTY = new Occluders(new BitSet(0), null);
    private static final Map<Section,Occluders> solids = new LinkedHashMap<>(256, .75f, true);
    private static final LinkedHashSet<Section> sightlines = new LinkedHashSet<>();
    private static volatile Object engine;
    private static volatile boolean failed;
    private static int frame = -1;
    private static final LinkedHashSet<Section> pending = new LinkedHashSet<>();
    private static final Map<Section,Long> checked = new LinkedHashMap<>();
    private static CompletableFuture<Void> worker;
    private static volatile boolean refinementFailed;
    private static volatile Vec3 camera;
    private static int scheduledFrame = -1;
    private static final int MAX_PENDING = 2048;
    private static final int RANGE = 512;
    private static final int SECTION_RANGE = RANGE + 28;

    // Vanilla sections are 16³, Voxy level zero is 32³. A loaded chunk can leave
    // the vanilla window without a fresh Voxy mesh ever being requested for it.
    static synchronized void handoff(int x,int y,int z) {
        if (engine == null || refinementFailed || pending.size() >= MAX_PENDING) return;
        pending.addFirst(new Section(x>>1,y>>1,z>>1));
    }

    // A single bounded batch may be reading Voxy's storage. Drain it before the
    // renderer releases its world reference, without holding the publication lock.
    public static void shutdown() {
        clear();
        if (worker != null) worker.handle((result, error) -> null).join();
        worker = null;
    }

    public static synchronized void clear() {
        engine=null;
        frame=-1;
        cache.clear();
        cachedLamps=0;
        solids.clear();
        sightlines.clear();
        pending.clear();
        checked.clear();
        scheduledFrame = -1;
        camera = null;
        refinementFailed = false;
    }

    public static void visible(Object renderer) {
        if (failed || !IrisStageHooks.isInWorldRender() || !IrisCompat.shadersActive()) return;
        try {
            Object current=renderer.getClass().getMethod("getEngine").invoke(renderer);
            if (engine!=current) { clear(); engine=current; }
            camera = net.minecraft.client.Minecraft.getInstance().gameRenderer.mainCamera().position();
            frame=IrisLampFaceCollector.frame();
        } catch (ReflectiveOperationException | RuntimeException e) { disable(e); }
    }

    public static void mesh(Object factory,Object section) {
        Object world=engine;
        if (failed || world==null) return;
        try {
            var cls=section.getClass();
            int lod = cls.getField("lvl").getInt(section);
            if (lod < 0 || lod > 4) return;
            Field field=factory.getClass().getDeclaredField("world");
            field.setAccessible(true);
            if (field.get(factory)!=world) return;
            var key=new Section(cls.getField("x").getInt(section),cls.getField("y").getInt(section),cls.getField("z").getInt(section));
            long[] data=(long[])cls.getMethod("_unsafeGetRawDataArray").invoke(section);
            if (data.length!=32768) return;
            if (lod == 0) capture(world,key,data,0);
            else locate(world,key,lod,data);
        } catch (ReflectiveOperationException | RuntimeException e) { disable(e); }
    }

    // Coarse meshes select one representative block by opacity, often losing end
    // rods against masonry. Block light is a search hint only, never an emitter.
    private static void locate(Object world, Section parent, int lod, long[] data) {
        Vec3 eye = camera;
        if (eye == null || refinementFailed) return;
        int side = 32 << lod;
        double reach = RANGE + side * .87;
        if (eye.distanceToSqr((parent.x+.5)*side,(parent.y+.5)*side,(parent.z+.5)*side) > reach*reach) return;
        int shift = 5-lod;
        BitSet hints = null;
        for (int i=0; i<data.length; i++) {
            // Voxy 0.2.19 stores block light in the high nibble, sky in the low nibble.
            if ((data[i] >>> 60) < 10-lod*2) continue;
            if (hints == null) hints = new BitSet();
            int dx=(i&31)>>shift, dz=((i>>5)&31)>>shift, dy=(i>>10)>>shift;
            hints.set(dx | (dz<<4) | (dy<<8));
        }
        if (hints == null) return;
        long now = System.nanoTime();
        synchronized (VoxyLights.class) {
            if (world != engine) return;
            for (int i=hints.nextSetBit(0); i>=0; i=hints.nextSetBit(i+1)) {
                int x = (parent.x<<lod)+(i&15), z=(parent.z<<lod)+((i>>4)&15), y=(parent.y<<lod)+(i>>8);
                if (eye.distanceToSqr(x*32+16,y*32+16,z*32+16)>SECTION_RANGE*SECTION_RANGE) continue;
                Section key = new Section(x,y,z);
                Long time = checked.get(key);
                if (time!=null && now-time<2_000_000_000L) continue;
                if (pending.size()<MAX_PENDING) pending.add(key);
            }
        }
    }

    private static void refine(Vec3 eye) {
        Object world=engine;
        if (world==null || refinementFailed || scheduledFrame==frame || (worker!=null && !worker.isDone())) return;
        Section[] batch;
        synchronized(VoxyLights.class) {
            if (pending.isEmpty() && sightlines.isEmpty()) return;
            // Keep the existing four reads per frame. Reserve one for new lamps
            // even when many visible lights are waiting for the same wall.
            batch=new Section[Math.min(4,pending.size()+sightlines.size())];
            for(int i=0;i<batch.length;i++) {
                batch[i]=pending.isEmpty() || (i<3 && !sightlines.isEmpty())
                        ? sightlines.removeFirst() : pending.removeFirst();
            }
        }
        scheduledFrame=frame;
        worker=CompletableFuture.runAsync(() -> {
            try {
                var acquire=world.getClass().getMethod("acquireIfExists",int.class,int.class,int.class,int.class);
                for (Section key: batch) {
                    if (engine!=world) return;
                    if (eye.distanceToSqr(key.x*32+16,key.y*32+16,key.z*32+16)>SECTION_RANGE*SECTION_RANGE) continue;
                    long started = System.nanoTime();
                    Object section=acquire.invoke(world,0,key.x,key.y,key.z);
                    if(section==null) {
                        // Voxy omits empty sections from storage. Never overwrite
                        // a mesh that arrived while the storage lookup was running.
                        synchronized (VoxyLights.class) {
                            if (world==engine && !solids.containsKey(key)) publishOccluders(key, EMPTY);
                        }
                        continue;
                    }
                    try {
                        long[] data=(long[])section.getClass().getMethod("_unsafeGetRawDataArray").invoke(section);
                        if (data.length==32768) capture(world,key,data,started);
                    } finally { section.getClass().getMethod("release").invoke(section); }
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                if (world==engine) {
                    refinementFailed=true;
                    McooLightIrisAddon.LOGGER.warn("Voxy detailed lamp lookup unavailable; retaining mesh lights", e);
                }
            }
        });
    }

    private static void capture(Object world,Section key,long[] data,long started) throws ReflectiveOperationException {
            int x=key.x,y=key.y,z=key.z;
            Object mapper=world.getClass().getMethod("getMapper").invoke(world);
            var lookup=mapper.getClass().getMethod("getBlockStateFromBlockId",int.class);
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
                if (started != 0 && checked.getOrDefault(key,Long.MIN_VALUE)>started) return;
                pending.remove(key);
                checked.remove(key);
                checked.put(key,System.nanoTime());
                if (checked.size()>MAX_SECTIONS) checked.remove(checked.keySet().iterator().next());
                publishOccluders(key, solid.isEmpty() && partial == null ? EMPTY : new Occluders(solid,partial));
                List<Lamp> previous = cache.remove(key);
                if (previous != null) cachedLamps -= previous.size();
                if (!lights.isEmpty()) {
                    cache.put(key,List.copyOf(lights));
                    cachedLamps += lights.size();
                }
                // Keep sparse light sections for as long as the corresponding
                // lookup history; otherwise cold mesh bursts evict visible lamps.
                while (cache.size()>MAX_SECTIONS || cachedLamps>MAX_LAMPS) {
                    cachedLamps -= cache.remove(cache.keySet().iterator().next()).size();
                }
            }
    }

    // Caller holds the cache lock. A newly generated mesh replaces even an empty result.
    private static void publishOccluders(Section key, Occluders cells) {
        sightlines.remove(key);
        solids.put(key,cells);
        if(solids.size()>MAX_SECTIONS) solids.remove(solids.keySet().iterator().next());
    }

    private static synchronized Occluders sightline(Section key) {
        Occluders cells = solids.get(key);
        if (cells == null && engine != null && !refinementFailed && sightlines.size() < MAX_PENDING) {
            pending.remove(key);
            sightlines.add(key);
        }
        return cells;
    }

    static void collect(ClientLevel level,Vec3 eye,BiConsumer<BlockPos,BlockState> submit) {
        if(failed || frame!=IrisLampFaceCollector.frame()) return;
        refine(eye);
        List<List<Lamp>> nearby=new ArrayList<>();
        synchronized(VoxyLights.class) {
            cache.forEach((s,lights)->{
                if(eye.distanceToSqr(s.x*32+16,s.y*32+16,s.z*32+16)<SECTION_RANGE*SECTION_RANGE) nearby.add(lights);
            });
        }
        for(var list:nearby) for(var lamp:list) {
            if(lamp.state.getLightEmission()<IrisAddonConfig.starburstMinBrightness()) continue;
            double distance=eye.distanceToSqr(lamp.pos.getX()+.5,lamp.pos.getY()+.5,lamp.pos.getZ()+.5);
            if(distance>RANGE*RANGE) continue;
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
                    cells=sightline(new Section(cx,cy,cz));
                    if (cells == null) return true; // visibility pending, retry on the next frame
                }
                if (cells == EMPTY) continue;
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
