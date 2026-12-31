package dev.mcoo.irisaddon;

import dev.mcoo.irisaddon.graphics.ShaderSource;

import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.player.PlayerModel;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.MovingBlockRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.gizmos.DrawableGizmoPrimitives;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * v1.11.0 — True 3D articulated entity model light-space shadow map.
 *
 * <p>For each beam that has at least one entity inside its cone, the entity's real animated
 * model is extracted through MC 26.2's {@link EntityRenderDispatcher#extractEntity(Entity, float)}
 * and submitted with a lightweight CPU-only {@link SubmitNodeCollector} that captures every
 * transformed model / block / item / custom-geometry quad as world-space triangles. The
 * triangles are rasterized in ONE {@code glDrawArrays} call into a reusable 2×2-per-ray
 * {@code GL_R32F} + {@code GL_DEPTH_COMPONENT24} light-space shadow map viewed from the
 * searchlight apex. Each texel stores the exact axial distance from the apex to the nearest
 * entity model triangle along that ray, matching {@link GpuBeamOcclusionPass}'s UV disk
 * mapping exactly.</p>
 */
public final class EntityModelShadowPass {
    private static final Logger LOGGER = LoggerFactory.getLogger(McooLightIrisAddon.MOD_ID);

    /** Dedicated texture unit for the entity shadow map (unit 7 is the block micro palette). */
    public static final int TEXTURE_UNIT = 8;

    /** No entity intersects the beam cone; nothing was baked. */
    public static final int SHADOW_NONE = 0;
    /** Shadow map was rasterized; texture is valid for this beam. */
    public static final int SHADOW_TEXTURE = 1;
    /** Bake failed; caller may fall back to legacy AABB boxes. */
    public static final int SHADOW_FAILED = 2;

    private static final int MAX_ENTITY_FLOATS = 120_000;
    private static final int MAX_COMBINED_FLOATS = 360_000;
    private static boolean extractingShadow;

    public static boolean isExtractingShadow() {
        return extractingShadow;
    }
    private static final Direction[] DIRECTIONS_WITH_NULL = {
            Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH,
            Direction.WEST, Direction.EAST, null
    };

    private static final String VERTEX_SHADER = ShaderSource.load("beam/entity_shadow.vsh");

    private static final String FRAGMENT_SHADER = ShaderSource.load("beam/entity_shadow.fsh");

    private int program = -1;
    private int vao = -1;
    private int vbo = -1;
    private int framebuffer = -1;
    private int colorTexture = -1;
    private int depthRenderbuffer = -1;
    private int shadowSize;
    private boolean failed;
    private boolean loggedFailure;

    private int uniformApex = -1;
    private int uniformAxis = -1;
    private int uniformSide = -1;
    private int uniformSide2 = -1;
    private int uniformParallelRadius = -1;
    private int uniformTanHalf = -1;
    private int uniformAspectY = -1;
    private int uniformNear = -1;
    private int uniformFar = -1;

    private final FloatBuffer dataBuffer =
            BufferUtils.createFloatBuffer(MAX_COMBINED_FLOATS);
    private final float[] combined = new float[MAX_COMBINED_FLOATS];
    private int combinedSize;
    private final Map<Integer, float[]> capturedByEntity = new HashMap<>();
    private final BeamSceneDepth sceneDepth = new BeamSceneDepth();
    /**
     * v1.12.0: frame's extracted entity models exposed as world-space triangles for the
     * dynamic per-ray optical tracer. Triangles are packed {@code v0.xyz, v1.xyz, v2.xyz}
     * (9 floats per triangle) and each record carries an AABB broad-phase bound.
     */
    private final Map<Integer, EntityTriangles> entityTriangles = new HashMap<>();
    private float partialTick = 1.0F;

    /** Public read-only view of one frame entity's real animated 3D model triangles. */
    public record EntityTriangles(AABB worldBounds, float[] triangles, int rootEntityId, AABB[] groups) {
        private static final int GROUP_FLOATS = 24 * 9;

        public EntityTriangles(AABB worldBounds, float[] triangles, int rootEntityId) {
            this(worldBounds, triangles, rootEntityId, groupBounds(triangles));
        }

        // Adjacent triangles are usually from the same model part. Small meshes only
        // need their entity bound. Keep the original triangle order for nearest hits.
        private static AABB[] groupBounds(float[] vertices) {
            if (vertices.length < 4 * GROUP_FLOATS) return null;
            AABB[] groups = new AABB[(vertices.length + GROUP_FLOATS - 1) / GROUP_FLOATS];
            for (int g = 0; g < groups.length; g++) {
                int start = g * GROUP_FLOATS, end = Math.min(start + GROUP_FLOATS, vertices.length);
                float x0 = vertices[start], y0 = vertices[start + 1], z0 = vertices[start + 2];
                float x1 = x0, y1 = y0, z1 = z0;
                for (int i = start + 3; i + 2 < end; i += 3) {
                    x0 = Math.min(x0, vertices[i]); x1 = Math.max(x1, vertices[i]);
                    y0 = Math.min(y0, vertices[i+1]); y1 = Math.max(y1, vertices[i+1]);
                    z0 = Math.min(z0, vertices[i+2]); z1 = Math.max(z1, vertices[i+2]);
                }
                groups[g] = new AABB(x0, y0, z0, x1, y1, z1).inflate(0.001);
            }
            return groups;
        }
    }
    private double captureOriginX;
    private double captureOriginY;
    private double captureOriginZ;
    private boolean frameActive;
    private boolean sceneDepthAuthoritative;
    private long lastBakeNanos;

    /**
     * Start a new frame: clear per-frame entity triangle cache and latch the partial tick and
     * the local origin used to keep captured vertex coordinates small.
     */
    public void beginFrame(Minecraft minecraft, ClientLevel level, float currentPartialTick) {
        capturedByEntity.clear();
        entityTriangles.clear();
        sceneDepthAuthoritative = false;
        partialTick = currentPartialTick;
        double ox = 0.0;
        double oy = 0.0;
        double oz = 0.0;
        try {
            if (minecraft != null && minecraft.gameRenderer != null) {
                Camera camera = minecraft.gameRenderer.mainCamera();
                if (camera != null && camera.isInitialized()) {
                    Vec3 pos = camera.position();
                    ox = Math.floor(pos.x);
                    oy = Math.floor(pos.y);
                    oz = Math.floor(pos.z);
                } else if (minecraft.player != null) {
                    ox = Math.floor(minecraft.player.getX());
                    oy = Math.floor(minecraft.player.getY());
                    oz = Math.floor(minecraft.player.getZ());
                }
            }
        } catch (Throwable ignored) {
            // Keep origin at 0; still correct, just slightly lower float precision far out.
        }
        captureOriginX = ox;
        captureOriginY = oy;
        captureOriginZ = oz;
        frameActive = true;
    }

    boolean hasAuthoritativeSceneDepth() {
        return sceneDepthAuthoritative;
    }

    int mergeSceneDepth(ClientLevel level, Camera camera, Vec3 eye, Matrix4f viewProjection,
                        int opaque, int width, int height, boolean reverse) {
        sceneDepthAuthoritative = false;
        if (level == null) return opaque;
        Matrix4f transform = new Matrix4f(viewProjection).translate((float) (captureOriginX - eye.x),
                (float) (captureOriginY - eye.y), (float) (captureOriginZ - eye.z));
        var frustum = new org.joml.FrustumIntersection(transform);
        dataBuffer.clear();
        Entity observer = camera.entity();
        // Iris already rasterized the vehicle's cutout materials, including the
        // alpha-tested windshield. Replaying its untextured triangles here would
        // close the windows. Keep the opaque depth and light-space shadows intact.
        Entity cockpit = null;
        if (observer != null && !camera.isDetached() && observer.isPassenger()) {
            Entity vehicle = observer.getRootVehicle();
            if (RenderExtensions.useMaterialDepth(vehicle)) cockpit = vehicle;
        }
        if (observer != null && camera.isDetached() && !observer.isInvisible()) appendVisible(observer);
        for (Entity entity : level.getEntities(observer, new AABB(eye, eye).inflate(96), e ->
                (e instanceof net.minecraft.world.entity.LivingEntity || e.isVehicle()
                        || e instanceof net.minecraft.world.entity.vehicle.VehicleEntity)
                        && !e.isInvisible() && e.shouldRender(eye.x, eye.y, eye.z))) {
            if (entity == cockpit) continue;
            AABB b = entity.getBoundingBox().inflate(0.75);
            if (frustum.testAab((float) (b.minX-captureOriginX), (float) (b.minY-captureOriginY),
                    (float) (b.minZ-captureOriginZ), (float) (b.maxX-captureOriginX),
                    (float) (b.maxY-captureOriginY), (float) (b.maxZ-captureOriginZ))) appendVisible(entity);
        }
        dataBuffer.flip();
        if (!dataBuffer.hasRemaining()) {
            sceneDepthAuthoritative = true;
            return opaque;
        }
        if (!ensureInitialized()) return opaque;
        int merged = sceneDepth.merge(opaque, width, height, reverse, transform, vao, vbo, dataBuffer);
        sceneDepthAuthoritative = (merged != opaque);
        return merged;
    }

    private void appendVisible(Entity entity) {
        if (dataBuffer.remaining() < 18) return;
        float[] model = captureModel(entity);
        if (model == null) return; // A fallback box must never mask the gaps between limbs.
        capturedByEntity.put(entity.getId(), model);
        if (model.length <= dataBuffer.remaining()) dataBuffer.put(model);
    }

    /**
     * Bake the light-space entity shadow map for one beam. Returns
     * {@link #SHADOW_NONE} when no entity intersects the cone (zero GPU work),
     * {@link #SHADOW_TEXTURE} when {@link #textureId()} is ready, or
     * {@link #SHADOW_FAILED} so the caller can fall back to AABB boxes.
     */
    private boolean touchedGpu;

    boolean touchedGpu() { return touchedGpu; }

    public int bakeForBeam(VolumetricBeam beam, ClientLevel level) {
        touchedGpu = false;
        if (beam == null || level == null || !IrisAddonConfig.beamEntityOcclusionEnabled()) {
            return SHADOW_NONE;
        }
        if (!frameActive) {
            // Defensive: normally VolumetricBeamRenderer calls beginFrame() once per frame.
            touchedGpu = true;
            beginFrame(Minecraft.getInstance(), level, BeamEntityOccluder.currentPartialTick());
        }
        List<Entity> entities;
        try {
            entities = BeamEntityOccluder.collectEntities(level, beam);
        } catch (Throwable throwable) {
            return SHADOW_FAILED;
        }
        if (entities.isEmpty()) {
            return SHADOW_NONE;
        }
        touchedGpu = true;
        try {
            long started = System.nanoTime();
            if (!ensureInitialized()) {
                return SHADOW_FAILED;
            }
            combinedSize = 0;
            for (Entity entity : entities) {
                if (entity == null) {
                    continue;
                }
                int id = entity.getId();
                float[] triangles = capturedByEntity.get(id);
                if (triangles == null) {
                    triangles = captureEntity(entity);
                    capturedByEntity.put(id, triangles);
                }
                if (triangles == null || triangles.length < 18) {
                    continue;
                }
                int remaining = MAX_COMBINED_FLOATS - combinedSize;
                if (remaining <= 0) {
                    break;
                }
                int take = Math.min(triangles.length, remaining);
                take -= take % 18;
                if (take <= 0) {
                    break;
                }
                System.arraycopy(triangles, 0, combined, combinedSize, take);
                combinedSize += take;
            }
            if (combinedSize < 18) {
                return SHADOW_NONE;
            }
            dataBuffer.clear();
            dataBuffer.put(combined, 0, combinedSize);
            dataBuffer.flip();
            renderShadowMap(beam, dataBuffer, combinedSize / 3);
            lastBakeNanos = System.nanoTime() - started;
            return SHADOW_TEXTURE;
        } catch (Throwable throwable) {
            if (!loggedFailure) {
                loggedFailure = true;
                LOGGER.warn("实体模型光空间阴影图烘焙失败，本帧退回 AABB 实体遮挡", throwable);
            }
            return SHADOW_FAILED;
        }
    }

    /**
     * v1.12.0: capture the real animated model triangles of every beam-occluding entity
     * inside {@code bounds} (and not excluded by {@code ignoreRootEntityId}) for CPU ray
     * intersection. Already-extracted triangles are reused; still zero GL work.
     */
    public void captureEntities(ClientLevel level, List<Entity> entities) {
        if (!frameActive) beginFrame(Minecraft.getInstance(), level, BeamEntityOccluder.currentPartialTick());
        if (entities == null || entities.isEmpty()) {
            return;
        }
        for (Entity entity : entities) {
            if (entity == null) {
                continue;
            }
            int id = entity.getId();
            if (entityTriangles.containsKey(id)) {
                continue;
            }
            float[] local = capturedByEntity.get(id);
            if (local == null) {
                local = captureEntity(entity);
                capturedByEntity.put(id, local);
            }
            if (local == null || local.length < 18) {
                continue;
            }
            float[] world = new float[local.length];
            float ox = (float) captureOriginX;
            float oy = (float) captureOriginY;
            float oz = (float) captureOriginZ;
            float minX = Float.POSITIVE_INFINITY;
            float minY = Float.POSITIVE_INFINITY;
            float minZ = Float.POSITIVE_INFINITY;
            float maxX = Float.NEGATIVE_INFINITY;
            float maxY = Float.NEGATIVE_INFINITY;
            float maxZ = Float.NEGATIVE_INFINITY;
            for (int i = 0; i + 2 < local.length; i += 3) {
                float x = local[i] + ox;
                float y = local[i + 1] + oy;
                float z = local[i + 2] + oz;
                world[i] = x;
                world[i + 1] = y;
                world[i + 2] = z;
                if (x < minX) minX = x;
                if (y < minY) minY = y;
                if (z < minZ) minZ = z;
                if (x > maxX) maxX = x;
                if (y > maxY) maxY = y;
                if (z > maxZ) maxZ = z;
            }
            if (!(minX <= maxX) || !(minY <= maxY) || !(minZ <= maxZ)) {
                continue;
            }
            Entity root = entity.getRootVehicle();
            int rootId = (root != null ? root : entity).getId();
            AABB box = new AABB(minX - 0.02, minY - 0.02, minZ - 0.02,
                    maxX + 0.02, maxY + 0.02, maxZ + 0.02);
            entityTriangles.put(id, new EntityTriangles(box, world, rootId));
        }
    }

    /** Read-only access to this frame's captured world-space entity model triangles. */
    public Collection<EntityTriangles> frameEntityTriangles() {
        return Collections.unmodifiableCollection(entityTriangles.values());
    }

    /**
     * v1.12.0: fast ray vs all captured entity model triangles. Broad-phase ray-AABB slab
     * test per entity, then narrow-phase Möller–Trumbore against the real animated 3D model.
     *
     * @return exact hit distance along the unit ray, or {@link Double#POSITIVE_INFINITY}
     */
    public double intersectEntities(double ox, double oy, double oz,
                                    double dx, double dy, double dz,
                                    double maxDist, int ignoreRootEntityId) {
        return intersectEntities(ox, oy, oz, dx, dy, dz, maxDist, ignoreRootEntityId, null);
    }

    /** Same as {@link #intersectEntities(double, double, double, double, double, double, double, int)}
     * but also writes the hit triangle normal (oriented against the incoming ray) if {@code outNormal != null}. */
    public double intersectEntities(double ox, double oy, double oz,
                                    double dx, double dy, double dz,
                                    double maxDist, int ignoreRootEntityId,
                                    Vector3f outNormal) {
        return intersectSnapshot(entityTriangles.values(), ox, oy, oz, dx, dy, dz, maxDist, ignoreRootEntityId, outNormal);
    }

    // A multi-tick disk retains its own pose, even when another lamp starts capture.
    static double intersectSnapshot(Collection<EntityTriangles> triangles, double ox, double oy, double oz,
                                    double dx, double dy, double dz, double maxDist,
                                    int ignoreRootEntityId, Vector3f outNormal) {
        if (outNormal != null) {
            outNormal.set(0.0f, 0.0f, 0.0f);
        }
        if (triangles.isEmpty() || !(maxDist > 0.0)
                || !Double.isFinite(ox) || !Double.isFinite(oy) || !Double.isFinite(oz)
                || !Double.isFinite(dx) || !Double.isFinite(dy) || !Double.isFinite(dz)) {
            return Double.POSITIVE_INFINITY;
        }
        double best = maxDist;
        boolean found = false;
        double bestNx = 0.0;
        double bestNy = 0.0;
        double bestNz = 0.0;
        for (EntityTriangles entity : triangles) {
            if (ignoreRootEntityId >= 0 && entity.rootEntityId() == ignoreRootEntityId) {
                continue;
            }
            if (!rayHitsAabb(entity.worldBounds(), ox, oy, oz, dx, dy, dz, best)) {
                continue;
            }
            float[] tri = entity.triangles();
            AABB[] groups = entity.groups();
            for (int i = 0; i + 8 < tri.length; i += 9) {
                if (groups != null && i % EntityTriangles.GROUP_FLOATS == 0
                        && !rayHitsAabb(groups[i / EntityTriangles.GROUP_FLOATS], ox, oy, oz, dx, dy, dz, best)) {
                    i += EntityTriangles.GROUP_FLOATS - 9;
                    continue;
                }
                double v0x = tri[i];
                double v0y = tri[i + 1];
                double v0z = tri[i + 2];
                double e1x = tri[i + 3] - v0x;
                double e1y = tri[i + 4] - v0y;
                double e1z = tri[i + 5] - v0z;
                double e2x = tri[i + 6] - v0x;
                double e2y = tri[i + 7] - v0y;
                double e2z = tri[i + 8] - v0z;
                double px = dy * e2z - dz * e2y;
                double py = dz * e2x - dx * e2z;
                double pz = dx * e2y - dy * e2x;
                double det = e1x * px + e1y * py + e1z * pz;
                if (Math.abs(det) < 1.0e-9) {
                    continue;
                }
                double invDet = 1.0 / det;
                double tx = ox - v0x;
                double ty = oy - v0y;
                double tz = oz - v0z;
                double u = (tx * px + ty * py + tz * pz) * invDet;
                if (u < -1.0e-6 || u > 1.0 + 1.0e-6) {
                    continue;
                }
                double qx = ty * e1z - tz * e1y;
                double qy = tz * e1x - tx * e1z;
                double qz = tx * e1y - ty * e1x;
                double v = (dx * qx + dy * qy + dz * qz) * invDet;
                if (v < -1.0e-6 || u + v > 1.0 + 1.0e-6) {
                    continue;
                }
                double t = (e2x * qx + e2y * qy + e2z * qz) * invDet;
                if (t > 1.0e-5 && t < best) {
                    best = t;
                    found = true;
                    if (outNormal == null) continue;
                    double nx = e1y * e2z - e1z * e2y;
                    double ny = e1z * e2x - e1x * e2z;
                    double nz = e1x * e2y - e1y * e2x;
                    double len = Math.sqrt(nx * nx + ny * ny + nz * nz);
                    if (len > 1.0e-12) {
                        nx /= len;
                        ny /= len;
                        nz /= len;
                        if (nx * dx + ny * dy + nz * dz > 0.0) {
                            nx = -nx;
                            ny = -ny;
                            nz = -nz;
                        }
                        bestNx = nx;
                        bestNy = ny;
                        bestNz = nz;
                    }
                }
            }
        }
        if (!found) {
            return Double.POSITIVE_INFINITY;
        }
        if (outNormal != null) {
            outNormal.set((float) bestNx, (float) bestNy, (float) bestNz);
        }
        return best;
    }

    static boolean rayHitsAabb(AABB box, double ox, double oy, double oz,
                                       double dx, double dy, double dz, double maxDist) {
        double tMin = 0.0;
        double tMax = maxDist;
        if (Math.abs(dx) < 1.0e-12) {
            if (ox < box.minX || ox > box.maxX) return false;
        } else {
            double inv = 1.0 / dx;
            double t1 = (box.minX - ox) * inv;
            double t2 = (box.maxX - ox) * inv;
            if (t1 > t2) { double tmp = t1; t1 = t2; t2 = tmp; }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return false;
        }
        if (Math.abs(dy) < 1.0e-12) {
            if (oy < box.minY || oy > box.maxY) return false;
        } else {
            double inv = 1.0 / dy;
            double t1 = (box.minY - oy) * inv;
            double t2 = (box.maxY - oy) * inv;
            if (t1 > t2) { double tmp = t1; t1 = t2; t2 = tmp; }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return false;
        }
        if (Math.abs(dz) < 1.0e-12) {
            if (oz < box.minZ || oz > box.maxZ) return false;
        } else {
            double inv = 1.0 / dz;
            double t1 = (box.minZ - oz) * inv;
            double t2 = (box.maxZ - oz) * inv;
            if (t1 > t2) { double tmp = t1; t1 = t2; t2 = tmp; }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return false;
        }
        return tMax >= Math.max(tMin, 0.0);
    }

    public int textureId() {
        return colorTexture;
    }

    public int textureUnit() {
        return TEXTURE_UNIT;
    }

    public long lastBakeNanos() {
        return lastBakeNanos;
    }

    // ------------------------------------------------------------------
    // Entity -> world-space triangles
    // ------------------------------------------------------------------

    private float[] captureEntity(Entity entity) {
        float[] model = captureModel(entity);
        return model != null ? model : captureAabbFallback(entity);
    }

    private float[] captureModel(Entity entity) {
        float[] result = null;
        try {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft != null && minecraft.getEntityRenderDispatcher() != null) {
                EntityRenderDispatcher dispatcher = minecraft.getEntityRenderDispatcher();
                EntityRenderState state = dispatcher.extractEntity(entity, partialTick);
                if (state != null) {
                    CameraRenderState cameraState = new CameraRenderState();
                    cameraState.orientation = new Quaternionf();
                    cameraState.pos = Vec3.ZERO;
                    cameraState.initialized = true;
                    cameraState.projectionMatrix = new Matrix4f();
                    cameraState.viewRotationMatrix = new Matrix4f();
                    CapturedGeometry geometry = new CapturedGeometry();
                    ShadowSubmitCollector collector = new ShadowSubmitCollector(geometry);
                    PoseStack poseStack = new PoseStack();
                    extractingShadow = true;
                    try {
                        dispatcher.submit(state, cameraState,
                                state.x - captureOriginX,
                                state.y - captureOriginY,
                                state.z - captureOriginZ,
                                poseStack, collector);
                    } finally {
                        extractingShadow = false;
                    }
                    collector.resetQuad();
                    if (geometry.size >= 18) {
                        result = geometry.toArray();
                    }
                }
            }
        } catch (Throwable ignored) {
            result = null;
        }
        return result;
    }

    private float[] captureAabbFallback(Entity entity) {
        try {
            AABB box = BeamEntityOccluder.interpolatedBox(entity, partialTick);
            if (box == null) {
                return new float[0];
            }
            box = box.inflate(BeamEntityOccluder.INFLATE);
            float x0 = (float) (box.minX - captureOriginX);
            float y0 = (float) (box.minY - captureOriginY);
            float z0 = (float) (box.minZ - captureOriginZ);
            float x1 = (float) (box.maxX - captureOriginX);
            float y1 = (float) (box.maxY - captureOriginY);
            float z1 = (float) (box.maxZ - captureOriginZ);
            float[][] faces = {
                    {x0, y0, z0, x1, y0, z0, x1, y1, z0, x1, y1, z0, x0, y1, z0, x0, y0, z0},
                    {x1, y0, z1, x0, y0, z1, x0, y1, z1, x0, y1, z1, x1, y1, z1, x1, y0, z1},
                    {x0, y0, z1, x1, y0, z1, x1, y0, z0, x1, y0, z0, x0, y0, z0, x0, y0, z1},
                    {x0, y1, z0, x1, y1, z0, x1, y1, z1, x1, y1, z1, x0, y1, z1, x0, y1, z0},
                    {x1, y0, z0, x1, y0, z1, x1, y1, z1, x1, y1, z1, x1, y1, z0, x1, y0, z0},
                    {x0, y0, z1, x0, y0, z0, x0, y1, z0, x0, y1, z0, x0, y1, z1, x0, y0, z1},
            };
            float[] out = new float[faces.length * 18];
            int o = 0;
            for (float[] face : faces) {
                System.arraycopy(face, 0, out, o, 18);
                o += 18;
            }
            return out;
        } catch (Throwable ignored) {
            return new float[0];
        }
    }

    private static final class CapturedGeometry {
        private float[] data = new float[4096];
        private int size;
        private final int cap = MAX_ENTITY_FLOATS - MAX_ENTITY_FLOATS % 18;

        void addVertex(float x, float y, float z) {
            if (size + 3 > cap) {
                return;
            }
            if (size + 3 > data.length) {
                int next = Math.min(cap, Math.max(data.length * 2, size + 3));
                data = Arrays.copyOf(data, next);
            }
            data[size++] = x;
            data[size++] = y;
            data[size++] = z;
        }

        float[] toArray() {
            return Arrays.copyOf(data, size);
        }
    }

    /**
     * Pure-CPU SubmitNodeCollector: captures every submitted model / block / item / custom
     * geometry quad's transformed world-space triangles. No GL calls, no state mutation.
     */
    private static final class ShadowSubmitCollector implements SubmitNodeCollector {
        private final CapturedGeometry geometry;
        private final CaptureConsumer consumer;
        private final Vector3f scratch = new Vector3f();

        private ShadowSubmitCollector(CapturedGeometry geometry) {
            this.geometry = geometry;
            this.consumer = new CaptureConsumer(geometry);
        }

        void resetQuad() {
            consumer.quadVerts = 0;
        }

        private void emitQuad(Matrix4f matrix, BakedQuad quad) {
            if (quad == null) {
                return;
            }
            resetQuad();
            for (int i = 0; i < 4; i++) {
                var pos = quad.position(i);
                matrix.transformPosition(pos.x(), pos.y(), pos.z(), scratch);
                consumer.addVertex(scratch.x, scratch.y, scratch.z);
            }
            resetQuad();
        }

        @Override
        public OrderedSubmitNodeCollector order(int order) {
            return this;
        }

        @Override
        public void submitShadow(PoseStack poseStack, float shadowRadius,
                                 List<EntityRenderState.ShadowPiece> shadowPieces) {
            // Ground blob shadows are not part of the entity model itself.
        }

        @Override
        public void submitNameTag(PoseStack poseStack, Vec3 pos, int lightCoords,
                                  Component name, boolean discrete, int backgroundColor,
                                  CameraRenderState cameraRenderState) {
            // Text is not geometry.
        }

        @Override
        public void submitText(PoseStack poseStack, float x, float y,
                               FormattedCharSequence text, boolean dropShadow,
                               Font.DisplayMode displayMode, int backgroundColor, int lightCoords,
                               int color, int outlineColor) {
            // Text is not geometry.
        }

        @Override
        public void submitFlame(PoseStack poseStack, EntityRenderState state, Quaternionf rotation) {
            // Fire overlay must not thicken the silhouette shadow.
        }

        @Override
        public void submitLeash(PoseStack poseStack, EntityRenderState.LeashState leashState) {
            // Leash rope is not part of the body shadow.
        }

        @Override
        @SuppressWarnings("unchecked")
        public <S> void submitModel(Model<? super S> model, S state, PoseStack poseStack,
                                    RenderType renderType, int lightCoords, int overlayCoords,
                                    int color, TextureAtlasSprite sprite, int outlineColor,
                                    ModelFeatureRenderer.CrumblingOverlay crumblingOverlay) {
            if (model == null) {
                return;
            }
            try {
                resetQuad();
                ((Model<S>) model).setupAnim(state);
                // Only the avatar body uses these UVs. Armour, capes, held items and
                // other models submitted with the same state have their own textures.
                if (model instanceof PlayerModel && state instanceof AvatarRenderState avatar)
                    consumer.skin = SkinShadowMask.forAvatar(avatar);
                model.renderToBuffer(poseStack, consumer, lightCoords, overlayCoords, color);
            } catch (Throwable ignored) {
                // Other submitted layers can still be captured.
            } finally {
                consumer.skin = null;
                resetQuad();
            }
        }

        @Override
        public void submitMovingBlock(PoseStack poseStack, MovingBlockRenderState state,
                                      int lightCoords) {
            // Moving blocks are not entities.
        }

        @Override
        public void submitBlockModel(PoseStack poseStack, RenderType renderType,
                                     List<BlockStateModelPart> parts, int[] tintLayers,
                                     int lightCoords, int overlayCoords, int outlineColor) {
            if (parts == null) {
                return;
            }
            Matrix4f matrix = poseStack.last().pose();
            for (BlockStateModelPart part : parts) {
                if (part == null) {
                    continue;
                }
                for (Direction direction : DIRECTIONS_WITH_NULL) {
                    List<BakedQuad> quads = part.getQuads(direction);
                    if (quads == null) {
                        continue;
                    }
                    for (BakedQuad quad : quads) {
                        emitQuad(matrix, quad);
                    }
                }
            }
        }

        @Override
        public void submitBreakingBlockModel(PoseStack poseStack,
                                             List<BlockStateModelPart> parts, int progress) {
            if (parts == null) {
                return;
            }
            Matrix4f matrix = poseStack.last().pose();
            for (BlockStateModelPart part : parts) {
                if (part == null) {
                    continue;
                }
                for (Direction direction : DIRECTIONS_WITH_NULL) {
                    List<BakedQuad> quads = part.getQuads(direction);
                    if (quads == null) {
                        continue;
                    }
                    for (BakedQuad quad : quads) {
                        emitQuad(matrix, quad);
                    }
                }
            }
        }

        @Override
        public void submitShapeOutline(PoseStack poseStack, VoxelShape shape,
                                       RenderType renderType, int color, float lineWidth,
                                       boolean bl) {
            // Debug outlines never cast shadows.
        }

        @Override
        public void submitItem(PoseStack poseStack, ItemDisplayContext context, int lightCoords,
                               int overlayCoords, int color, int[] tintLayers,
                               List<BakedQuad> quads, ItemStackRenderState.FoilType foilType) {
            if (quads == null) {
                return;
            }
            Matrix4f matrix = poseStack.last().pose();
            for (BakedQuad quad : quads) {
                float[] vertices = ItemShadowCutout.vertices(quad);
                if (vertices == null) {
                    emitQuad(matrix, quad);
                } else {
                    resetQuad();
                    for (int i = 0; i < vertices.length; i += 3) {
                        matrix.transformPosition(vertices[i], vertices[i+1], vertices[i+2], scratch);
                        consumer.addVertex(scratch.x, scratch.y, scratch.z);
                    }
                }
            }
        }

        private static boolean isTranslucentCustomLayer(RenderType renderType) {
            if (renderType == null) {
                return false;
            }
            if (renderType.sortOnUpload()) {
                return true;
            }
            String desc = renderType.toString();
            if (desc == null || desc.isEmpty()) {
                return false;
            }
            String lower = desc.toLowerCase(java.util.Locale.ROOT);
            return lower.contains("translucent")
                    || lower.contains("glow")
                    || lower.contains("beacon")
                    || lower.contains("eyes")
                    || lower.contains("lightning");
        }

        @Override
        public void submitCustomGeometry(PoseStack poseStack, RenderType renderType,
                                         SubmitNodeCollector.CustomGeometryRenderer renderer) {
            if (renderer == null || isTranslucentCustomLayer(renderType)) {
                return;
            }
            try {
                resetQuad();
                renderer.render(poseStack.last(), consumer);
                resetQuad();
            } catch (Throwable ignored) {
                resetQuad();
            }
        }

        @Override
        public void submitQuadParticleGroup(QuadParticleRenderState group) {
            // Particles are not part of the entity shadow silhouette.
        }

        @Override
        public void submitGizmoPrimitives(DrawableGizmoPrimitives.Group group,
                                          CameraRenderState cameraRenderState, boolean bl) {
            // Debug gizmos never cast shadows.
        }
    }

    /** Minimal VertexConsumer that records each 4-vertex quad as 2 world-space triangles. */
    private static final class CaptureConsumer implements VertexConsumer, SkinShadowMask.VertexSink {
        private final CapturedGeometry geometry;
        private final float[] quad = new float[12];
        private final float[] uv = new float[8];
        private final float[] clipped = new float[12];
        private SkinShadowMask skin;
        private int clippedSize;
        private int quadVerts;

        private CaptureConsumer(CapturedGeometry geometry) {
            this.geometry = geometry;
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            if (quadVerts < 4) {
                int o = quadVerts * 3;
                quad[o] = x;
                quad[o + 1] = y;
                quad[o + 2] = z;
                quadVerts++;
                if (quadVerts == 4 && skin == null) {
                    emitQuadTriangles(quad);
                    quadVerts = 0;
                }
            }
            return this;
        }

        private void emitQuadTriangles(float[] p) {
            geometry.addVertex(p[0], p[1], p[2]);
            geometry.addVertex(p[3], p[4], p[5]);
            geometry.addVertex(p[6], p[7], p[8]);
            geometry.addVertex(p[0], p[1], p[2]);
            geometry.addVertex(p[6], p[7], p[8]);
            geometry.addVertex(p[9], p[10], p[11]);
        }

        @Override
        public void vertex(float x, float y, float z) {
            clipped[clippedSize++] = x;
            clipped[clippedSize++] = y;
            clipped[clippedSize++] = z;
            if (clippedSize == 12) {
                emitQuadTriangles(clipped);
                clippedSize = 0;
            }
        }

        @Override
        public VertexConsumer setColor(int red, int green, int blue, int alpha) {
            return this;
        }

        @Override
        public VertexConsumer setColor(int color) {
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            // VertexConsumer supplies UV after position, including for the fourth vertex.
            if (skin != null && quadVerts > 0) {
                int offset = (quadVerts - 1) * 2;
                uv[offset] = u;
                uv[offset + 1] = v;
                if (quadVerts == 4) {
                    skin.clip(quad, uv, this);
                    quadVerts = 0;
                }
            }
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            return this;
        }

        @Override
        public VertexConsumer setLineWidth(float width) {
            return this;
        }
    }

    // ------------------------------------------------------------------
    // Light-space depth/axial shadow map rasterization
    // ------------------------------------------------------------------

    private void createResources() {
        int vertexShader = GlShaders.compile(GL20.GL_VERTEX_SHADER,
                "mcoo_entity_shadow.vsh", VERTEX_SHADER);
        int fragmentShader = GlShaders.compile(GL20.GL_FRAGMENT_SHADER,
                "mcoo_entity_shadow.fsh", FRAGMENT_SHADER);
        program = GlShaders.link("mcoo_entity_shadow", vertexShader, fragmentShader);
        uniformApex = GlStateManager._glGetUniformLocation(program, "uApex");
        uniformAxis = GlStateManager._glGetUniformLocation(program, "uAxis");
        uniformSide = GlStateManager._glGetUniformLocation(program, "uSide");
        uniformSide2 = GlStateManager._glGetUniformLocation(program, "uSide2");
        uniformParallelRadius = GlStateManager._glGetUniformLocation(program, "uParallelRadius");
        uniformTanHalf = GlStateManager._glGetUniformLocation(program, "uTanHalf");
        uniformAspectY = GlStateManager._glGetUniformLocation(program, "uAspectY");
        uniformNear = GlStateManager._glGetUniformLocation(program, "uNear");
        uniformFar = GlStateManager._glGetUniformLocation(program, "uFar");
        if (program <= 0 || uniformApex < 0 || uniformAxis < 0 || uniformSide < 0
                || uniformSide2 < 0 || uniformParallelRadius < 0 || uniformTanHalf < 0 || uniformAspectY < 0
                || uniformNear < 0 || uniformFar < 0) {
            throw new IllegalStateException("entity shadow program/uniforms missing");
        }
        vao = GlStateManager._glGenVertexArrays();
        vbo = GlStateManager._glGenBuffers();
        if (vao <= 0 || vbo <= 0) {
            throw new IllegalStateException("entity shadow VAO/VBO creation failed");
        }
        GlStateManager._glBindVertexArray(vao);
        GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, MAX_COMBINED_FLOATS * Float.BYTES,
                GL15.GL_STREAM_DRAW);
        GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false, 3 * Float.BYTES, 0L);
        GlStateManager._enableVertexAttribArray(0);
        GlStateManager._glBindVertexArray(0);
        GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);

        colorTexture = GlStateManager._genTexture();
        if (colorTexture <= 0) {
            throw new IllegalStateException("entity shadow glGenTextures returned 0");
        }
        GlStateManager._activeTexture(GL13.GL_TEXTURE0 + TEXTURE_UNIT);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(colorTexture);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        depthRenderbuffer = GL30.glGenRenderbuffers();
        if (depthRenderbuffer <= 0) {
            throw new IllegalStateException("entity shadow glGenRenderbuffers returned 0");
        }
        framebuffer = GlStateManager.glGenFramebuffers();
        if (framebuffer <= 0) {
            throw new IllegalStateException("entity shadow glGenFramebuffers returned 0");
        }
    }

    private boolean ensureInitialized() {
        if (failed) return false;
        // Each occlusion texel consumes its own 2x2 footprint in occlusion.fsh.
        int requested = 2 * GpuBeamOcclusionPass.mapSize(IrisAddonConfig.beamGridSize());
        if (shadowSize == requested) return true;

        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            if (program <= 0) createResources();
            GlStateManager._activeTexture(GL13.GL_TEXTURE0 + TEXTURE_UNIT);
            GlStateManager._bindTexture(colorTexture);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
            GL12.glPixelStorei(GL12.GL_UNPACK_IMAGE_HEIGHT, 0);
            GL12.glPixelStorei(GL12.GL_UNPACK_SKIP_IMAGES, 0);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_R32F, requested, requested,
                    0, GL11.GL_RED, GL11.GL_FLOAT, (FloatBuffer) null);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);

            GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, depthRenderbuffer);
            GL30.glRenderbufferStorage(GL30.GL_RENDERBUFFER, org.lwjgl.opengl.GL14.GL_DEPTH_COMPONENT24,
                    requested, requested);
            GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, 0);

            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, framebuffer);
            GlStateManager._glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                    GL11.GL_TEXTURE_2D, colorTexture, 0);
            GL30.glFramebufferRenderbuffer(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT,
                    GL30.GL_RENDERBUFFER, depthRenderbuffer);
            GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
            int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
            if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("entity shadow FBO incomplete: 0x"
                        + Integer.toHexString(status));
            }
            LOGGER.info("实体模型光空间阴影图 Pass 就绪：{}×{} GL_R32F + GL_DEPTH_COMPONENT24"
                            + "（轴向距离，单次 draw call）", requested, requested);
            shadowSize = requested;
            return true;
        } catch (Throwable throwable) {
            if (!loggedFailure) {
                loggedFailure = true;
                LOGGER.warn("实体模型光空间阴影图初始化失败，退回 AABB 实体遮挡", throwable);
            }
            destroy();
            failed = true;
            return false;
        } finally {
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        }
    }

    private void renderShadowMap(VolumetricBeam beam, FloatBuffer buffer, int vertexCount) {
        Vector3f axis = new Vector3f(beam.axis()).normalize();
        Vector3f[] basis = beam.basis();
        Vector3f side = basis[0];
        Vector3f side2 = basis[1];
        float aspectY = Math.max(0.25F, beam.aspectY());
        float tanHalf = beam.tanHalf();
        float coneLen = Math.max(0.2F, beam.coneLength());
        float apexX = (float) (beam.originX() + axis.x * beam.startOffset() - captureOriginX);
        float apexY = (float) (beam.originY() + axis.y * beam.startOffset() - captureOriginY);
        float apexZ = (float) (beam.originZ() + axis.z * beam.startOffset() - captureOriginZ);
        float near = 0.05F;
        float far = Math.max(near + 0.1F, coneLen);

        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        int previousProgram = GlStateManager._getInteger(GL20.GL_CURRENT_PROGRAM);
        int previousVao = GlStateManager._getInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int previousDepthFunc = GlStateManager._getInteger(GL11.GL_DEPTH_FUNC);
        int[] viewport = new int[4];
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        try {
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, framebuffer);
            GlStateManager._viewport(0, 0, shadowSize, shadowSize);
            GlStateManager._disableScissorTest();
            GlStateManager._disableBlend(0);
            GlStateManager._enableDepthTest();
            GL11.glDepthFunc(GL11.GL_LESS);
            GlStateManager._depthMask(true);
            GlStateManager._disableCull();
            GlStateManager._colorMask(0, 0xF);
            GL11.glClearColor(0.0F, 0.0F, 0.0F, 0.0F);
            GL11.glClearDepth(1.0D);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);

            GlStateManager._glUseProgram(program);
            GL20.glUniform3f(uniformApex, apexX, apexY, apexZ);
            GL20.glUniform3f(uniformAxis, axis.x, axis.y, axis.z);
            GL20.glUniform3f(uniformSide, side.x, side.y, side.z);
            GL20.glUniform3f(uniformSide2, side2.x, side2.y, side2.z);
            GL20.glUniform1f(uniformTanHalf, tanHalf);
            GL20.glUniform1f(uniformParallelRadius, beam.isLaser() ? beam.apertureRadius() : 0f);
            GL20.glUniform1f(uniformAspectY, aspectY);
            GL20.glUniform1f(uniformNear, near);
            GL20.glUniform1f(uniformFar, far);
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, buffer, GL15.GL_STREAM_DRAW);
            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, vertexCount);
        } finally {
            GlStateManager._glBindVertexArray(previousVao > 0 ? previousVao : 0);
            GlStateManager._glUseProgram(previousProgram > 0 ? previousProgram : 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
            GlStateManager._viewport(viewport[0], viewport[1], viewport[2], viewport[3]);
            GL11.glDepthFunc(previousDepthFunc);
            GlStateManager._depthMask(true);
            GlStateManager._enableDepthTest();
            GlStateManager._enableCull();
            GlStateManager._colorMask(0, 0xF);
            GlStateManager._disableBlend(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        }
    }

    public void destroy() {
        shadowSize = 0;
        sceneDepth.destroy();
        if (program > 0) {
            try {
                GlStateManager.glDeleteProgram(program);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            program = -1;
        }
        if (framebuffer > 0) {
            try {
                GlStateManager._glDeleteFramebuffers(framebuffer);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            framebuffer = -1;
        }
        if (colorTexture > 0) {
            try {
                GlStateManager._deleteTexture(colorTexture);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            colorTexture = -1;
        }
        if (depthRenderbuffer > 0) {
            try {
                GL30.glDeleteRenderbuffers(depthRenderbuffer);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            depthRenderbuffer = -1;
        }
        if (vbo > 0) {
            try {
                GlStateManager._glDeleteBuffers(vbo);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            vbo = -1;
        }
        if (vao > 0) {
            try {
                GL30.glDeleteVertexArrays(vao);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            vao = -1;
        }
        uniformApex = -1;
        uniformAxis = -1;
        uniformSide = -1;
        uniformSide2 = -1;
        uniformTanHalf = -1;
        uniformAspectY = -1;
        uniformNear = -1;
        uniformFar = -1;
        capturedByEntity.clear();
        entityTriangles.clear();
        combinedSize = 0;
        frameActive = false;
        failed = false;
        loggedFailure = false;
        lastBakeNanos = 0L;
    }
}
