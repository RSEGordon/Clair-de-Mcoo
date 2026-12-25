package dev.mcoo.irisaddon;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Vector3f;

import java.util.*;
import java.util.concurrent.*;

/** Render-thread material registry. Background workers only see resource streams and pixel data. */
final class LabMaterials {
    private static final int LIMIT = 128 << 20;
    private static final boolean BENCH = Boolean.getBoolean("mcoo.irisaddon.benchLog");
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r,"Mcoo LabPBR decode");
        t.setDaemon(true);
        return t;
    });
    private static final Map<BlockState,List<Face>> faces = new IdentityHashMap<>();
    private static final Map<Identifier,Source> sources = new HashMap<>();
    private static final Set<String> packs = new HashSet<>();
    private static final LinkedHashMap<Identifier,Maps> cache = new LinkedHashMap<>(64,.75f,true);
    private static final Map<Identifier,CompletableFuture<Maps>> loading = new HashMap<>();
    private static final Direction[] SIDES = {Direction.UP,Direction.DOWN,Direction.NORTH,
            Direction.SOUTH,Direction.WEST,Direction.EAST,null};
    private static BlockStateModelSet models;
    private static ResourceManager resources;
    private static int bytes;
    private static boolean force;
    private static long revision;
    private static long hits, misses, sampled, normals, metals;
    private static final Set<Identifier> logged = new HashSet<>();

    static void reset() {
        models = null;
        resources = null;
        faces.clear();
        sources.clear();
        packs.clear();
        cache.clear();
        logged.clear();
        loading.values().forEach(job -> job.cancel(false));
        loading.clear();
        bytes = 0;
        revision++;
    }

    static void beginFrame() {
        if (!IrisAddonConfig.pbr()
                || (!IrisAddonConfig.reflection() && !IrisAddonConfig.laserReflection())) {
            if (models != null) reset();
            return;
        }
        Minecraft client = Minecraft.getInstance();
        BlockStateModelSet current = client.getModelManager().getBlockStateModelSet();
        if (current != models || force != IrisAddonConfig.forceLab()) {
            reset();
            models = current;
            force = IrisAddonConfig.forceLab();
            resources = client.getResourceManager();
            for (Resource res : resources.getResourceStack(Identifier.withDefaultNamespace("optifine/texture.properties"))) {
                try (var in = res.open()) {
                    Properties props = new Properties();
                    props.load(in);
                    if (props.getProperty("format","").trim().startsWith("lab-pbr/1."))
                        packs.add(res.sourcePackId());
                } catch (Exception ex) {
                    McooLightIrisAddon.LOGGER.warn("Cannot read texture.properties for {}",res.sourcePackId());
                }
            }
            McooLightIrisAddon.LOGGER.info("[LabPBR] packs={} force={} budget=128 MiB",packs,force);
        }
        if (loading.isEmpty()) return;
        var it = loading.entrySet().iterator();
        while (it.hasNext()) {
            var item = it.next();
            if (!item.getValue().isDone()) continue;
            Maps m;
            try { m = item.getValue().join(); }
            catch (CompletionException ex) { m = new Maps(null,null,null); }
            it.remove();
            while (!cache.isEmpty() && bytes + m.bytes() > LIMIT)
                bytes -= cache.pollFirstEntry().getValue().bytes();
            cache.put(item.getKey(),m);
            bytes += m.bytes();
            revision++;
        }
    }

    static long key() {
        int flags = (IrisAddonConfig.reflection()?1:0) | (IrisAddonConfig.beamRefractionEnabled()?2:0)
                | (IrisAddonConfig.pbr()?4:0) | (IrisAddonConfig.normals()?8:0)
                | (IrisAddonConfig.roughness()?16:0) | (IrisAddonConfig.metalTint()?32:0)
                | (IrisAddonConfig.fresnel()?64:0) | (IrisAddonConfig.height()?128:0)
                | (IrisAddonConfig.fallback()?256:0);
        return ((revision*1024 + flags) << 32) ^ Float.floatToIntBits(IrisAddonConfig.normalStrength());
    }

    static String stats() {
        String line = "pbrSamples="+sampled+" normals="+normals+" metals="+metals+
                " dataHits="+hits+" waits="+misses+" cacheKiB="+(bytes>>10);
        hits = misses = sampled = normals = metals = 0;
        return line;
    }

    private record Source(Resource spec, Resource normal, Resource color) {}
    private static Resource readMap(Identifier id, String suffix) {
        Resource resource = resources.getResource(id.withPath("textures/"+id.getPath()+suffix+".png")).orElse(null);
        if (resource == null || suffix.isEmpty() || force || packs.contains(resource.sourcePackId())) return resource;
        return null;
    }
    private static Source source(Identifier id) {
        Resource spec = readMap(id,"_s");
        Resource normal = readMap(id,"_n");
        return new Source(spec,normal,spec == null ? null : readMap(id,""));
    }

    private record Image(int w,int h,int[] pixels, Image mip) {
        static Image load(Resource res, boolean specular) {
            if (res == null) return null;
            try (var in = res.open(); var img = NativeImage.read(in)) {
                int w = img.getWidth(), h = img.getHeight();
                if (w <= 0 || h <= 0 || (long)w*h > 16777216) return null;
                // Animated vertical strips use frame zero, matching the voxelizer.
                if (h > w && h % w == 0) h = w;
                int[] data = new int[w*h];
                for (int y=0;y<h;y++) for (int x=0;x<w;x++) data[y*w+x] = img.getPixel(x,y);
                while (Math.max(w,h) > 512) {
                    data = reduce(data,w,h,specular);
                    w = Math.max(1,w/2);
                    h = Math.max(1,h/2);
                }
                return pyramid(data,w,h,specular);
            } catch (Exception e) {
                McooLightIrisAddon.LOGGER.warn("Skipping invalid PBR image from {}",res.sourcePackId());
                return null;
            }
        }
        static Image pyramid(int[] data,int w,int h,boolean specular) {
            Image mip = Math.min(w,h) <= 16 ? null :
                    pyramid(reduce(data,w,h,specular),w/2,h/2,specular);
            return new Image(w,h,data,mip);
        }
        static int[] reduce(int[] data,int w,int h,boolean specular) {
            int width = Math.max(1,w/2), height = Math.max(1,h/2);
            int[] out = new int[width*height];
            for (int y=0;y<height;y++) for (int x=0;x<width;x++) {
                int i = 2*y*w + 2*x, j = i+(h>1?w:0), off = w>1?1:0;
                int a=data[i], b=data[i+off], c=data[j], d=data[j+off], v=0;
                for (int shift=0;shift<32;shift+=8) {
                    int channel = ((a>>>shift&255)+(b>>>shift&255)+(c>>>shift&255)+(d>>>shift&255)+2)/4;
                    if (specular && shift == 8 && ((a>>>8&255)>=230 || (b>>>8&255)>=230
                            || (c>>>8&255)>=230 || (d>>>8&255)>=230)) channel = a>>>8&255;
                    v |= channel << shift;
                }
                out[y*width+x] = v;
            }
            return out;
        }
        int bytes() { return pixels.length*4 + (mip == null ? 0 : mip.bytes()); }
        int at(double u,double v,double footprint) {
            Image m=this;
            while (m.mip != null && footprint*m.w >= 2) m=m.mip;
            return m.pixels[Math.clamp((int)(v*m.h),0,m.h-1)*m.w+Math.clamp((int)(u*m.w),0,m.w-1)];
        }
    }

    private record Maps(Image spec, Image normal, Image color) {
        int bytes() { return (spec==null?0:spec.bytes())+(normal==null?0:normal.bytes())+(color==null?0:color.bytes()); }
    }

    private static Maps get(Identifier id) {
        Maps maps = cache.get(id);
        if (maps != null) { hits++; return maps; }
        misses++;
        if (loading.size()<32 && !loading.containsKey(id)) {
            Source src = sources.get(id);
            loading.put(id,CompletableFuture.supplyAsync(() -> new Maps(Image.load(src.spec,true),
                    Image.load(src.normal,false),Image.load(src.color,false)),IO));
        }
        return null;
    }

    // Baked quads use atlas coordinates. Invert the two edge vectors once per model face.
    private record Face(Identifier id, Direction side, Vector3f origin, Vector3f du, Vector3f dv,
                        double u0,double v0,double u1,double v1,double u3,double v3,
                        Vector3f tangent,double handedness) {}
    private static List<Face> build(BlockState state) {
        List<Face> out = new ArrayList<>();
        try {
            List<BlockStateModelPart> parts = new ArrayList<>();
            models.get(state).collectParts(RandomSource.create(42L),parts);
            for (var part : parts) for (Direction side : SIDES) for (BakedQuad quad : part.getQuads(side)) {
                var sprite = quad.materialInfo().sprite();
                Identifier id = sprite.contents().name();
                Source src = sources.computeIfAbsent(id,LabMaterials::source);
                if (src.spec == null && src.normal == null) continue;
                double w = sprite.getU1()-sprite.getU0(), h=sprite.getV1()-sprite.getV0();
                if (w==0 || h==0) continue;
                long a=quad.packedUV(0), b=quad.packedUV(1), c=quad.packedUV(3);
                double u0=(UVPair.unpackU(a)-sprite.getU0())/w, v0=(UVPair.unpackV(a)-sprite.getV0())/h;
                double u1=(UVPair.unpackU(b)-UVPair.unpackU(a))/w, v1=(UVPair.unpackV(b)-UVPair.unpackV(a))/h;
                double u3=(UVPair.unpackU(c)-UVPair.unpackU(a))/w, v3=(UVPair.unpackV(c)-UVPair.unpackV(a))/h;
                double det=u1*v3-u3*v1;
                if (Math.abs(det)<1e-10) continue;
                var o=new Vector3f(quad.position(0));
                var e=new Vector3f(quad.position(1)).sub(o);
                var f=new Vector3f(quad.position(3)).sub(o);
                var cross=new Vector3f(e).cross(f);
                float area=cross.lengthSquared();
                if (area<1e-12f) continue;
                var du=new Vector3f(f).cross(cross).div(area);
                var dv=new Vector3f(cross).cross(e).div(area);
                var tangent=new Vector3f(e).mul((float)(v3/det)).fma((float)(-v1/det),f).normalize();
                Direction face=quad.direction();
                var n=new Vector3f(face.getStepX(),face.getStepY(),face.getStepZ());
                // Normal-map +Y points toward decreasing texture V.
                double sign=cross.dot(n)*det>0 ? -1 : 1;
                out.add(new Face(id,face,o,du,dv,u0,v0,u1,v1,u3,v3,tangent,sign));
            }
        } catch (RuntimeException ignored) {
            return List.of();
        }
        return out;
    }

    static boolean candidate(BlockState state) {
        return models != null && (force || !packs.isEmpty()) && !state.isAir()
                && !faces.computeIfAbsent(state,LabMaterials::build).isEmpty();
    }

    static PbrOptics.Sample sample(BlockState state, double x,double y,double z,
            double nx,double ny,double nz,double dx,double dy,double dz,
            double footprint,float fallback) {
        if (!candidate(state)) return null;
        Face best=null;
        double u=0,v=0,nearest=.068;
        for (Face f : faces.get(state)) {
            if (nx*f.side.getStepX()+ny*f.side.getStepY()+nz*f.side.getStepZ()<.999) continue;
            double px=x-f.origin.x,py=y-f.origin.y,pz=z-f.origin.z;
            double dist=Math.abs(px*nx+py*ny+pz*nz);
            if (dist>nearest) continue;
            double i=px*f.du.x+py*f.du.y+pz*f.du.z, j=px*f.dv.x+py*f.dv.y+pz*f.dv.z;
            if (i<-.001 || j<-.001 || i>1.001 || j>1.001) continue;
            best=f;
            nearest=dist;
            u=f.u0+i*f.u1+j*f.u3;
            v=f.v0+i*f.v1+j*f.v3;
        }
        if (best==null) return null;
        Maps m=get(best.id);
        if (m==null || (m.spec==null && (m.normal==null || fallback<=0 || !IrisAddonConfig.fallback()))) return null;
        int spec=m.spec!=null ? m.spec.at(u,v,footprint) : (255<<16)|((int)(fallback*229)<<8);
        int normal=m.normal!=null ? m.normal.at(u,v,footprint) : 0xff8080ff;
        int albedo=m.color!=null ? m.color.at(u,v,footprint) : 0xffffff;
        boolean useNormal=m.normal!=null && IrisAddonConfig.normals();
        var t=best.tangent;
        double ao=1;
        if (IrisAddonConfig.height() && m.normal!=null && (normal>>>24)>0) {
            // Short horizon test toward the incident light, bounded to the current sprite.
            double du=-(dx*t.x+dy*t.y+dz*t.z);
            double dv=best.handedness*(dx*(ny*t.z-nz*t.y)+dy*(nz*t.x-nx*t.z)+dz*(nx*t.y-ny*t.x));
            double rise=Math.max(0,-dx*nx-dy*ny-dz*nz);
            for (int i=1;i<=4;i++) {
                double step=(double)i/m.normal.w;
                int h=m.normal.at(u+du*step,v+dv*step,0)>>>24;
                if (h>(normal>>>24)+i*rise*24+2) { ao=.45; break; }
            }
        }
        if (BENCH) {
            sampled++;
            if (useNormal) normals++;
            if ((spec>>>8&255)>=230) metals++;
            if (logged.add(best.id)) McooLightIrisAddon.LOGGER.info(
                    "[LabPBR] {} uv={},{} smooth={} green={} normal={},{} albedo={}",best.id,u,v,
                    spec>>>16&255,spec>>>8&255,normal>>>16&255,normal>>>8&255,Integer.toHexString(albedo));
        }
        return PbrOptics.evaluate(spec,normal,albedo,useNormal?IrisAddonConfig.normalStrength():0,ao,
                dx,dy,dz,nx,ny,nz,t.x,t.y,t.z,best.handedness);
    }
}
