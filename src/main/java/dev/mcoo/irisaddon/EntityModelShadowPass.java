package dev.mcoo.irisaddon;

import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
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
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.MovingBlockRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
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
 * triangles are rasterized in ONE {@code glDrawArrays} call into a reusable 256×256
 * {@code GL_R32F} + {@code GL_DEPTH_COMPONENT24} light-space shadow map viewed from the
 * searchlight apex. Each texel stores the exact axial distance from the apex to the nearest
 * entity model triangle along that ray, matching {@link GpuBeamOcclusionPass}'s UV disk
 * mapping exactly.</p>
 */
public final class EntityModelShadowPass {
    private static final Logger LOGGER = LoggerFactory.getLogger(McooLightIrisAddon.MOD_ID);

    public static final int SHADOW_SIZE = 256;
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
    private static final Direction[] DIRECTIONS_WITH_NULL = {
            Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH,
            Direction.WEST, Direction.EAST, null
    };

    private static final String VERTEX_SHADER = """
            #version 330 core
            layout(location = 0) in vec3 aPos;

            uniform vec3 uApex;
            uniform vec3 uAxis;
            uniform vec3 uSide;
            uniform vec3 uSide2;
            uniform float uTanHalf;
            uniform float uAspectY;
            uniform float uNear;
            uniform float uFar;

            out float vAxial;

            void main() {
                vec3 q = aPos - uApex;
                float axial = dot(q, uAxis);
                // Clip-space X/Y before perspective divide by W = axial:
                // ndcX = dot(q, side) / (tanHalf * axial), ndcY analogously.
                float x = dot(q, uSide) / max(uTanHalf, 1.0e-6);
                float y = dot(q, uSide2) / max(uTanHalf * uAspectY, 1.0e-6);
                // Perspective-correct depth linear in 1/axial (standard GL depth semantics).
                float c = -2.0 * uNear * uFar / max(uFar - uNear, 1.0e-4);
                float d = (uFar + uNear) / max(uFar - uNear, 1.0e-4);
                gl_Position = vec4(x, y, c + d * axial, axial);
                vAxial = axial;
            }
            """;

    private static final String FRAGMENT_SHADER = """
            #version 330 core
            in float vAxial;
            layout(location = 0) out float outDist;

            void main() {
                outDist = vAxial;
            }
            """;

    private int program = -1;
    private int vao = -1;
    private int vbo = -1;
    private int framebuffer = -1;
    private int colorTexture = -1;
    private int depthRenderbuffer = -1;
    private boolean failed;
    private boolean loggedFailure;

    private int uniformApex = -1;
    private int uniformAxis = -1;
    private int uniformSide = -1;
    private int uniformSide2 = -1;
    private int uniformTanHalf = -1;
    private int uniformAspectY = -1;
    private int uniformNear = -1;
    private int uniformFar = -1;

    private final FloatBuffer dataBuffer =
            BufferUtils.createFloatBuffer(MAX_COMBINED_FLOATS);
    private final float[] combined = new float[MAX_COMBINED_FLOATS];
    private int combinedSize;
    private final Map<Integer, float[]> capturedByEntity = new HashMap<>();
    private float partialTick = 1.0F;
    private double captureOriginX;
    private double captureOriginY;
    private double captureOriginZ;
    private boolean frameActive;
    private long lastBakeNanos;

    /**
     * Start a new frame: clear per-frame entity triangle cache and latch the partial tick and
     * the local origin used to keep captured vertex coordinates small.
     */
    public void beginFrame(Minecraft minecraft, ClientLevel level, float currentPartialTick) {
        capturedByEntity.clear();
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

    /**
     * Bake the light-space entity shadow map for one beam. Returns
     * {@link #SHADOW_NONE} when no entity intersects the cone (zero GPU work),
     * {@link #SHADOW_TEXTURE} when {@link #textureId()} is ready, or
     * {@link #SHADOW_FAILED} so the caller can fall back to AABB boxes.
     */
    public int bakeForBeam(VolumetricBeam beam, ClientLevel level) {
        if (beam == null || level == null || !IrisAddonConfig.beamEntityOcclusionEnabled()) {
            return SHADOW_NONE;
        }
        if (!frameActive) {
            // Defensive: normally VolumetricBeamRenderer calls beginFrame() once per frame.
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
                    dispatcher.submit(state, cameraState,
                            state.x - captureOriginX,
                            state.y - captureOriginY,
                            state.z - captureOriginZ,
                            poseStack, collector);
                    collector.resetQuad();
                    if (geometry.size >= 18) {
                        result = geometry.toArray();
                    }
                }
            }
        } catch (Throwable ignored) {
            result = null;
        }
        if (result == null || result.length < 18) {
            result = captureAabbFallback(entity);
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
        private int cap = MAX_ENTITY_FLOATS;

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
                model.renderToBuffer(poseStack, consumer, lightCoords, overlayCoords, color);
                resetQuad();
            } catch (Throwable ignored) {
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
                emitQuad(matrix, quad);
            }
        }

        @Override
        public void submitCustomGeometry(PoseStack poseStack, RenderType renderType,
                                         SubmitNodeCollector.CustomGeometryRenderer renderer) {
            if (renderer == null) {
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
    private static final class CaptureConsumer implements VertexConsumer {
        private final CapturedGeometry geometry;
        private final float[] quad = new float[12];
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
                if (quadVerts == 4) {
                    emitQuadTriangles();
                    quadVerts = 0;
                }
            }
            return this;
        }

        private void emitQuadTriangles() {
            add(0);
            add(3);
            add(6);
            add(0);
            add(6);
            add(9);
        }

        private void add(int offset) {
            geometry.addVertex(quad[offset], quad[offset + 1], quad[offset + 2]);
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

    private boolean ensureInitialized() {
        if (program > 0 && framebuffer > 0 && colorTexture > 0 && depthRenderbuffer > 0
                && vao > 0 && vbo > 0) {
            return true;
        }
        if (failed) {
            return false;
        }
        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            int vertexShader = GlShaders.compile(GL20.GL_VERTEX_SHADER,
                    "mcoo_entity_shadow.vsh", VERTEX_SHADER);
            int fragmentShader = GlShaders.compile(GL20.GL_FRAGMENT_SHADER,
                    "mcoo_entity_shadow.fsh", FRAGMENT_SHADER);
            program = GlShaders.link("mcoo_entity_shadow", vertexShader, fragmentShader);
            uniformApex = GlStateManager._glGetUniformLocation(program, "uApex");
            uniformAxis = GlStateManager._glGetUniformLocation(program, "uAxis");
            uniformSide = GlStateManager._glGetUniformLocation(program, "uSide");
            uniformSide2 = GlStateManager._glGetUniformLocation(program, "uSide2");
            uniformTanHalf = GlStateManager._glGetUniformLocation(program, "uTanHalf");
            uniformAspectY = GlStateManager._glGetUniformLocation(program, "uAspectY");
            uniformNear = GlStateManager._glGetUniformLocation(program, "uNear");
            uniformFar = GlStateManager._glGetUniformLocation(program, "uFar");
            if (program <= 0 || uniformApex < 0 || uniformAxis < 0 || uniformSide < 0
                    || uniformSide2 < 0 || uniformTanHalf < 0 || uniformAspectY < 0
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
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
            GL12.glPixelStorei(GL12.GL_UNPACK_IMAGE_HEIGHT, 0);
            GL12.glPixelStorei(GL12.GL_UNPACK_SKIP_IMAGES, 0);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_R32F, SHADOW_SIZE, SHADOW_SIZE,
                    0, GL11.GL_RED, GL11.GL_FLOAT, (FloatBuffer) null);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);

            depthRenderbuffer = GL30.glGenRenderbuffers();
            if (depthRenderbuffer <= 0) {
                throw new IllegalStateException("entity shadow glGenRenderbuffers returned 0");
            }
            GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, depthRenderbuffer);
            GL30.glRenderbufferStorage(GL30.GL_RENDERBUFFER, org.lwjgl.opengl.GL14.GL_DEPTH_COMPONENT24,
                    SHADOW_SIZE, SHADOW_SIZE);
            GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, 0);

            framebuffer = GlStateManager.glGenFramebuffers();
            if (framebuffer <= 0) {
                throw new IllegalStateException("entity shadow glGenFramebuffers returned 0");
            }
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
                            + "（轴向距离，单次 draw call）", SHADOW_SIZE, SHADOW_SIZE);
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
            GlStateManager._viewport(0, 0, SHADOW_SIZE, SHADOW_SIZE);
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
        combinedSize = 0;
        frameActive = false;
        failed = false;
        loggedFailure = false;
        lastBakeNanos = 0L;
    }
}
