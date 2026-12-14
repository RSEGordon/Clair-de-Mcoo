package dev.mcoo.irisaddon;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import com.mojang.blaze3d.opengl.GlStateManager;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Interaction;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * v1.12.0 — True Dynamic Per-Ray Volumetric Optical Engine.
 *
 * <p>For beams that actually encounter an optical interface (water, glass, or a specular
 * vanilla block), a Vogel-spiral bundle of {@code K = 64 / 144 / 256} rays is traced through
 * the real 3D block / 16³ micro-voxel grid and through the frame's real animated entity
 * model triangles. Each ray bounces through Snell refraction, Fresnel reflection, total
 * internal reflection, stained-glass Beacon mixing, and continuous 5-band prism dispersion
 * for up to {@value #MAX_BOUNCES} bounces. The traced geometry is uploaded as analytic
 * Gaussian capsules + deferred surface splash splats and rendered in three GPU passes:</p>
 * <ol>
 *   <li>Instanced analytic Gaussian capsules into a half-res linear RGBA16F HDR buffer,
 *       integrated with 4-point Gauss-Legendre quadrature along each capsule chord;</li>
 *   <li>Instanced deferred surface spotlights / underwater caustics into a half-res RGBA16F
 *       additive buffer;</li>
 *   <li>One unified Beer-Lambert screen-blend composite onto {@code mainRenderTarget}.</li>
 * </ol>
 */
public final class DynamicOpticalRayPass {
    private static final Logger LOGGER = LoggerFactory.getLogger(McooLightIrisAddon.MOD_ID);

    public static final int MAX_BOUNCES = 12;
    private static final int MAX_SEGMENTS = 8192;
    private static final int MAX_SPLATS = 4096;
    private static final int MAX_SEGMENTS_PER_RAY = 48;
    private static final int MAX_TRACE_STEPS = 160;
    private static final int MAX_MICRO_STEPS = 64;
    private static final int SEG_STRIDE = 16;
    private static final int SPLAT_STRIDE = 8;
    private static final int SEG_TEX_W = 256;
    private static final int SEG_TEX_H = 128;
    private static final int SPLAT_TEX_W = 256;
    private static final int SPLAT_TEX_H = 64;
    /** 4-point Gauss-Legendre nodes / weights on [-1, 1]. */
    private static final double[] GL_NODES = {-0.8611363115940526, -0.3399810435848563,
            0.3399810435848563, 0.8611363115940526};
    private static final double[] GL_WEIGHTS = {0.3478548451374538, 0.6521451548625461,
            0.6521451548625461, 0.3478548451374538};

    private static final double GOLDEN_ANGLE = 2.399963229728653;
    private static final double IOR_AIR = 1.0;
    private static final double IOR_WATER = 1.333;
    private static final double IOR_GLASS = 1.50;
    private static final double[] SPECTRAL_IORS = {1.41, 1.455, 1.50, 1.55, 1.60};
    private static final float[][] SPECTRAL_COLORS = {
            {1.00f, 0.12f, 0.04f},
            {1.00f, 0.78f, 0.06f},
            {0.18f, 0.96f, 0.22f},
            {0.06f, 0.68f, 1.00f},
            {0.56f, 0.12f, 1.00f}
    };
    private static final float SPECTRAL_BRIGHTNESS = 0.36f;
    private static final float SPECTRAL_STRATIFIED_ENERGY = 1.65f;
    private static final float INTENSITY_BASE = 0.55f;
    /** Gaussian-to-continuum normalisation for the Vogel partition-of-unity kernel. */
    private static final float KERNEL_NORM = 2.7284f;
    /** Same for the surface splat Gaussian kernel exp(-2.5 r²). */
    private static final float SPLAT_NORM = 2.209f;
    private static final long TIME_ORIGIN_NANOS = System.nanoTime();
    private static final float[][] GLASS_DYES = new float[16][3];

    static {
        for (int i = 0; i < 16; i++) {
            float[] c = BeamRefractionHelper.dyeRgb(i + 3);
            GLASS_DYES[i][0] = c[0];
            GLASS_DYES[i][1] = c[1];
            GLASS_DYES[i][2] = c[2];
        }
    }

    // ------------------------------------------------------------------
    // CPU trace buffers
    // ------------------------------------------------------------------

    private final float[] segments = new float[MAX_SEGMENTS * SEG_STRIDE];
    private int segmentCount;
    private final float[] splats = new float[MAX_SPLATS * SPLAT_STRIDE];
    private int splatCount;
    private float eyeX;
    private float eyeY;
    private float eyeZ;
    private final TraceContext ctx = new TraceContext();
    private final double[] microOut = new double[4];
    private final BlockPos.MutableBlockPos tracePos = new BlockPos.MutableBlockPos();

    // ------------------------------------------------------------------
    // GL resources
    // ------------------------------------------------------------------

    private boolean initialized;
    private boolean failed;
    private int vaoBox = -1;
    private int vboBox = -1;
    private int vaoEmpty = -1;
    private int segTex = -1;
    private int splatTex = -1;
    private int radianceFbo = -1;
    private int radianceTex = -1;
    private int surfaceFbo = -1;
    private int surfaceTex = -1;
    private int targetW = -1;
    private int targetH = -1;
    private int programCapsule = -1;
    private int programSurface = -1;
    private int programComposite = -1;

    // Capsule program uniforms
    private int uCapSegData = -1;
    private int uCapViewProj = -1;
    private int uCapSceneDepth = -1;
    private int uCapFullDepth = -1;
    private int uCapVoxelTex = -1;
    private int uCapTexelBase = -1;
    private int uCapCamMinusVoxelMin = -1;
    private int uCapVoxelSize = -1;
    private int uCapHasVoxelGrid = -1;
    private int uCapResolution = -1;
    private int uCapReverseZ = -1;
    private int uCapInvProj = -1;
    private int uCapInvView = -1;
    private int uCapTime = -1;
    private int uCapWaterScatterBoost = -1;
    private int uCapCamWorld = -1;
    // Surface program uniforms
    private int uSurfSplatData = -1;
    private int uSurfViewProj = -1;
    private int uSurfSceneDepth = -1;
    private int uSurfFullDepth = -1;
    private int uSurfVoxelTex = -1;
    private int uSurfTexelBase = -1;
    private int uSurfCamMinusVoxelMin = -1;
    private int uSurfVoxelSize = -1;
    private int uSurfHasVoxelGrid = -1;
    private int uSurfResolution = -1;
    private int uSurfReverseZ = -1;
    private int uSurfInvProj = -1;
    private int uSurfInvView = -1;
    private int uSurfTime = -1;
    private int uSurfCamWorld = -1;
    // Composite program uniforms
    private int uCompRadianceTex = -1;
    private int uCompSurfaceLitTex = -1;
    private int uCompSceneColor = -1;
    private int uCompSceneDepth = -1;
    private int uCompInvProj = -1;
    private int uCompReverseZ = -1;
    private int uCompResolution = -1;
    private int uCompHalfRes = -1;
    private int uCompMaxOpacity = -1;
    private int uCompFogColor = -1;
    private int uCompSurfaceLightEnabled = -1;
    private int uCompSurfaceLightIntensity = -1;

    // Stationary per-beam ray-trace cache (v1.12.4)
    private static final int MAX_CACHED_BEAMS = 64;
    private static final int CACHE_REFRESH_INTERVAL = 40;
    private static final int CACHE_EVICT_AGE = 60;
    private static final boolean BENCH_LOG = Boolean.getBoolean("mcoo.irisaddon.benchLog");
    private final Map<Long, CachedBeamTrace> beamCache = new HashMap<>();
    private ClientLevel cachedLevel;
    private int frameCounter;
    private int cacheHitsFrame;
    private int cacheMissesFrame;
    private long benchStartNanos;
    private int benchFrames;
    private long benchFrameTimeAccumNanos;
    private long lastFrameNanos;

    private final FloatBuffer matrixBuffer = BufferUtils.createFloatBuffer(16);
    private final FloatBuffer segUpload = BufferUtils.createFloatBuffer(SEG_TEX_W * SEG_TEX_H * 4);
    private final FloatBuffer splatUpload = BufferUtils.createFloatBuffer(SPLAT_TEX_W * SPLAT_TEX_H * 4);

    // ==================================================================
    // Shaders
    // ==================================================================

    private static final String CAPSULE_VERTEX_SHADER = """
            #version 330 core
            layout(location = 0) in vec3 aPos;

            uniform sampler2D uSegData;
            uniform mat4 uViewProj;

            flat out int vIndex;

            void main() {
                int base = gl_InstanceID * 4;
                ivec2 tc = ivec2(base & 255, base >> 8);
                vec4 t0 = texelFetch(uSegData, tc, 0);
                vec4 t1 = texelFetch(uSegData, tc + ivec2(1, 0), 0);
                vec3 p0 = t0.xyz;
                float r0 = t0.w;
                vec3 p1 = t1.xyz;
                float r1 = t1.w;
                float maxR = max(r0, r1);
                float margin = max(maxR * 1.45, 0.04);
                vec3 seg = p1 - p0;
                float len = length(seg);
                vec3 dir = len > 1.0e-5 ? seg / len : vec3(0.0, 1.0, 0.0);
                vec3 up = abs(dir.y) < 0.9 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
                vec3 u = normalize(cross(dir, up));
                vec3 v = cross(dir, u);
                vec3 center = 0.5 * (p0 + p1);
                float halfLen = 0.5 * len + margin;
                vec3 p = center + dir * (aPos.z * halfLen)
                        + u * (aPos.x * margin) + v * (aPos.y * margin);
                vIndex = gl_InstanceID;
                gl_Position = uViewProj * vec4(p, 1.0);
            }
            """;

    private static final String CAPSULE_FRAGMENT_SHADER = """
            #version 330 core

            flat in int vIndex;
            layout(location = 0) out vec4 fragColor;

            uniform sampler2D uSegData;
            uniform sampler2D uSceneDepth;
            uniform sampler2D uFullDepth;
            uniform sampler3D uVoxelTex;
            uniform ivec3 uTexelBase;
            uniform vec3 uCamMinusVoxelMin;
            uniform ivec3 uVoxelSize;
            uniform int uHasVoxelGrid;
            uniform vec2 uResolution;
            uniform int uReverseZ;
            uniform mat4 uInvProj;
            uniform mat4 uInvView;
            uniform float uTime;
            uniform float uWaterScatterBoost;
            uniform vec3 uCamWorld;

            const ivec3 VOXEL_MASK = ivec3(255, 255, 255);

            int sampleWorldVoxel(vec3 camRelPos) {
                if (uHasVoxelGrid == 0) {
                    return 0;
                }
                ivec3 local = ivec3(floor(uCamMinusVoxelMin + camRelPos));
                if (any(lessThan(local, ivec3(0))) || any(greaterThanEqual(local, uVoxelSize))) {
                    return 0;
                }
                ivec3 texel = (local + uTexelBase) & VOXEL_MASK;
                vec2 rg = texelFetch(uVoxelTex, texel, 0).rg;
                return int(floor(rg.r * 255.0 + 0.5)) + (int(floor(rg.g * 255.0 + 0.5)) << 8);
            }

            bool isTransmissiveCode(int c) {
                return c >= 2 && c <= 19;
            }

            bool nearTransmissiveBlock(vec3 p, vec3 rd) {
                if (isTransmissiveCode(sampleWorldVoxel(p + rd * 0.06))
                        || isTransmissiveCode(sampleWorldVoxel(p - rd * 0.06))) {
                    return true;
                }
                const float eps = 0.13;
                return isTransmissiveCode(sampleWorldVoxel(p + vec3(eps, 0.0, 0.0)))
                        || isTransmissiveCode(sampleWorldVoxel(p - vec3(eps, 0.0, 0.0)))
                        || isTransmissiveCode(sampleWorldVoxel(p + vec3(0.0, 0.0, eps)))
                        || isTransmissiveCode(sampleWorldVoxel(p - vec3(0.0, 0.0, eps)))
                        || isTransmissiveCode(sampleWorldVoxel(p + vec3(0.0, eps, 0.0)))
                        || isTransmissiveCode(sampleWorldVoxel(p - vec3(0.0, eps, 0.0)));
            }

            float waterCausticCurtain(vec3 worldPos) {
                vec2 p = worldPos.xz * 0.55;
                float t = uTime * 0.85;
                float a = sin(p.x * 1.7 + sin(p.y * 1.3 + t) * 1.4 + t * 0.9);
                float b = sin(p.y * 1.9 - sin(p.x * 1.1 - t * 0.7) * 1.2 - t * 1.1);
                float c = sin((p.x + p.y) * 1.35 + t * 0.6
                        + sin(p.x * 0.8 - p.y * 0.9 + t) * 1.1);
                float curtain = 0.5 + 0.5 * (0.48 * a + 0.32 * b + 0.20 * c);
                return clamp(0.78 + 0.57 * smoothstep(0.15, 0.95, curtain), 0.78, 1.35);
            }

            bool intersectSlab(float o, float d, float bmin, float bmax,
                               inout float tMin, inout float tMax) {
                if (abs(d) < 1.0e-8) {
                    return o >= bmin && o <= bmax;
                }
                float inv = 1.0 / d;
                float t1 = (bmin - o) * inv;
                float t2 = (bmax - o) * inv;
                if (t1 > t2) {
                    float tmp = t1;
                    t1 = t2;
                    t2 = tmp;
                }
                tMin = max(tMin, t1);
                tMax = min(tMax, t2);
                return tMin <= tMax;
            }

            void main() {
                int base = vIndex * 4;
                ivec2 tc = ivec2(base & 255, base >> 8);
                vec4 t0 = texelFetch(uSegData, tc, 0);
                vec4 t1 = texelFetch(uSegData, tc + ivec2(1, 0), 0);
                vec4 t2 = texelFetch(uSegData, tc + ivec2(2, 0), 0);
                vec4 t3 = texelFetch(uSegData, tc + ivec2(3, 0), 0);
                vec3 p0 = t0.xyz;
                float r0 = t0.w;
                vec3 p1 = t1.xyz;
                float r1 = t1.w;
                vec3 color = t2.rgb;
                float energy = t2.a;
                float axialStart = t3.x;
                float axialEnd = t3.y;
                int flags = int(floor(t3.z + 0.5));
                float waterDepthStart = t3.w;
                bool inWater = (flags & 1) != 0;
                bool inGlass = (flags & 2) != 0;
                bool freeStart = (flags & 4) != 0;
                bool freeEnd = (flags & 8) != 0;

                // ---- exact Euclidean scene depth (same glass/player fix as cone pass) ----
                vec2 screenUv = gl_FragCoord.xy / uResolution;
                float dOpaque = texture(uSceneDepth, screenUv).r;
                float dFull = texture(uFullDepth, screenUv).r;
                vec2 ndcXY = screenUv * 2.0 - 1.0;
                float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
                float opNdcZ = (uReverseZ != 0) ? (1.0 - dOpaque) * 2.0 - 1.0 : dOpaque * 2.0 - 1.0;
                vec4 opView = uInvProj * vec4(ndcXY, opNdcZ, 1.0);
                bool opSky = !(opView.w > 1.0e-6 && abs(dOpaque - farValue) > 1.0e-7);
                vec3 sceneViewPos = opSky ? vec3(0.0) : (opView.xyz / opView.w);
                float tScene = opSky ? 1.0e9 : length(sceneViewPos);
                vec3 camOrigin = (uInvView * vec4(0.0, 0.0, 0.0, 1.0)).xyz;
                float fullNdcZ = (uReverseZ != 0) ? (1.0 - dFull) * 2.0 - 1.0 : dFull * 2.0 - 1.0;
                vec4 fullView = uInvProj * vec4(ndcXY, fullNdcZ, 1.0);
                bool fullSky = !(fullView.w > 1.0e-6 && abs(dFull - farValue) > 1.0e-7);
                if (!fullSky) {
                    vec3 fullViewPos = fullView.xyz / fullView.w;
                    float tFull = length(fullViewPos);
                    if (tFull + 0.04 < tScene) {
                        vec3 pFull = (uInvView * vec4(fullViewPos, 1.0)).xyz;
                        vec3 dirToFull = normalize(pFull - camOrigin);
                        if (!nearTransmissiveBlock(pFull, dirToFull)) {
                            sceneViewPos = fullViewPos;
                            tScene = tFull;
                        }
                    }
                }
                vec4 farView = uInvProj * vec4(ndcXY, 1.0, 1.0);
                vec3 rayViewDir = farView.xyz / max(farView.w, 1.0e-8);
                vec3 rayDir = normalize((uInvView * vec4(rayViewDir, 0.0)).xyz);

                // ---- analytic oriented-box chord around the capsule ----
                vec3 segVec = p1 - p0;
                float segLen = length(segVec);
                vec3 segDir = segLen > 1.0e-5 ? segVec / segLen : vec3(0.0, 1.0, 0.0);
                vec3 up = abs(segDir.y) < 0.9 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
                vec3 su = normalize(cross(segDir, up));
                vec3 sv = cross(segDir, su);
                vec3 center = 0.5 * (p0 + p1);
                float maxR = max(r0, r1);
                float margin = max(maxR * 1.45, 0.04);
                float halfLen = 0.5 * segLen + margin;
                vec3 rel = camOrigin - center;
                vec3 roL = vec3(dot(rel, su), dot(rel, sv), dot(rel, segDir));
                vec3 rdL = vec3(dot(rayDir, su), dot(rayDir, sv), dot(rayDir, segDir));
                float tEnter = 0.0;
                float tExit = min(tScene, 1.0e6);
                if (!intersectSlab(roL.x, rdL.x, -margin, margin, tEnter, tExit)) discard;
                if (!intersectSlab(roL.y, rdL.y, -margin, margin, tEnter, tExit)) discard;
                if (!intersectSlab(roL.z, rdL.z, -halfLen, halfLen, tEnter, tExit)) discard;
                tEnter = max(tEnter, 0.0);
                tExit = min(tExit, tScene);
                if (tExit <= tEnter + 1.0e-5) discard;

                // Exact closest-approach windowing: centers all 8 samples strictly on the
                // actual capsule crossing so long/oblique beams never show concentric rings
                // or disappear when viewed near-parallel!
                vec3 w0 = camOrigin - p0;
                float b = dot(rayDir, segDir);
                float c0 = dot(w0, rayDir);
                float e0 = dot(w0, segDir);
                float denom = max(1.0 - b * b, 0.0);
                float sClosest;
                if (denom > 1.0e-4) {
                    sClosest = clamp((e0 - b * c0) / denom, 0.0, segLen);
                } else {
                    sClosest = clamp(dot(camOrigin + rayDir * (0.5 * (tEnter + tExit)) - p0, segDir), 0.0, segLen);
                }
                float tClosest = clamp(dot(p0 + segDir * sClosest - camOrigin, rayDir), tEnter, tExit);
                float rLocal = mix(r0, r1, segLen > 1.0e-5 ? (sClosest / segLen) : 0.0);
                float sinAlpha = sqrt(denom);
                // When looking nearly parallel down a ray into the sky (sinAlpha -> 0),
                // span the entire box chord so rays NEVER get cut into circular end-cap discs!
                float halfWin = (sinAlpha > 0.04)
                        ? min(0.5 * (tExit - tEnter), max(rLocal * 2.8 / sinAlpha, 0.35))
                        : 0.5 * (tExit - tEnter);
                float tWin0 = max(tEnter, tClosest - halfWin);
                float tWin1 = min(tExit, tClosest + halfWin);
                if (tWin1 <= tWin0 + 1.0e-5) discard;

                float ign = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
                // Adaptive quadrature: thin capsules (< 1.8 blocks) use 4 samples (2x faster),
                // grazing/parallel sky chords use 8 samples -> zero rings & zero circles!
                float winLen = tWin1 - tWin0;
                int steps = (winLen < 1.8) ? 4 : 8;
                float invSteps = 1.0 / float(steps);
                float dt = winLen * invSteps;
                vec3 accum = vec3(0.0);
                for (int i = 0; i < 8; i++) {
                    if (i >= steps) {
                        break;
                    }
                    float t = mix(tWin0, tWin1, (float(i) + ign) * invSteps);
                    vec3 p = camOrigin + rayDir * t;
                    float s = segLen > 1.0e-5 ? clamp(dot(p - p0, segDir) / segLen, 0.0, 1.0) : 0.0;
                    vec3 closest = p0 + segDir * (s * segLen);
                    float d = length(p - closest);
                    float r = mix(r0, r1, s);
                    float dNorm = d / max(r, 1.0e-4);
                    // Smooth wide zero-edge fade before box boundary -> zero circles & zero spikes!
                    float edgeFade = smoothstep(1.44, 0.55, dNorm);
                    if (edgeFade <= 0.0) {
                        continue;
                    }
                    float kernel = exp(-2.2 * dNorm * dNorm) * edgeFade;
                    float feather = 1.0;
                    if (freeStart) {
                        feather *= smoothstep(0.0, max(0.15, r0 * 0.5), s * segLen);
                    }
                    if (freeEnd) {
                        feather *= smoothstep(0.0, max(1.5, r1 * 1.8), (1.0 - s) * segLen);
                    }
                    float axial = clamp(mix(axialStart, axialEnd, s), 0.0, 1.0);
                    float axialFalloff = pow(max(0.0, 1.0 - axial), 1.55)
                            * smoothstep(0.0, 0.025, axial);
                    float depthSoft = smoothstep(0.0, 0.35, tScene - t);
                    vec3 c = color;
                    if (inGlass) {
                        c = mix(c, c * vec3(0.88, 0.97, 1.05), 0.25);
                    }
                    if (inWater) {
                        float waterDepth = waterDepthStart + s * segLen;
                        float waterExtinction = exp(-0.032 * waterDepth);
                        c = mix(c, c * vec3(0.62, 0.94, 1.00), 0.42);
                        c *= waterExtinction * waterCausticCurtain(p + uCamWorld)
                                * uWaterScatterBoost;
                    }
                    accum += c * energy * kernel * feather * axialFalloff * depthSoft;
                }
                vec3 result = accum * dt;
                if (max(max(result.r, result.g), result.b) < 1.0e-6) discard;
                fragColor = vec4(result, 1.0);
            }
            """;

    private static final String SURFACE_VERTEX_SHADER = """
            #version 330 core
            layout(location = 0) in vec3 aPos;

            uniform sampler2D uSplatData;
            uniform mat4 uViewProj;

            flat out int vSplatIndex;

            void main() {
                int base = gl_InstanceID * 2;
                ivec2 tc = ivec2(base & 255, base >> 8);
                vec4 t0 = texelFetch(uSplatData, tc, 0);
                float radius = max(t0.w * 2.4, 0.25);
                vec3 p = t0.xyz + aPos * radius;
                vSplatIndex = gl_InstanceID;
                gl_Position = uViewProj * vec4(p, 1.0);
            }
            """;

    private static final String SURFACE_FRAGMENT_SHADER = """
            #version 330 core

            flat in int vSplatIndex;
            layout(location = 0) out vec4 fragColor;

            uniform sampler2D uSplatData;
            uniform sampler2D uSceneDepth;
            uniform sampler2D uFullDepth;
            uniform sampler3D uVoxelTex;
            uniform ivec3 uTexelBase;
            uniform vec3 uCamMinusVoxelMin;
            uniform ivec3 uVoxelSize;
            uniform int uHasVoxelGrid;
            uniform vec2 uResolution;
            uniform int uReverseZ;
            uniform mat4 uInvProj;
            uniform mat4 uInvView;
            uniform float uTime;
            uniform vec3 uCamWorld;

            const ivec3 VOXEL_MASK = ivec3(255, 255, 255);

            int sampleWorldVoxel(vec3 camRelPos) {
                if (uHasVoxelGrid == 0) {
                    return 0;
                }
                ivec3 local = ivec3(floor(uCamMinusVoxelMin + camRelPos));
                if (any(lessThan(local, ivec3(0))) || any(greaterThanEqual(local, uVoxelSize))) {
                    return 0;
                }
                ivec3 texel = (local + uTexelBase) & VOXEL_MASK;
                vec2 rg = texelFetch(uVoxelTex, texel, 0).rg;
                return int(floor(rg.r * 255.0 + 0.5)) + (int(floor(rg.g * 255.0 + 0.5)) << 8);
            }

            bool isTransmissiveCode(int c) {
                return c >= 2 && c <= 19;
            }

            bool nearTransmissiveBlock(vec3 p, vec3 rd) {
                if (isTransmissiveCode(sampleWorldVoxel(p + rd * 0.06))
                        || isTransmissiveCode(sampleWorldVoxel(p - rd * 0.06))) {
                    return true;
                }
                const float eps = 0.13;
                return isTransmissiveCode(sampleWorldVoxel(p + vec3(eps, 0.0, 0.0)))
                        || isTransmissiveCode(sampleWorldVoxel(p - vec3(eps, 0.0, 0.0)))
                        || isTransmissiveCode(sampleWorldVoxel(p + vec3(0.0, 0.0, eps)))
                        || isTransmissiveCode(sampleWorldVoxel(p - vec3(0.0, 0.0, eps)))
                        || isTransmissiveCode(sampleWorldVoxel(p + vec3(0.0, eps, 0.0)))
                        || isTransmissiveCode(sampleWorldVoxel(p - vec3(0.0, eps, 0.0)));
            }

            float waterCaustics(vec3 worldPos) {
                vec2 q = worldPos.xz * 0.75;
                float t = uTime * 0.9;
                q += 0.45 * vec2(
                        sin(q.y * 1.6 + t * 0.85 + q.x * 0.3),
                        sin(q.x * 1.4 - t * 0.7));
                float a = sin(q.x * 2.6 + sin(q.y * 2.2 + t * 1.1));
                float b = sin(q.y * 2.9 + sin(q.x * 2.4 - t * 0.9));
                float c = sin((q.x + q.y) * 2.2 + t * 0.6);
                float sum = a + b * 0.85 + c * 0.45;
                float ridge = 1.0 - clamp(abs(sum) * 0.55, 0.0, 1.0);
                return clamp(pow(clamp(ridge, 0.0, 1.0), 3.0), 0.0, 1.0);
            }

            void main() {
                int base = vSplatIndex * 2;
                ivec2 tc = ivec2(base & 255, base >> 8);
                vec4 t0 = texelFetch(uSplatData, tc, 0);
                vec4 t1 = texelFetch(uSplatData, tc + ivec2(1, 0), 0);
                vec3 pHit = t0.xyz;
                float splatRadius = max(t0.w, 0.01);
                vec3 colorEnergy = t1.rgb;
                int enc = int(floor(t1.a + 0.5));
                int normalIdx = enc & 7;
                bool inWater = (enc & 8) != 0;
                vec3 hitNormal;
                if (normalIdx == 0) hitNormal = vec3(1.0, 0.0, 0.0);
                else if (normalIdx == 1) hitNormal = vec3(-1.0, 0.0, 0.0);
                else if (normalIdx == 2) hitNormal = vec3(0.0, 1.0, 0.0);
                else if (normalIdx == 3) hitNormal = vec3(0.0, -1.0, 0.0);
                else if (normalIdx == 4) hitNormal = vec3(0.0, 0.0, 1.0);
                else hitNormal = vec3(0.0, 0.0, -1.0);

                vec2 screenUv = gl_FragCoord.xy / uResolution;
                float dOpaque = texture(uSceneDepth, screenUv).r;
                float dFull = texture(uFullDepth, screenUv).r;
                vec2 ndcXY = screenUv * 2.0 - 1.0;
                float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
                float opNdcZ = (uReverseZ != 0) ? (1.0 - dOpaque) * 2.0 - 1.0 : dOpaque * 2.0 - 1.0;
                vec4 opView = uInvProj * vec4(ndcXY, opNdcZ, 1.0);
                bool opSky = !(opView.w > 1.0e-6 && abs(dOpaque - farValue) > 1.0e-7);
                vec3 sceneViewPos = opSky ? vec3(0.0) : (opView.xyz / opView.w);
                float tScene = opSky ? 1.0e9 : length(sceneViewPos);
                bool isSky = opSky;
                vec3 camOrigin = (uInvView * vec4(0.0, 0.0, 0.0, 1.0)).xyz;
                float fullNdcZ = (uReverseZ != 0) ? (1.0 - dFull) * 2.0 - 1.0 : dFull * 2.0 - 1.0;
                vec4 fullView = uInvProj * vec4(ndcXY, fullNdcZ, 1.0);
                bool fullSky = !(fullView.w > 1.0e-6 && abs(dFull - farValue) > 1.0e-7);
                if (!fullSky) {
                    vec3 fullViewPos = fullView.xyz / fullView.w;
                    float tFull = length(fullViewPos);
                    if (tFull + 0.04 < tScene) {
                        vec3 pFull = (uInvView * vec4(fullViewPos, 1.0)).xyz;
                        vec3 dirToFull = normalize(pFull - camOrigin);
                        if (!nearTransmissiveBlock(pFull, dirToFull)) {
                            sceneViewPos = fullViewPos;
                            tScene = tFull;
                            isSky = false;
                        }
                    }
                }

                vec3 pSurf = (uInvView * vec4(sceneViewPos, 1.0)).xyz;
                vec3 nRaw = cross(dFdx(pSurf), dFdy(pSurf));
                float nLen = length(nRaw);
                vec3 nSurf = nLen > 1.0e-8 ? nRaw / nLen : vec3(0.0, 1.0, 0.0);
                if (dot(nSurf, camOrigin - pSurf) < 0.0) {
                    nSurf = -nSurf;
                }
                float depthJump = max(abs(dFdx(tScene)), abs(dFdy(tScene)));
                bool surfaceOk = !isSky && nLen > 1.0e-8
                        && depthJump < 1.0 + tScene * 0.03
                        && !any(isnan(nSurf));
                if (!surfaceOk) discard;
                vec3 dp = pSurf - pHit;
                if (abs(dot(dp, hitNormal)) > 0.50) discard;
                if (dot(nSurf, hitNormal) < 0.20) discard;
                float dist = length(dp);
                if (dist > splatRadius * 2.4) discard;
                float g = exp(-2.5 * (dist * dist) / (splatRadius * splatRadius));
                vec3 col = colorEnergy * g;
                if (inWater) {
                    col = mix(col, col * vec3(0.74, 0.96, 1.00), 0.42);
                    col *= 1.55 * (0.48 + 1.45 * waterCaustics(pSurf + uCamWorld));
                }
                if (max(max(col.r, col.g), col.b) < 1.0e-6) discard;
                fragColor = vec4(col, 1.0);
            }
            """;

    private static final String COMPOSITE_VERTEX_SHADER = """
            #version 330 core
            out vec2 vUV;

            void main() {
                vec2 p;
                if (gl_VertexID == 0) {
                    p = vec2(-1.0, -1.0);
                } else if (gl_VertexID == 1) {
                    p = vec2(3.0, -1.0);
                } else {
                    p = vec2(-1.0, 3.0);
                }
                vUV = p * 0.5 + 0.5;
                gl_Position = vec4(p, 0.0, 1.0);
            }
            """;

    private static final String COMPOSITE_FRAGMENT_SHADER = """
            #version 330 core

            in vec2 vUV;
            layout(location = 0) out vec4 fragColor;

            uniform sampler2D uRadianceTex;
            uniform sampler2D uSurfaceLitTex;
            uniform sampler2D uSceneColor;
            uniform sampler2D uSceneDepth;
            uniform mat4 uInvProj;
            uniform int uReverseZ;
            uniform vec2 uResolution;
            uniform vec2 uHalfRes;
            uniform float uMaxOpacity;
            uniform vec3 uFogColor;
            uniform int uSurfaceLightEnabled;
            uniform float uSurfaceLightIntensity;

            float linearSceneDepth(vec2 uv) {
                float d = texture(uSceneDepth, clamp(uv, vec2(0.0005), vec2(0.9995))).r;
                float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
                if (abs(d - farValue) <= 1.0e-7) {
                    return 512.0;
                }
                float ndcZ = (uReverseZ != 0) ? (1.0 - d) * 2.0 - 1.0 : d * 2.0 - 1.0;
                vec4 viewPos = uInvProj * vec4(uv * 2.0 - 1.0, ndcZ, 1.0);
                if (viewPos.w <= 1.0e-6) {
                    return 512.0;
                }
                return min(length(viewPos.xyz / viewPos.w), 512.0);
            }

            void main() {
                vec2 uv = gl_FragCoord.xy / uResolution;
                // 4-tap depth-aware bilateral upsample from half-res radiance & surface buffers:
                // cuts GPU fillrate by 75% while preserving crisp full-res foreground block edges!
                vec2 halfCoord = uv * uHalfRes - vec2(0.5);
                vec2 baseCell = floor(halfCoord);
                vec2 f = clamp(halfCoord - baseCell, vec2(0.0), vec2(1.0));
                vec2 invHalf = 1.0 / max(uHalfRes, vec2(1.0));
                vec2 uv00 = (baseCell + vec2(0.5, 0.5)) * invHalf;
                vec2 uv10 = (baseCell + vec2(1.5, 0.5)) * invHalf;
                vec2 uv01 = (baseCell + vec2(0.5, 1.5)) * invHalf;
                vec2 uv11 = (baseCell + vec2(1.5, 1.5)) * invHalf;

                float zCenter = linearSceneDepth(uv);
                float depthScale = max(0.08 * zCenter, 0.25);
                float w00 = (1.0 - f.x) * (1.0 - f.y)
                        * exp(-abs(linearSceneDepth(uv00) - zCenter) / depthScale);
                float w10 = f.x * (1.0 - f.y)
                        * exp(-abs(linearSceneDepth(uv10) - zCenter) / depthScale);
                float w01 = (1.0 - f.x) * f.y
                        * exp(-abs(linearSceneDepth(uv01) - zCenter) / depthScale);
                float w11 = f.x * f.y
                        * exp(-abs(linearSceneDepth(uv11) - zCenter) / depthScale);
                float wSum = w00 + w10 + w01 + w11;

                vec3 radiance;
                vec3 rawSpot;
                if (wSum > 1.0e-4) {
                    float invW = 1.0 / wSum;
                    radiance = (texture(uRadianceTex, uv00).rgb * w00
                            + texture(uRadianceTex, uv10).rgb * w10
                            + texture(uRadianceTex, uv01).rgb * w01
                            + texture(uRadianceTex, uv11).rgb * w11) * invW;
                    rawSpot = (texture(uSurfaceLitTex, uv00).rgb * w00
                            + texture(uSurfaceLitTex, uv10).rgb * w10
                            + texture(uSurfaceLitTex, uv01).rgb * w01
                            + texture(uSurfaceLitTex, uv11).rgb * w11) * invW;
                } else {
                    radiance = texture(uRadianceTex, uv).rgb;
                    rawSpot = texture(uSurfaceLitTex, uv).rgb;
                }

                float peak = max(max(radiance.r, radiance.g), radiance.b);
                float minc = min(min(radiance.r, radiance.g), radiance.b);
                float saturation = (peak - minc) / max(peak, 1.0e-4);
                radiance = mix(radiance, uFogColor * peak, 0.10 * (1.0 - saturation));
                vec3 beamOut = (1.0 - exp(-radiance)) * uMaxOpacity;

                vec3 litDelta = vec3(0.0);
                if (uSurfaceLightEnabled != 0) {
                    vec3 spotLight = rawSpot * uSurfaceLightIntensity;
                    vec3 sceneCol = texture(uSceneColor, uv).rgb;
                    float sceneLuma = max(dot(sceneCol, vec3(0.2126, 0.7152, 0.0722)), 1.0e-4);
                    vec3 surfaceTint = clamp(sceneCol / max(sceneLuma, 0.045),
                            vec3(0.0), vec3(2.2));
                    vec3 litColor = surfaceTint * max(sceneLuma, 0.075) * spotLight * 2.85;
                    litDelta = litColor + spotLight * 0.03;
                    litDelta = litDelta / (1.0 + 0.55 * litDelta);
                    litDelta = min(litDelta * 0.85, vec3(0.985));
                }
                vec3 finalOut = 1.0 - (1.0 - beamOut) * (1.0 - litDelta);
                if (max(max(finalOut.r, finalOut.g), finalOut.b) < 1.0e-4) discard;
                fragColor = vec4(finalOut, 0.0);
            }
            """;

    // ==================================================================
    // Frame / beam API
    // ==================================================================

    private boolean loggedFirstComposite;
    private int debugWaterSplats;
    private int debugAllSplats;
    private long lastDebugLogNanos;

    public void beginFrame() {
        segmentCount = 0;
        splatCount = 0;
        debugWaterSplats = 0;
        debugAllSplats = 0;
        cacheHitsFrame = 0;
        cacheMissesFrame = 0;
        frameCounter++;
        if ((frameCounter & 31) == 0 && !beamCache.isEmpty()) {
            Iterator<Map.Entry<Long, CachedBeamTrace>> it = beamCache.entrySet().iterator();
            while (it.hasNext()) {
                if (frameCounter - it.next().getValue().lastUsedFrame > CACHE_EVICT_AGE) {
                    it.remove();
                }
            }
        }
    }

    private static final class CachedBeamTrace {
        long voxelGen;
        long entityHash;
        int lastTracedFrame;
        int lastUsedFrame;
        int segCount;
        int splatCount;
        float[] worldSegs;
        float[] worldSplats;
    }

    private static long computeBeamKey(VolumetricBeam beam, int rayCount, float edgeSharpness,
                                       boolean surfaceLightEnabled) {
        long h = 0xCBF29CE484222325L;
        h = mixHash(h, Math.round(beam.originX() * 1000.0));
        h = mixHash(h, Math.round(beam.originY() * 1000.0));
        h = mixHash(h, Math.round(beam.originZ() * 1000.0));
        Vector3f ax = beam.axis();
        h = mixHash(h, Math.round(ax.x * 10000.0f));
        h = mixHash(h, Math.round(ax.y * 10000.0f));
        h = mixHash(h, Math.round(ax.z * 10000.0f));
        h = mixHash(h, Math.round(beam.range() * 100.0f));
        h = mixHash(h, Math.round(beam.angleDeg() * 100.0f));
        h = mixHash(h, Math.round(beam.startOffset() * 1000.0f));
        h = mixHash(h, Math.round(beam.baseR() * 1000.0f));
        h = mixHash(h, Math.round(beam.baseG() * 1000.0f));
        h = mixHash(h, Math.round(beam.baseB() * 1000.0f));
        h = mixHash(h, Math.round(beam.brightness() * 1000.0f));
        h = mixHash(h, Math.round(IrisAddonConfig.beamIntensity() * 1000.0f));
        h = mixHash(h, rayCount);
        h = mixHash(h, Math.round(edgeSharpness * 1000.0f));
        h = mixHash(h, surfaceLightEnabled ? 1L : 0L);
        h = mixHash(h, beam.ignoreRootEntityId());
        return h;
    }

    private static long mixHash(long h, long v) {
        return (h ^ v) * 0x100000001B3L;
    }

    private static long computeEntityPoseHash(ClientLevel level, AABB bounds, int ignoreRoot) {
        if (!IrisAddonConfig.beamEntityOcclusionEnabled() || level == null) {
            return 0L;
        }
        List<Entity> list = level.getEntities((Entity) null, bounds, e -> {
            if (e == null || e.isRemoved() || e.isSpectator() || e.isInvisible()) {
                return false;
            }
            if (e instanceof Display || e instanceof Interaction) {
                return false;
            }
            return ignoreRoot < 0 || e.getRootVehicle().getId() != ignoreRoot;
        });
        if (list.isEmpty()) {
            return 0L;
        }
        long h = 0x9E3779B97F4A7C15L;
        for (Entity e : list) {
            h = mixHash(h, e.getId());
            h = mixHash(h, Math.round(e.getX() * 100.0));
            h = mixHash(h, Math.round(e.getY() * 100.0));
            h = mixHash(h, Math.round(e.getZ() * 100.0));
            h = mixHash(h, Math.round(e.getYRot() * 10.0f));
            h = mixHash(h, Math.round(e.getXRot() * 10.0f));
            if (e instanceof LivingEntity living) {
                h = mixHash(h, Math.round(living.yBodyRot * 10.0f));
                h = mixHash(h, Math.round(living.walkAnimation.position() * 100.0f));
                h = mixHash(h, Math.round(living.attackAnim * 100.0f));
            }
        }
        return h;
    }

    private void replayCached(CachedBeamTrace cached) {
        int copySegs = Math.min(cached.segCount, MAX_SEGMENTS - segmentCount);
        for (int i = 0; i < copySegs; i++) {
            int src = i * SEG_STRIDE;
            int dst = segmentCount * SEG_STRIDE;
            System.arraycopy(cached.worldSegs, src, segments, dst, SEG_STRIDE);
            segments[dst] -= eyeX;
            segments[dst + 1] -= eyeY;
            segments[dst + 2] -= eyeZ;
            segments[dst + 4] -= eyeX;
            segments[dst + 5] -= eyeY;
            segments[dst + 6] -= eyeZ;
            segmentCount++;
        }
        int copySplats = Math.min(cached.splatCount, MAX_SPLATS - splatCount);
        for (int i = 0; i < copySplats; i++) {
            int src = i * SPLAT_STRIDE;
            int dst = splatCount * SPLAT_STRIDE;
            System.arraycopy(cached.worldSplats, src, splats, dst, SPLAT_STRIDE);
            splats[dst] -= eyeX;
            splats[dst + 1] -= eyeY;
            splats[dst + 2] -= eyeZ;
            splatCount++;
        }
    }

    public boolean hasGeometry() {
        return segmentCount > 0 || splatCount > 0;
    }

    public int segmentCount() {
        return segmentCount;
    }

    public int splatCount() {
        return splatCount;
    }

    /**
     * Quick 13-ray probe (center + 4 inner + 8 outer) across the cone aperture. Returns
     * {@code true} only if at least one probe ray hits water, glass, or a vanilla specular
     * block (metallic / quartz / smooth-polished, including slabs and stairs). Normal lights
     * and aircraft beams in open air take the 100% unchanged fast GPU cone path.
     */
    public static boolean needsDynamicOptics(VolumetricBeam beam, ClientLevel level,
                                             GpuVoxelGrid voxelGrid) {
        if (beam == null || level == null || !IrisAddonConfig.beamRefractionEnabled()) {
            return false;
        }
        float brightness = beam.brightness();
        if (!(brightness > 0.0f) || !Float.isFinite(brightness)) {
            return false;
        }
        Vector3f axis = new Vector3f(beam.axis()).normalize();
        Vector3f[] basis = beam.basis();
        Vector3f side = basis[0];
        Vector3f side2 = basis[1];
        float tanHalf = beam.tanHalf();
        if (!(tanHalf > 0.0f) || !Float.isFinite(tanHalf)) {
            return false;
        }
        double mouthR = Math.max(0.0, -beam.startOffset()) * tanHalf;
        double[] out = new double[4];
        // 13 probe rays: center + 4 inner (r=0.5) + 8 outer (r=0.90).
        for (int i = 0; i < 13; i++) {
            double ux;
            double uy;
            if (i == 0) {
                ux = 0.0;
                uy = 0.0;
            } else if (i <= 4) {
                double angle = Math.PI * 2.0 * (i - 1) / 4.0;
                ux = 0.5 * Math.cos(angle);
                uy = 0.5 * Math.sin(angle);
            } else {
                double angle = Math.PI * 2.0 * (i - 5) / 8.0;
                ux = 0.90 * Math.cos(angle);
                uy = 0.90 * Math.sin(angle);
            }
            double ox = beam.originX() + mouthR * (ux * side.x + uy * side2.x);
            double oy = beam.originY() + mouthR * (ux * side.y + uy * side2.y);
            double oz = beam.originZ() + mouthR * (ux * side.z + uy * side2.z);
            double dx = axis.x + tanHalf * (ux * side.x + uy * side2.x);
            double dy = axis.y + tanHalf * (ux * side.y + uy * side2.y);
            double dz = axis.z + tanHalf * (ux * side.z + uy * side2.z);
            double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (!(len > 1.0e-9)) {
                continue;
            }
            dx /= len;
            dy /= len;
            dz /= len;
            double axisDot = Math.max(1.0e-4, dx * axis.x + dy * axis.y + dz * axis.z);
            double maxDist = beam.range() / axisDot;
            if (probeRay(level, voxelGrid, ox, oy, oz, dx, dy, dz, maxDist, out)) {
                return true;
            }
        }
        // Robust conservative fallback for small 1x1 specular blocks / slabs / stairs
        // that can slip between the 13 probe rays: scan non-air chunk sections inside
        // the real cone volume (pure-air sections are skipped in O(1)).
        return scanConeForOpticalBlocks(beam, level);
    }

    private static boolean scanConeForOpticalBlocks(VolumetricBeam beam, ClientLevel level) {
        AABB bounds;
        try {
            bounds = BeamEntityOccluder.coneBounds(beam);
        } catch (Throwable ignored) {
            return false;
        }
        Vector3f axis = new Vector3f(beam.axis()).normalize();
        float tanHalf = beam.tanHalf();
        float aspect = Math.max(1.0f, beam.aspectY());
        double originX = beam.originX();
        double originY = beam.originY();
        double originZ = beam.originZ();
        double startOffset = beam.startOffset();
        double range = beam.range();
        int minSX = floorInt(bounds.minX) >> 4;
        int maxSX = floorInt(bounds.maxX) >> 4;
        int minSY = floorInt(bounds.minY) >> 4;
        int maxSY = floorInt(bounds.maxY) >> 4;
        int minSZ = floorInt(bounds.minZ) >> 4;
        int maxSZ = floorInt(bounds.maxZ) >> 4;
        int sectionBudget = 96;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int sx = minSX; sx <= maxSX && sectionBudget > 0; sx++) {
            for (int sz = minSZ; sz <= maxSZ && sectionBudget > 0; sz++) {
                LevelChunk chunk;
                try {
                    chunk = level.getChunk(sx, sz);
                } catch (Throwable ignored) {
                    continue;
                }
                if (chunk == null) {
                    continue;
                }
                for (int sy = minSY; sy <= maxSY && sectionBudget > 0; sy++) {
                    int index = level.getSectionIndexFromSectionY(sy);
                    LevelChunkSection[] sections = chunk.getSections();
                    if (index < 0 || index >= sections.length) {
                        continue;
                    }
                    LevelChunkSection section = sections[index];
                    if (section == null || section.hasOnlyAir()) {
                        continue;
                    }
                    // Coarse cone-vs-section cull (section half diagonal ~13.9).
                    double scx = sx * 16.0 + 8.0 - originX;
                    double scy = sy * 16.0 + 8.0 - originY;
                    double scz = sz * 16.0 + 8.0 - originZ;
                    double sax = scx * axis.x + scy * axis.y + scz * axis.z;
                    if (sax < -16.0 || sax > range + 16.0) {
                        continue;
                    }
                    double lx = scx - axis.x * sax;
                    double ly = scy - axis.y * sax;
                    double lz = scz - axis.z * sax;
                    double lat = Math.sqrt(lx * lx + ly * ly + lz * lz);
                    double allowed = tanHalf * Math.max(0.0, sax - startOffset) * aspect;
                    if (lat > allowed + 15.0) {
                        continue;
                    }
                    sectionBudget--;
                    PalettedContainer<BlockState> states = section.getStates();
                    int baseX = sx << 4;
                    int baseY = sy << 4;
                    int baseZ = sz << 4;
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            for (int x = 0; x < 16; x++) {
                                BlockState state = states.get(x, y, z);
                                if (state.isAir()) {
                                    continue;
                                }
                                if (!state.getFluidState().isEmpty()
                                        && state.getFluidState().is(FluidTags.WATER)) {
                                    return true;
                                }
                                if (BeamRefractionHelper.glassCode(state.getBlock()) != 0) {
                                    return true;
                                }
                                if (BeamRefractionHelper.specularProps(state.getBlock())
                                        .reflectivity() > 0.0f) {
                                    double cx = baseX + x + 0.5 - originX;
                                    double cy = baseY + y + 0.5 - originY;
                                    double cz = baseZ + z + 0.5 - originZ;
                                    double axial = cx * axis.x + cy * axis.y + cz * axis.z;
                                    if (axial < -1.5 || axial > range + 1.5) {
                                        continue;
                                    }
                                    double px = cx - axis.x * axial;
                                    double py = cy - axis.y * axial;
                                    double pz = cz - axis.z * axial;
                                    double lateral = Math.sqrt(px * px + py * py + pz * pz);
                                    double radius = tanHalf * Math.max(0.0, axial - startOffset)
                                            * aspect + 1.2;
                                    if (lateral <= radius) {
                                        return true;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return false;
    }

    private static boolean probeRay(ClientLevel level, GpuVoxelGrid voxelGrid,
                                    double ox, double oy, double oz,
                                    double dx, double dy, double dz,
                                    double maxDist, double[] microOut) {
        if (!(maxDist > 1.0e-4)) {
            return false;
        }
        int cellX = floorInt(ox + dx * 1.0e-6);
        int cellY = floorInt(oy + dy * 1.0e-6);
        int cellZ = floorInt(oz + dz * 1.0e-6);
        int code = blockCode(level, voxelGrid, cellX, cellY, cellZ);
        if (code == 19 || (code >= 2 && code <= 18)) {
            return true;
        }
        if (code == 1) {
            return specular(level, cellX, cellY, cellZ) > 0.0f;
        }
        int stepX = dx > 0.0 ? 1 : (dx < 0.0 ? -1 : 0);
        int stepY = dy > 0.0 ? 1 : (dy < 0.0 ? -1 : 0);
        int stepZ = dz > 0.0 ? 1 : (dz < 0.0 ? -1 : 0);
        double tDeltaX = dx != 0.0 ? Math.abs(1.0 / dx) : Double.POSITIVE_INFINITY;
        double tDeltaY = dy != 0.0 ? Math.abs(1.0 / dy) : Double.POSITIVE_INFINITY;
        double tDeltaZ = dz != 0.0 ? Math.abs(1.0 / dz) : Double.POSITIVE_INFINITY;
        double tMaxX = dx != 0.0
                ? ((dx > 0.0 ? cellX + 1.0 : (double) cellX) - ox) / dx
                : Double.POSITIVE_INFINITY;
        double tMaxY = dy != 0.0
                ? ((dy > 0.0 ? cellY + 1.0 : (double) cellY) - oy) / dy
                : Double.POSITIVE_INFINITY;
        double tMaxZ = dz != 0.0
                ? ((dz > 0.0 ? cellZ + 1.0 : (double) cellZ) - oz) / dz
                : Double.POSITIVE_INFINITY;
        double cellEnterT = 0.0;
        double entryNx = -dx;
        double entryNy = -dy;
        double entryNz = -dz;
        for (int step = 0; step < MAX_TRACE_STEPS; step++) {
            double tExitCell = Math.min(tMaxX, Math.min(tMaxY, tMaxZ));
            double limit = Math.min(tExitCell, maxDist);
            if (code >= 20) {
                if (intersectMicro(voxelGrid, code, cellX, cellY, cellZ,
                        ox, oy, oz, dx, dy, dz, cellEnterT, limit,
                        entryNx, entryNy, entryNz, microOut)) {
                    return specular(level, cellX, cellY, cellZ) > 0.0f;
                }
            }
            if (tExitCell >= maxDist) {
                return false;
            }
            int axis;
            int stepSign;
            if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
                axis = 0;
                cellX += stepX;
                tMaxX += tDeltaX;
                stepSign = stepX;
            } else if (tMaxY <= tMaxZ) {
                axis = 1;
                cellY += stepY;
                tMaxY += tDeltaY;
                stepSign = stepY;
            } else {
                axis = 2;
                cellZ += stepZ;
                tMaxZ += tDeltaZ;
                stepSign = stepZ;
            }
            double hx = axis == 0 ? -stepSign : 0.0;
            double hy = axis == 1 ? -stepSign : 0.0;
            double hz = axis == 2 ? -stepSign : 0.0;
            double nextT = tExitCell;
            code = blockCode(level, voxelGrid, cellX, cellY, cellZ);
            if (code == 19) {
                return true;
            }
            if (code >= 2 && code <= 18) {
                return true;
            }
            if (code == 1) {
                return specular(level, cellX, cellY, cellZ) > 0.0f;
            }
            if (code >= 20) {
                cellEnterT = nextT;
                entryNx = hx;
                entryNy = hy;
                entryNz = hz;
            }
        }
        return false;
    }

    /**
     * Trace one beam's Vogel-spiral ray bundle, appending volumetric capsules and terminal
     * surface spotlight splats for this frame.
     */
    public void traceBeam(VolumetricBeam beam, ClientLevel level, GpuVoxelGrid voxelGrid,
                          EntityModelShadowPass entityShadowPass, Vec3 eye) {
        if (beam == null || level == null || eye == null || voxelGrid == null) {
            return;
        }
        float brightness = beam.brightness();
        if (!(brightness > 0.0f) || !Float.isFinite(brightness)) {
            return;
        }
        eyeX = (float) eye.x;
        eyeY = (float) eye.y;
        eyeZ = (float) eye.z;

        if (level != cachedLevel) {
            beamCache.clear();
            cachedLevel = level;
        }
        int rayCountCfg = IrisAddonConfig.beamOpticalRays();
        float edgeSharpCfg = Math.max(0.30f, Math.min(0.92f, IrisAddonConfig.beamEdgeSharpness()));
        boolean surfEnabledCfg = IrisAddonConfig.beamSurfaceLightEnabled();
        long voxelGen = voxelGrid.modificationGeneration();
        AABB entityBounds = BeamEntityOccluder.coneBounds(beam).inflate(8.0);
        long entityHash = computeEntityPoseHash(level, entityBounds, beam.ignoreRootEntityId());
        long beamKey = computeBeamKey(beam, rayCountCfg, edgeSharpCfg, surfEnabledCfg);
        CachedBeamTrace cached = beamCache.get(beamKey);
        if (cached != null
                && cached.voxelGen == voxelGen
                && cached.entityHash == entityHash
                && (frameCounter - cached.lastTracedFrame) < CACHE_REFRESH_INTERVAL) {
            cached.lastUsedFrame = frameCounter;
            replayCached(cached);
            cacheHitsFrame++;
            return;
        }
        cacheMissesFrame++;
        int segStartIdx = segmentCount;
        int splatStartIdx = splatCount;

        TraceContext c = ctx;
        c.beam = beam;
        c.level = level;
        c.grid = voxelGrid;
        c.entities = entityShadowPass;
        c.axis = new Vector3f(beam.axis()).normalize();
        Vector3f[] basis = beam.basis();
        c.side = basis[0];
        c.side2 = basis[1];
        c.tanHalf = beam.tanHalf();
        c.startOffset = beam.startOffset();
        c.edgeSharpness = Math.max(0.30f, Math.min(0.92f, IrisAddonConfig.beamEdgeSharpness()));
        c.aspectY = Math.max(0.25f, beam.aspectY());
        c.totalRange = Math.max(1.0f, beam.totalRange());
        c.norm = beam.normOverride() > 0.01f
                ? beam.normOverride()
                : Math.max(0.45f, c.tanHalf * 2.5f + 0.35f);
        c.baseR = clamp01(beam.baseR());
        c.baseG = clamp01(beam.baseG());
        c.baseB = clamp01(beam.baseB());
        c.rayCount = IrisAddonConfig.beamOpticalRays();
        c.ignoreRoot = beam.ignoreRootEntityId();
        float intensity = INTENSITY_BASE * IrisAddonConfig.beamIntensity();
        c.globalScale = intensity * brightness / c.norm;
        c.beamBrightness = brightness;
        c.surfaceLightIntensity = IrisAddonConfig.beamSurfaceLightIntensity();
        c.surfaceLightEnabled = IrisAddonConfig.beamSurfaceLightEnabled();

        // Capture all real animated entity model triangles along the beam region.
        if (c.entities != null && IrisAddonConfig.beamEntityOcclusionEnabled()) {
            AABB bounds = BeamEntityOccluder.coneBounds(beam).inflate(8.0);
            c.entities.captureEntitiesForBounds(level, bounds, beam.originX(), beam.originY(),
                    beam.originZ(), c.ignoreRoot);
        }

        Vector3f axis = c.axis;
        Vector3f side = c.side;
        Vector3f side2 = c.side2;
        float tanHalf = c.tanHalf;
        double mouthR = Math.max(0.0, -c.startOffset) * tanHalf;
        int rayCount = c.rayCount;
        for (int i = 0; i < rayCount; i++) {
            if (segmentCount >= MAX_SEGMENTS) {
                break;
            }
            double rr = Math.sqrt((i + 0.5) / rayCount);
            double theta = i * GOLDEN_ANGLE;
            double ux = rr * Math.cos(theta);
            double uy = rr * Math.sin(theta);
            double rim = 1.0 - smoothstep01(c.edgeSharpness, 1.0, rr);
            double core = 0.76 + 0.24 * (1.0 - rr * rr);
            // Spec rayWeight = (rim*core)/K; we fold the K factor into the emitted energy
            // below so the continuous kernel sum stays partition-of-unity for every K.
            float weight = (float) (rim * core);
            double ox = beam.originX() + mouthR * (ux * side.x + uy * side2.x);
            double oy = beam.originY() + mouthR * (ux * side.y + uy * side2.y);
            double oz = beam.originZ() + mouthR * (ux * side.z + uy * side2.z);
            double dx = axis.x + tanHalf * (ux * side.x + uy * side2.x);
            double dy = axis.y + tanHalf * (ux * side.y + uy * side2.y);
            double dz = axis.z + tanHalf * (ux * side.z + uy * side2.z);
            double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (!(len > 1.0e-9)) {
                continue;
            }
            dx /= len;
            dy /= len;
            dz /= len;
            RayState st = new RayState();
            st.ox = ox;
            st.oy = oy;
            st.oz = oz;
            st.dx = dx;
            st.dy = dy;
            st.dz = dz;
            st.pathDist = 0.0;
            double axisDot = Math.max(1.0e-4, dx * axis.x + dy * axis.y + dz * axis.z);
            st.remainingRange = beam.range() / axisDot;
            st.r = c.baseR;
            st.g = c.baseG;
            st.b = c.baseB;
            st.energy = 1.0f;
            st.bounce = 0;
            st.inWater = false;
            st.inGlass = false;
            st.glassNx = 0.0f;
            st.glassNy = 0.0f;
            st.glassNz = 0.0f;
            st.hadGlassTir = false;
            st.glassTinted = false;
            st.rayIndex = i;
            st.weight = weight;
            st.freeStart = true;
            int startCode = blockCode(level, voxelGrid,
                    floorInt(ox + dx * 1.0e-6), floorInt(oy + dy * 1.0e-6),
                    floorInt(oz + dz * 1.0e-6));
            if (startCode == 19) {
                st.inWater = true;
            } else if (startCode >= 2 && startCode <= 18) {
                st.inGlass = true;
                if (startCode >= 3 && startCode <= 18) {
                    float[] dye = GLASS_DYES[startCode - 3];
                    st.r = dye[0];
                    st.g = dye[1];
                    st.b = dye[2];
                    st.glassTinted = true;
                }
            }
            c.currentRaySegments = 0;
            traceInitialState(c, st);
        }

        // Snapshot traced segments/splats in world-space for stationary beam reuse.
        int addedSegs = segmentCount - segStartIdx;
        int addedSplats = splatCount - splatStartIdx;
        if (beamCache.size() >= MAX_CACHED_BEAMS && !beamCache.containsKey(beamKey)) {
            beamCache.clear();
        }
        CachedBeamTrace store = cached != null ? cached : new CachedBeamTrace();
        store.voxelGen = voxelGen;
        store.entityHash = entityHash;
        store.lastTracedFrame = frameCounter;
        store.lastUsedFrame = frameCounter;
        store.segCount = addedSegs;
        store.splatCount = addedSplats;
        int segFloats = addedSegs * SEG_STRIDE;
        if (store.worldSegs == null || store.worldSegs.length < segFloats) {
            store.worldSegs = new float[Math.max(segFloats, 1)];
        }
        for (int i = 0; i < addedSegs; i++) {
            int src = (segStartIdx + i) * SEG_STRIDE;
            int dst = i * SEG_STRIDE;
            System.arraycopy(segments, src, store.worldSegs, dst, SEG_STRIDE);
            store.worldSegs[dst] += eyeX;
            store.worldSegs[dst + 1] += eyeY;
            store.worldSegs[dst + 2] += eyeZ;
            store.worldSegs[dst + 4] += eyeX;
            store.worldSegs[dst + 5] += eyeY;
            store.worldSegs[dst + 6] += eyeZ;
        }
        int splatFloats = addedSplats * SPLAT_STRIDE;
        if (store.worldSplats == null || store.worldSplats.length < splatFloats) {
            store.worldSplats = new float[Math.max(splatFloats, 1)];
        }
        for (int i = 0; i < addedSplats; i++) {
            int src = (splatStartIdx + i) * SPLAT_STRIDE;
            int dst = i * SPLAT_STRIDE;
            System.arraycopy(splats, src, store.worldSplats, dst, SPLAT_STRIDE);
            store.worldSplats[dst] += eyeX;
            store.worldSplats[dst + 1] += eyeY;
            store.worldSplats[dst + 2] += eyeZ;
        }
        beamCache.put(beamKey, store);
    }

    // ==================================================================
    // CPU ray tracer
    // ==================================================================

    private static final class TraceContext {
        VolumetricBeam beam;
        ClientLevel level;
        GpuVoxelGrid grid;
        EntityModelShadowPass entities;
        Vector3f axis;
        Vector3f side;
        Vector3f side2;
        float tanHalf;
        float startOffset;
        float edgeSharpness;
        float aspectY;
        float totalRange;
        float norm;
        float baseR;
        float baseG;
        float baseB;
        int rayCount;
        int ignoreRoot;
        float globalScale;
        float beamBrightness;
        float surfaceLightIntensity;
        boolean surfaceLightEnabled;
        int currentRaySegments;
    }

    private static final class RayState {
        double ox, oy, oz;
        double dx, dy, dz;
        double pathDist;
        double remainingRange;
        float r, g, b;
        float energy;
        int bounce;
        boolean inWater;
        boolean inGlass;
        float glassNx, glassNy, glassNz;
        boolean hadGlassTir;
        boolean glassTinted;
        int rayIndex;
        float weight;
        boolean freeStart;
    }

    private void traceInitialState(TraceContext c, RayState initial) {
        ArrayDeque<RayState> stack = new ArrayDeque<>();
        stack.addLast(initial);
        while (!stack.isEmpty()) {
            if (segmentCount >= MAX_SEGMENTS || c.currentRaySegments >= MAX_SEGMENTS_PER_RAY) {
                break;
            }
            RayState s = stack.pollLast();
            traceSingleState(c, s, stack);
        }
    }

    private void traceSingleState(TraceContext c, RayState s, ArrayDeque<RayState> stack) {
        double ox = s.ox;
        double oy = s.oy;
        double oz = s.oz;
        double dx = s.dx;
        double dy = s.dy;
        double dz = s.dz;
        double pathBase = s.pathDist;
        double rem = s.remainingRange;
        float cr = s.r;
        float cg = s.g;
        float cb = s.b;
        float energy = s.energy;
        int bounce = s.bounce;
        boolean inWater = s.inWater;
        boolean inGlass = s.inGlass;
        float glassNx = s.glassNx;
        float glassNy = s.glassNy;
        float glassNz = s.glassNz;
        boolean hadGlassTir = s.hadGlassTir;
        boolean glassTinted = s.glassTinted;
        if (!(rem > 1.0e-4)) {
            return;
        }
        int cellX = floorInt(ox + dx * 1.0e-6);
        int cellY = floorInt(oy + dy * 1.0e-6);
        int cellZ = floorInt(oz + dz * 1.0e-6);
        int code = blockCode(c.level, c.grid, cellX, cellY, cellZ);
        int stepX = dx > 0.0 ? 1 : (dx < 0.0 ? -1 : 0);
        int stepY = dy > 0.0 ? 1 : (dy < 0.0 ? -1 : 0);
        int stepZ = dz > 0.0 ? 1 : (dz < 0.0 ? -1 : 0);
        double tDeltaX = dx != 0.0 ? Math.abs(1.0 / dx) : Double.POSITIVE_INFINITY;
        double tDeltaY = dy != 0.0 ? Math.abs(1.0 / dy) : Double.POSITIVE_INFINITY;
        double tDeltaZ = dz != 0.0 ? Math.abs(1.0 / dz) : Double.POSITIVE_INFINITY;
        double tMaxX = dx != 0.0
                ? ((dx > 0.0 ? cellX + 1.0 : (double) cellX) - ox) / dx
                : Double.POSITIVE_INFINITY;
        double tMaxY = dy != 0.0
                ? ((dy > 0.0 ? cellY + 1.0 : (double) cellY) - oy) / dy
                : Double.POSITIVE_INFINITY;
        double tMaxZ = dz != 0.0
                ? ((dz > 0.0 ? cellZ + 1.0 : (double) cellZ) - oz) / dz
                : Double.POSITIVE_INFINITY;
        double cellEnterT = 0.0;
        double entryNx = -dx;
        double entryNy = -dy;
        double entryNz = -dz;
        double tEntity = Double.POSITIVE_INFINITY;
        if (c.entities != null && IrisAddonConfig.beamEntityOcclusionEnabled()) {
            tEntity = c.entities.intersectEntities(ox, oy, oz, dx, dy, dz, rem, c.ignoreRoot);
        }

        for (int step = 0; step < MAX_TRACE_STEPS; step++) {
            if (c.currentRaySegments >= MAX_SEGMENTS_PER_RAY || segmentCount >= MAX_SEGMENTS) {
                return;
            }
            double tExitCell = Math.min(tMaxX, Math.min(tMaxY, tMaxZ));
            double maxT = Math.min(rem, tEntity);
            if (cellEnterT > maxT + 1.0e-6) {
                if (bounce > 0) {
                    double stopT = Math.max(0.0, maxT);
                    emitSegment(c, ox, oy, oz, ox + dx * stopT, oy + dy * stopT, oz + dz * stopT,
                            pathBase, pathBase + stopT,
                            cr, cg, cb, energy, s.weight,
                            inWater, inGlass, s.freeStart, true);
                    c.currentRaySegments++;
                }
                return;
            }
            double limit = Math.min(tExitCell, maxT);
            if (code == 1) {
                if (cellEnterT <= maxT + 1.0e-6) {
                    double hid = Math.max(0.0, cellEnterT);
                    handleOpaqueHit(c, s, stack, ox, oy, oz, dx, dy, dz, hid,
                            entryNx, entryNy, entryNz, cellX, cellY, cellZ, code,
                            cr, cg, cb, energy, pathBase, bounce, inWater, inGlass,
                            glassNx, glassNy, glassNz, hadGlassTir, glassTinted);
                    return;
                }
            }
            if (code >= 20) {
                if (intersectMicro(c.grid, code, cellX, cellY, cellZ,
                        ox, oy, oz, dx, dy, dz, cellEnterT, limit,
                        entryNx, entryNy, entryNz, microOut)) {
                    double tHit = microOut[0];
                    handleOpaqueHit(c, s, stack, ox, oy, oz, dx, dy, dz, tHit,
                            microOut[1], microOut[2], microOut[3], cellX, cellY, cellZ, code,
                            cr, cg, cb, energy, pathBase, bounce, inWater, inGlass,
                            glassNx, glassNy, glassNz, hadGlassTir, glassTinted);
                    return;
                }
            }
            if (tExitCell >= maxT) {
                if (bounce > 0) {
                    double stopT = Math.max(0.0, maxT);
                    emitSegment(c, ox, oy, oz, ox + dx * stopT, oy + dy * stopT, oz + dz * stopT,
                            pathBase, pathBase + stopT,
                            cr, cg, cb, energy, s.weight,
                            inWater, inGlass, s.freeStart, true);
                    c.currentRaySegments++;
                }
                return;
            }
            double tNext = tExitCell;
            int axis;
            int stepSign;
            if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
                axis = 0;
                cellX += stepX;
                tMaxX += tDeltaX;
                stepSign = stepX;
            } else if (tMaxY <= tMaxZ) {
                axis = 1;
                cellY += stepY;
                tMaxY += tDeltaY;
                stepSign = stepY;
            } else {
                axis = 2;
                cellZ += stepZ;
                tMaxZ += tDeltaZ;
                stepSign = stepZ;
            }
            double nx = axis == 0 ? -stepSign : 0.0;
            double ny = axis == 1 ? -stepSign : 0.0;
            double nz = axis == 2 ? -stepSign : 0.0;
            double hx = ox + dx * tNext;
            double hy = oy + dy * tNext;
            double hz = oz + dz * tNext;
            int nextCode = blockCode(c.level, c.grid, cellX, cellY, cellZ);
            boolean nextWater = nextCode == 19;
            boolean nextGlass = nextCode >= 2 && nextCode <= 18;
            if (!nextWater && !nextGlass && nextCode != 0 && nextCode < 20) {
                // opaque code 1 handled next iteration (unreachable, kept defensive)
            }
            if (nextCode == 1) {
                handleOpaqueHit(c, s, stack, ox, oy, oz, dx, dy, dz, tNext,
                        nx, ny, nz, cellX, cellY, cellZ, nextCode,
                        cr, cg, cb, energy, pathBase, bounce, inWater, inGlass,
                        glassNx, glassNy, glassNz, hadGlassTir, glassTinted);
                return;
            }
            if (nextCode >= 20) {
                code = nextCode;
                cellEnterT = tNext;
                entryNx = nx;
                entryNy = ny;
                entryNz = nz;
                continue;
            }
            boolean mediumChange = (nextWater != inWater) || (nextGlass != inGlass);
            if (mediumChange) {
                double pathNext = pathBase + tNext;
                double rDist = tNext;
                double pHx = hx;
                double pHy = hy;
                double pHz = hz;
                // Snap water surface interfaces to the exact rendered fluid height.
                if (nextWater && !inWater && ny > 0.5) {
                    double surfT = waterSurfaceT(c.level, cellX, cellY, cellZ, oy, dy, tMaxY);
                    if (surfT > 0.0 && surfT >= tNext - 1.0e-6 && surfT <= tMaxY + 1.0e-6) {
                        rDist = surfT;
                        pHx = ox + dx * surfT;
                        pHy = oy + dy * surfT;
                        pHz = oz + dz * surfT;
                        pathNext = pathBase + surfT;
                    }
                } else if (inWater && !nextWater && ny < -0.5) {
                    // New cell is air above the water block we just left.
                    double surfT = waterSurfaceT(c.level, cellX, cellY - 1, cellZ, oy, dy, tNext);
                    if (surfT > 0.0 && surfT <= tNext + 1.0e-6) {
                        rDist = surfT;
                        pHx = ox + dx * surfT;
                        pHy = oy + dy * surfT;
                        pHz = oz + dz * surfT;
                        pathNext = pathBase + surfT;
                    }
                }
                if (bounce > 0) {
                    emitSegment(c, ox, oy, oz, pHx, pHy, pHz, pathBase, pathNext,
                            cr, cg, cb, energy, s.weight,
                            inWater, inGlass, s.freeStart, false);
                    c.currentRaySegments++;
                }
                if (bounce >= MAX_BOUNCES) {
                    return;
                }
                // Match GpuBeamOcclusionPass primary cut rule: straight-on AIR->GLASS (cosI >= 0.985)
                // stays on the 65,536-ray primary cone (bounce == 0) so straight windows keep full
                // Beacon coloring & crisp shadows, while still accumulating tint for downstream water/mirrors!
                double cosEntry = clamp(-(dx * nx + dy * ny + dz * nz), 0.0, 1.0);
                int nextBounce = bounce + 1;
                if (bounce == 0 && !inWater && !inGlass && nextGlass && cosEntry >= 0.985) {
                    nextBounce = 0;
                }
                boolean continueAfter = pushTransition(c, stack, s, dx, dy, dz,
                        nx, ny, nz, pHx, pHy, pHz, pathNext,
                        rem - rDist - 0.015, cr, cg, cb, energy, nextBounce,
                        inWater, inGlass, glassNx, glassNy, glassNz,
                        hadGlassTir, glassTinted, nextCode, nextWater, nextGlass);
                return;
            }
            if (inGlass && nextGlass && nextCode >= 3 && nextCode <= 18) {
                float[] dye = GLASS_DYES[nextCode - 3];
                float nr;
                float ng;
                float nb;
                if (!glassTinted) {
                    nr = dye[0];
                    ng = dye[1];
                    nb = dye[2];
                } else {
                    nr = 0.5f * (cr + dye[0]);
                    ng = 0.5f * (cg + dye[1]);
                    nb = 0.5f * (cb + dye[2]);
                }
                if (!glassTinted
                        || Math.abs(nr - cr) + Math.abs(ng - cg) + Math.abs(nb - cb) > 1.0e-4f) {
                    if (bounce > 0) {
                        emitSegment(c, ox, oy, oz, hx, hy, hz,
                                pathBase, pathBase + tNext,
                                cr, cg, cb, energy, s.weight,
                                inWater, inGlass, s.freeStart, false);
                        c.currentRaySegments++;
                    }
                    if (c.currentRaySegments >= MAX_SEGMENTS_PER_RAY
                            || segmentCount >= MAX_SEGMENTS) {
                        return;
                    }
                    RayState ns = makeState(hx + dx * 0.015, hy + dy * 0.015, hz + dz * 0.015,
                            dx, dy, dz, pathBase + tNext + 0.015, rem - tNext - 0.015,
                            nr, ng, nb, energy, bounce, inWater, inGlass,
                            glassNx, glassNy, glassNz, hadGlassTir, true,
                            s.rayIndex, s.weight, false);
                    stack.addLast(ns);
                    return;
                }
                cr = nr;
                cg = ng;
                cb = nb;
                glassTinted = true;
            }
            cellEnterT = tNext;
            entryNx = nx;
            entryNy = ny;
            entryNz = nz;
            code = nextCode;
        }
        // Max coarse steps exhausted: emit final range segment gracefully (secondary only).
        if (bounce > 0 && rem > 1.0e-4) {
            emitSegment(c, ox, oy, oz, ox + dx * rem, oy + dy * rem, oz + dz * rem,
                    pathBase, pathBase + rem,
                    cr, cg, cb, energy, s.weight,
                    inWater, inGlass, s.freeStart, true);
            c.currentRaySegments++;
        }
    }

    private void handleOpaqueHit(TraceContext c, RayState s, ArrayDeque<RayState> stack,
                                 double ox, double oy, double oz,
                                 double dx, double dy, double dz, double hitT,
                                 double nx, double ny, double nz,
                                 int cellX, int cellY, int cellZ, int code,
                                 float cr, float cg, float cb, float energy,
                                 double pathBase, int bounce, boolean inWater, boolean inGlass,
                                 float glassNx, float glassNy, float glassNz,
                                 boolean hadGlassTir, boolean glassTinted) {
        double nLen = Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (!(nLen > 1.0e-9)) {
            nx = -dx;
            ny = -dy;
            nz = -dz;
            nLen = 1.0;
        }
        nx /= nLen;
        ny /= nLen;
        nz /= nLen;
        if (nx * dx + ny * dy + nz * dz > 0.0) {
            nx = -nx;
            ny = -ny;
            nz = -nz;
        }
        double pHx = ox + dx * hitT;
        double pHy = oy + dy * hitT;
        double pHz = oz + dz * hitT;
        SpecularInfo spec = specularBlock(c.level, c.grid, cellX, cellY, cellZ);
        boolean canReflect = spec.reflectivity > 0.0f && bounce < MAX_BOUNCES && energy > 0.03f;
        double pathEnd = pathBase + hitT;
        if (bounce > 0) {
            emitSegment(c, ox, oy, oz, pHx, pHy, pHz, pathBase, pathEnd,
                    cr, cg, cb, energy, s.weight,
                    inWater, inGlass, s.freeStart, !canReflect);
            c.currentRaySegments++;
            if (!canReflect) {
                if (spec.reflectivity > 0.0f) {
                    emitSplat(c, pHx, pHy, pHz, nx, ny, nz, dx, dy, dz,
                            cr, cg, cb, energy * 0.55f, s.weight, inWater, pathEnd);
                } else {
                    emitSplat(c, pHx, pHy, pHz, nx, ny, nz, dx, dy, dz,
                            cr, cg, cb, energy, s.weight, inWater, pathEnd);
                }
                return;
            }
            // Moderate surface spotlight splat on the specular face (secondary bounces only;
            // primary cone already illuminates the face at full 65,536-ray resolution).
            emitSplat(c, pHx, pHy, pHz, nx, ny, nz, dx, dy, dz,
                    cr, cg, cb, energy * 0.55f, s.weight, inWater, pathEnd);
        } else if (!canReflect) {
            return;
        }
        if (c.currentRaySegments >= MAX_SEGMENTS_PER_RAY || segmentCount >= MAX_SEGMENTS) {
            return;
        }
        double rdx = dx - 2.0 * (dx * nx + dy * ny + dz * nz) * nx;
        double rdy = dy - 2.0 * (dx * nx + dy * ny + dz * nz) * ny;
        double rdz = dz - 2.0 * (dx * nx + dy * ny + dz * nz) * nz;
        double rLen = Math.sqrt(rdx * rdx + rdy * rdy + rdz * rdz);
        if (!(rLen > 1.0e-9)) {
            return;
        }
        rdx /= rLen;
        rdy /= rLen;
        rdz /= rLen;
        float nr = clamp01(cr * spec.tintR);
        float ng = clamp01(cg * spec.tintG);
        float nb = clamp01(cb * spec.tintB);
        if (inGlass) {
            RayState ns = makeState(pHx + rdx * 0.015, pHy + rdy * 0.015, pHz + rdz * 0.015,
                    rdx, rdy, rdz, pathEnd + 0.015, s.remainingRange - hitT - 0.015,
                    nr, ng, nb, energy * spec.reflectivity, bounce + 1,
                    inWater, true, glassNx, glassNy, glassNz, hadGlassTir, glassTinted,
                    s.rayIndex, s.weight, false);
            stack.addLast(ns);
        } else {
            RayState ns = makeState(pHx + rdx * 0.015, pHy + rdy * 0.015, pHz + rdz * 0.015,
                    rdx, rdy, rdz, pathEnd + 0.015, s.remainingRange - hitT - 0.015,
                    nr, ng, nb, energy * spec.reflectivity * 0.88f, bounce + 1,
                    inWater, false, 0.0f, 0.0f, 0.0f, false, glassTinted,
                    s.rayIndex, s.weight, false);
            stack.addLast(ns);
        }
    }

    /**
     * Push Snell/Fresnel/TIR successor state(s) for a medium transition. Returns true if
     * at least one continuation state was produced.
     */
    private boolean pushTransition(TraceContext c, ArrayDeque<RayState> stack, RayState s,
                                   double dx, double dy, double dz,
                                   double nx, double ny, double nz,
                                   double pHx, double pHy, double pHz, double pathNext,
                                   double newRemaining,
                                   float cr, float cg, float cb, float energy, int nextBounce,
                                   boolean inWater, boolean inGlass,
                                   float glassNx, float glassNy, float glassNz,
                                   boolean hadGlassTir, boolean glassTinted,
                                   int nextCode, boolean nextWater, boolean nextGlass) {
        if (!(newRemaining > 0.0) || nextBounce > MAX_BOUNCES) {
            return false;
        }
        double cosI = clamp(-(dx * nx + dy * ny + dz * nz), 0.0, 1.0);
        if (nextGlass && !inGlass) {
            // Air/water -> Glass (n = 1.50).
            double n1 = inWater ? IOR_WATER : IOR_AIR;
            double n2 = IOR_GLASS;
            double eta = n1 / n2;
            double sinT2 = eta * eta * (1.0 - cosI * cosI);
            if (sinT2 >= 1.0) {
                return false;
            }
            double cosT = Math.sqrt(Math.max(0.0, 1.0 - sinT2));
            double[] t = refract(dx, dy, dz, nx, ny, nz, eta, cosI, cosT);
            if (t == null) {
                return false;
            }
            double fresnel = fresnel(n1, n2, cosI, cosT);
            float nr = cr;
            float ng = cg;
            float nb = cb;
            boolean newTinted = glassTinted;
            if (nextCode >= 3 && nextCode <= 18) {
                float[] dye = GLASS_DYES[nextCode - 3];
                if (!glassTinted) {
                    nr = dye[0];
                    ng = dye[1];
                    nb = dye[2];
                } else {
                    nr = 0.5f * (cr + dye[0]);
                    ng = 0.5f * (cg + dye[1]);
                    nb = 0.5f * (cb + dye[2]);
                }
                newTinted = true;
            }
            // Internal glass ray: nudge strictly into the glass cell along -normal.
            RayState inside = makeState(
                    pHx - nx * 0.015, pHy - ny * 0.015, pHz - nz * 0.015,
                    t[0], t[1], t[2], pathNext + 0.015, newRemaining,
                    nr, ng, nb, (float) (energy * (1.0 - fresnel)), nextBounce,
                    false, true, (float) nx, (float) ny, (float) nz,
                    false, newTinted, s.rayIndex, s.weight, false);
            stack.addLast(inside);
            // Front-face Fresnel reflection (air side only): nudge strictly along +normal.
            double incidenceDeg = Math.toDegrees(Math.acos(clamp(cosI, 0.0, 1.0)));
            if (!inWater && incidenceDeg > 18.0 && energy * fresnel > 0.025) {
                double[] r = reflect(dx, dy, dz, nx, ny, nz);
                float reflEnergy = (float) (energy * clamp(fresnel * 1.15, 0.08, 0.55));
                RayState refl = makeState(
                        pHx + nx * 0.015, pHy + ny * 0.015, pHz + nz * 0.015,
                        r[0], r[1], r[2], pathNext + 0.015, newRemaining,
                        cr, cg, cb, reflEnergy, nextBounce,
                        false, false, 0.0f, 0.0f, 0.0f,
                        false, glassTinted, s.rayIndex, s.weight, false);
                stack.addLast(refl);
            }
            return true;
        }
        if (inGlass && nextWater) {
            // Glass -> Water (aquarium).
            double eta = IOR_GLASS / IOR_WATER;
            double sinT2 = eta * eta * (1.0 - cosI * cosI);
            if (sinT2 >= 1.0) {
                double[] r = reflect(dx, dy, dz, nx, ny, nz);
                RayState tir = makeState(
                        pHx + nx * 0.015, pHy + ny * 0.015, pHz + nz * 0.015,
                        r[0], r[1], r[2], pathNext + 0.015, newRemaining,
                        cr, cg, cb, energy * 0.95f, nextBounce,
                        inWater, true, glassNx, glassNy, glassNz,
                        true, glassTinted, s.rayIndex, s.weight, false);
                stack.addLast(tir);
                return true;
            }
            double cosT = Math.sqrt(Math.max(0.0, 1.0 - sinT2));
            double[] t = refract(dx, dy, dz, nx, ny, nz, eta, cosI, cosT);
            if (t == null) {
                return false;
            }
            double f = fresnel(IOR_GLASS, IOR_WATER, cosI, cosT);
            RayState underwater = makeState(
                    pHx + t[0] * 0.015, pHy + t[1] * 0.015, pHz + t[2] * 0.015,
                    t[0], t[1], t[2], pathNext + 0.015, newRemaining,
                    cr, cg, cb, energy * (float) Math.max(0.0, 1.0 - f), nextBounce,
                    true, false, 0.0f, 0.0f, 0.0f,
                    false, glassTinted, s.rayIndex, s.weight, false);
            stack.addLast(underwater);
            return true;
        }
        if (inGlass) {
            // Glass -> Air.
            double eta = IOR_GLASS / IOR_AIR;
            double sinT2 = eta * eta * (1.0 - cosI * cosI);
            if (sinT2 >= 1.0) {
                double[] r = reflect(dx, dy, dz, nx, ny, nz);
                // Nudge strictly inward along face normal `n` (never along grazing `r`!) so
                // 85-89 deg fiber-optic TIR rays NEVER slip out past a glass corner into air!
                RayState tir = makeState(
                        pHx + nx * 0.015, pHy + ny * 0.015, pHz + nz * 0.015,
                        r[0], r[1], r[2], pathNext + 0.015, newRemaining,
                        cr, cg, cb, energy * 0.95f, nextBounce,
                        inWater, true, glassNx, glassNy, glassNz,
                        true, glassTinted, s.rayIndex, s.weight, false);
                stack.addLast(tir);
                return true;
            }
            double cosT = Math.sqrt(Math.max(0.0, 1.0 - sinT2));
            double[] t = refract(dx, dy, dz, nx, ny, nz, eta, cosI, cosT);
            if (t == null) {
                return false;
            }
            double dotEntryExit = glassNx * (-nx) + glassNy * (-ny) + glassNz * (-nz);
            // Only disperse into a rainbow when exiting at a real prism angle (non-parallel exit,
            // or oblique exit cosI < 0.92 after TIR); straight-out optical fiber exits stay clean white!
            boolean nonParallel = Math.abs(dotEntryExit) < 0.5 || (hadGlassTir && cosI < 0.92);
            if (!nonParallel) {
                // If we entered straight-on glass at bounce==0, keep bounce==0 on parallel air exit
                // so straight windows never duplicate the 65,536-ray primary cone!
                int airBounce = (s.bounce == 0) ? 0 : nextBounce;
                RayState air = makeState(
                        pHx - nx * 0.015, pHy - ny * 0.015, pHz - nz * 0.015,
                        t[0], t[1], t[2], pathNext + 0.015, newRemaining,
                        cr, cg, cb, energy, airBounce,
                        false, false, 0.0f, 0.0f, 0.0f,
                        false, glassTinted, s.rayIndex, s.weight, false);
                stack.addLast(air);
                return true;
            }
            // Non-parallel prism exit always emits secondary rainbow dispersion (bounce >= 1).
            int prismBounce = Math.max(1, nextBounce);
            // Continuous rainbow prism dispersion (zero discrete 5-stripe banding!):
            // - narrow beams emit 11 finely spaced continuous wavelengths across [0, 1];
            // - wider beams assign every ray a unique golden-ratio continuous wavelength in [0, 1].
            boolean narrow = c.tanHalf < 0.12f || c.rayCount <= 64;
            if (narrow) {
                final int bandCount = 7;
                boolean any = false;
                for (int band = 0; band < bandCount; band++) {
                    double tSpec = (band + 0.5) / bandCount;
                    double ior = 1.42 + 0.16 * tSpec;
                    double sinT2b = ior * ior * (1.0 - cosI * cosI);
                    if (sinT2b >= 1.0) {
                        continue;
                    }
                    double cosTb = Math.sqrt(Math.max(0.0, 1.0 - sinT2b));
                    double[] tb = refract(dx, dy, dz, nx, ny, nz, ior, cosI, cosTb);
                    if (tb == null) {
                        continue;
                    }
                    float[] sc = continuousSpectrum(tSpec);
                    RayState ray = makeState(
                            pHx + tb[0] * 0.015, pHy + tb[1] * 0.015, pHz + tb[2] * 0.015,
                            tb[0], tb[1], tb[2], pathNext + 0.015, newRemaining,
                            clamp01(cr * sc[0]), clamp01(cg * sc[1]), clamp01(cb * sc[2]),
                            energy * (1.85f / bandCount), prismBounce,
                            false, false, 0.0f, 0.0f, 0.0f,
                            false, glassTinted, s.rayIndex, s.weight, false);
                    stack.addLast(ray);
                    any = true;
                }
                return any;
            }
            double tSpec = ((s.rayIndex + 0.5) * 0.6180339887498949) % 1.0;
            double ior = 1.42 + 0.16 * tSpec;
            double sinT2b = ior * ior * (1.0 - cosI * cosI);
            if (sinT2b >= 1.0) {
                return false;
            }
            double cosTb = Math.sqrt(Math.max(0.0, 1.0 - sinT2b));
            double[] tb = refract(dx, dy, dz, nx, ny, nz, ior, cosI, cosTb);
            if (tb == null) {
                return false;
            }
            float[] sc = continuousSpectrum(tSpec);
            RayState ray = makeState(
                    pHx + tb[0] * 0.015, pHy + tb[1] * 0.015, pHz + tb[2] * 0.015,
                    tb[0], tb[1], tb[2], pathNext + 0.015, newRemaining,
                    clamp01(cr * sc[0]), clamp01(cg * sc[1]), clamp01(cb * sc[2]),
                    energy * SPECTRAL_STRATIFIED_ENERGY, prismBounce,
                    false, false, 0.0f, 0.0f, 0.0f,
                    false, glassTinted, s.rayIndex, s.weight, false);
            stack.addLast(ray);
            return true;
        }
        if (nextWater) {
            // Air -> Water.
            double eta = IOR_AIR / IOR_WATER;
            double sinT2 = eta * eta * (1.0 - cosI * cosI);
            if (sinT2 >= 1.0) {
                return false;
            }
            double cosT = Math.sqrt(Math.max(0.0, 1.0 - sinT2));
            double[] t = refract(dx, dy, dz, nx, ny, nz, eta, cosI, cosT);
            if (t == null) {
                return false;
            }
            double f = fresnel(IOR_AIR, IOR_WATER, cosI, cosT);
            RayState underwater = makeState(
                    pHx + t[0] * 0.015, pHy + t[1] * 0.015, pHz + t[2] * 0.015,
                    t[0], t[1], t[2], pathNext + 0.015, newRemaining,
                    cr, cg, cb, energy * (float) Math.max(0.0, 1.0 - f), nextBounce,
                    true, false, 0.0f, 0.0f, 0.0f,
                    false, glassTinted, s.rayIndex, s.weight, false);
            stack.addLast(underwater);
            if (f > 0.035 && energy * f > 0.025) {
                double[] r = reflect(dx, dy, dz, nx, ny, nz);
                float reflEnergy = (float) (energy * clamp(f * 1.15, 0.06, 0.55));
                RayState refl = makeState(
                        pHx + r[0] * 0.015, pHy + r[1] * 0.015, pHz + r[2] * 0.015,
                        r[0], r[1], r[2], pathNext + 0.015, newRemaining,
                        cr, cg, cb, reflEnergy, nextBounce,
                        false, false, 0.0f, 0.0f, 0.0f,
                        false, glassTinted, s.rayIndex, s.weight, false);
                stack.addLast(refl);
            }
            return true;
        }
        if (inWater) {
            // Water -> Air.
            double eta = IOR_WATER / IOR_AIR;
            double sinT2 = eta * eta * (1.0 - cosI * cosI);
            if (sinT2 >= 1.0) {
                double[] r = reflect(dx, dy, dz, nx, ny, nz);
                RayState tir = makeState(
                        pHx + r[0] * 0.015, pHy + r[1] * 0.015, pHz + r[2] * 0.015,
                        r[0], r[1], r[2], pathNext + 0.015, newRemaining,
                        cr, cg, cb, energy * 0.88f, nextBounce,
                        true, false, 0.0f, 0.0f, 0.0f,
                        false, glassTinted, s.rayIndex, s.weight, false);
                stack.addLast(tir);
                return true;
            }
            double cosT = Math.sqrt(Math.max(0.0, 1.0 - sinT2));
            double[] t = refract(dx, dy, dz, nx, ny, nz, eta, cosI, cosT);
            if (t == null) {
                return false;
            }
            double f = fresnel(IOR_WATER, IOR_AIR, cosI, cosT);
            RayState air = makeState(
                    pHx + t[0] * 0.015, pHy + t[1] * 0.015, pHz + t[2] * 0.015,
                    t[0], t[1], t[2], pathNext + 0.015, newRemaining,
                    cr, cg, cb, energy * (float) Math.max(0.0, 1.0 - f), nextBounce,
                    false, false, 0.0f, 0.0f, 0.0f,
                    false, glassTinted, s.rayIndex, s.weight, false);
            stack.addLast(air);
            return true;
        }
        return false;
    }

    private static RayState makeState(double ox, double oy, double oz,
                                      double dx, double dy, double dz,
                                      double pathDist, double remainingRange,
                                      float r, float g, float b, float energy, int bounce,
                                      boolean inWater, boolean inGlass,
                                      float glassNx, float glassNy, float glassNz,
                                      boolean hadGlassTir, boolean glassTinted,
                                      int rayIndex, float weight, boolean freeStart) {
        RayState st = new RayState();
        st.ox = ox;
        st.oy = oy;
        st.oz = oz;
        st.dx = dx;
        st.dy = dy;
        st.dz = dz;
        st.pathDist = pathDist;
        st.remainingRange = Math.max(0.0, remainingRange);
        st.r = r;
        st.g = g;
        st.b = b;
        st.energy = energy;
        st.bounce = bounce;
        st.inWater = inWater;
        st.inGlass = inGlass;
        st.glassNx = glassNx;
        st.glassNy = glassNy;
        st.glassNz = glassNz;
        st.hadGlassTir = hadGlassTir;
        st.glassTinted = glassTinted;
        st.rayIndex = rayIndex;
        st.weight = weight;
        st.freeStart = freeStart;
        return st;
    }

    // ------------------------------------------------------------------
    // Segment / splat emission
    // ------------------------------------------------------------------

    private float capsuleRadius(TraceContext c, double pathDist) {
        float coneR = Math.max(0.16f, c.tanHalf * (float) (pathDist - c.startOffset));
        float spacing = coneR / (float) Math.sqrt(Math.max(1, c.rayCount));
        return Math.max(0.11f, 2.45f * spacing);
    }

    private float spreadNorm(TraceContext c, double pathDist, float tanHalf, float startOffset) {
        float coneR = Math.max(0.16f, tanHalf * (float) (pathDist - startOffset));
        float effR = coneR * (float) Math.sqrt(Math.max(0.25f, c.aspectY));
        return 1.0f / Math.max(0.85f, 0.55f + effR * 0.55f);
    }

    private void emitSegment(TraceContext c,
                             double ax, double ay, double az, double bx, double by, double bz,
                             double pathStart, double pathEnd,
                             float cr, float cg, float cb, float energy, float weight,
                             boolean inWater, boolean inGlass,
                             boolean freeStart, boolean freeEnd) {
        if (segmentCount >= MAX_SEGMENTS) {
            return;
        }
        double lenSq = (bx - ax) * (bx - ax) + (by - ay) * (by - ay) + (bz - az) * (bz - az);
        if (!(lenSq > 1.0e-10)) {
            return;
        }
        float spreadNorm = spreadNorm(c, 0.5 * (pathStart + pathEnd),
                c.tanHalf, c.startOffset);
        float rCap0 = capsuleRadius(c, pathStart);
        float rCap1 = capsuleRadius(c, pathEnd);
        float scale = energy * weight * c.globalScale * spreadNorm / KERNEL_NORM;
        float rr = clamp01(cr);
        float gg = clamp01(cg);
        float bb = clamp01(cb);
        int o = segmentCount * SEG_STRIDE;
        segments[o] = (float) (ax - eyeX);
        segments[o + 1] = (float) (ay - eyeY);
        segments[o + 2] = (float) (az - eyeZ);
        segments[o + 3] = rCap0;
        segments[o + 4] = (float) (bx - eyeX);
        segments[o + 5] = (float) (by - eyeY);
        segments[o + 6] = (float) (bz - eyeZ);
        segments[o + 7] = rCap1;
        segments[o + 8] = rr;
        segments[o + 9] = gg;
        segments[o + 10] = bb;
        segments[o + 11] = scale;
        segments[o + 12] = clamp01((float) (pathStart / c.totalRange));
        segments[o + 13] = clamp01((float) (pathEnd / c.totalRange));
        int flags = (inWater ? 1 : 0) | (inGlass ? 2 : 0)
                | (freeStart ? 4 : 0) | (freeEnd ? 8 : 0);
        segments[o + 14] = (float) flags;
        segments[o + 15] = (float) pathStart;
        segmentCount++;
    }

    private void emitSplat(TraceContext c, double pHx, double pHy, double pHz,
                           double nx, double ny, double nz,
                           double dx, double dy, double dz,
                           float cr, float cg, float cb, float energy, float weight,
                           boolean inWater, double pathEnd) {
        if (!c.surfaceLightEnabled || splatCount >= MAX_SPLATS) {
            return;
        }
        int normalIndex = normalIndex(nx, ny, nz);
        double cosI = clamp(-(dx * nx + dy * ny + dz * nz), 0.0, 1.0);
        float ndotl = (float) Math.max(0.05, cosI);
        float uSurf = clamp01((float) (pathEnd / c.totalRange));
        double atten = (1.0 - uSurf) / (1.0 + 0.0016 * pathEnd * pathEnd);
        float coneR = Math.max(0.16f, c.tanHalf * (float) (pathEnd - c.startOffset));
        float spacing = coneR / (float) Math.sqrt(Math.max(1, c.rayCount));
        float splatRadius = Math.max(0.14f, 2.35f * spacing);
        float scale = energy * weight * c.beamBrightness
                * ndotl * (float) atten / SPLAT_NORM;
        if (scale <= 0.0f) {
            return;
        }
        int o = splatCount * SPLAT_STRIDE;
        splats[o] = (float) (pHx - eyeX);
        splats[o + 1] = (float) (pHy - eyeY);
        splats[o + 2] = (float) (pHz - eyeZ);
        splats[o + 3] = splatRadius;
        splats[o + 4] = clamp01(cr) * scale;
        splats[o + 5] = clamp01(cg) * scale;
        splats[o + 6] = clamp01(cb) * scale;
        int enc = (normalIndex & 7) | (inWater ? 8 : 0);
        splats[o + 7] = (float) enc;
        splatCount++;
        debugAllSplats++;
        if (inWater) {
            debugWaterSplats++;
        }
    }

    private static int normalIndex(double nx, double ny, double nz) {
        double ax = Math.abs(nx);
        double ay = Math.abs(ny);
        double az = Math.abs(nz);
        if (ax >= ay && ax >= az) {
            return nx >= 0.0 ? 0 : 1;
        }
        if (ay >= az) {
            return ny >= 0.0 ? 2 : 3;
        }
        return nz >= 0.0 ? 4 : 5;
    }

    // ==================================================================
    // CPU block / micro-voxel helpers
    // ==================================================================

    private static int blockCode(ClientLevel level, GpuVoxelGrid grid,
                                 int x, int y, int z) {
        if (grid != null) {
            return grid.blockCodeAt(level, x, y, z);
        }
        return 0;
    }

    private SpecularInfo specularBlock(ClientLevel level, GpuVoxelGrid grid,
                                       int x, int y, int z) {
        try {
            BlockState state = level.getBlockState(tracePosSet(x, y, z));
            return specularInfo(BeamRefractionHelper.specularProps(state.getBlock()));
        } catch (Throwable ignored) {
            return SpecularInfo.NONE;
        }
    }

    private final BlockPos.MutableBlockPos scratchPos = new BlockPos.MutableBlockPos();

    private BlockPos.MutableBlockPos tracePosSet(int x, int y, int z) {
        scratchPos.set(x, y, z);
        return scratchPos;
    }

    private static float specular(ClientLevel level, int x, int y, int z) {
        try {
            BlockPos pos = new BlockPos(x, y, z);
            BlockState state = level.getBlockState(pos);
            return BeamRefractionHelper.specularProps(state.getBlock()).reflectivity();
        } catch (Throwable ignored) {
            return 0.0f;
        }
    }

    private static final class SpecularInfo {
        static final SpecularInfo NONE = new SpecularInfo(0.0f, 1.0f, 1.0f, 1.0f);
        final float reflectivity;
        final float tintR;
        final float tintG;
        final float tintB;

        SpecularInfo(float reflectivity, float tintR, float tintG, float tintB) {
            this.reflectivity = reflectivity;
            this.tintR = tintR;
            this.tintG = tintG;
            this.tintB = tintB;
        }
    }

    private static SpecularInfo specularInfo(BeamRefractionHelper.SpecularProps props) {
        if (props == null) {
            return SpecularInfo.NONE;
        }
        return new SpecularInfo(props.reflectivity(), props.tintR(), props.tintG(), props.tintB());
    }

    private static boolean intersectMicro(GpuVoxelGrid grid, int code,
                                          int cellX, int cellY, int cellZ,
                                          double ox, double oy, double oz,
                                          double dx, double dy, double dz,
                                          double tStart, double tEnd,
                                          double entryNx, double entryNy, double entryNz,
                                          double[] out) {
        if (grid == null || !(tEnd >= tStart - 1.0e-6)) {
            return false;
        }
        double eps = 1.0e-3;
        double tt = tStart + eps;
        double lx = (ox + dx * tt - cellX) * 16.0;
        double ly = (oy + dy * tt - cellY) * 16.0;
        double lz = (oz + dz * tt - cellZ) * 16.0;
        if (lx < 0.0) lx = 0.0001;
        if (ly < 0.0) ly = 0.0001;
        if (lz < 0.0) lz = 0.0001;
        if (lx > 15.9999) lx = 15.9999;
        if (ly > 15.9999) ly = 15.9999;
        if (lz > 15.9999) lz = 15.9999;
        int mx = Math.max(0, Math.min(15, (int) Math.floor(lx)));
        int my = Math.max(0, Math.min(15, (int) Math.floor(ly)));
        int mz = Math.max(0, Math.min(15, (int) Math.floor(lz)));
        int stepX = dx > 0.0 ? 1 : (dx < 0.0 ? -1 : 0);
        int stepY = dy > 0.0 ? 1 : (dy < 0.0 ? -1 : 0);
        int stepZ = dz > 0.0 ? 1 : (dz < 0.0 ? -1 : 0);
        double vx = dx * 16.0;
        double vy = dy * 16.0;
        double vz = dz * 16.0;
        double tDeltaX = Math.abs(vx) > 1.0e-12 ? Math.abs(1.0 / vx) : Double.POSITIVE_INFINITY;
        double tDeltaY = Math.abs(vy) > 1.0e-12 ? Math.abs(1.0 / vy) : Double.POSITIVE_INFINITY;
        double tDeltaZ = Math.abs(vz) > 1.0e-12 ? Math.abs(1.0 / vz) : Double.POSITIVE_INFINITY;
        double tMaxX = Math.abs(vx) > 1.0e-12
                ? (((vx > 0.0) ? (mx + 1.0) : (double) mx) - lx) / vx
                : Double.POSITIVE_INFINITY;
        double tMaxY = Math.abs(vy) > 1.0e-12
                ? (((vy > 0.0) ? (my + 1.0) : (double) my) - ly) / vy
                : Double.POSITIVE_INFINITY;
        double tMaxZ = Math.abs(vz) > 1.0e-12
                ? (((vz > 0.0) ? (mz + 1.0) : (double) mz) - lz) / vz
                : Double.POSITIVE_INFINITY;
        double tCur = tt;
        boolean first = true;
        int lastAxis = -1;
        int lastStep = 0;
        for (int step = 0; step < MAX_MICRO_STEPS; step++) {
            if (mx < 0 || mx > 15 || my < 0 || my > 15 || mz < 0 || mz > 15) {
                return false;
            }
            if (grid.isMicroVoxelSolid(code, mx, my, mz)) {
                double hitT;
                if (first) {
                    hitT = tStart;
                } else {
                    hitT = tCur;
                }
                if (hitT <= tEnd + 1.0e-6) {
                    out[0] = hitT;
                    if (first) {
                        out[1] = entryNx;
                        out[2] = entryNy;
                        out[3] = entryNz;
                    } else {
                        double nx = 0.0;
                        double ny = 0.0;
                        double nz = 0.0;
                        if (lastAxis == 0) nx = -lastStep;
                        else if (lastAxis == 1) ny = -lastStep;
                        else if (lastAxis == 2) nz = -lastStep;
                        out[1] = nx;
                        out[2] = ny;
                        out[3] = nz;
                    }
                    return true;
                }
                return false;
            }
            double tNext;
            int axis;
            int stepSign;
            if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
                axis = 0;
                stepSign = stepX;
                tNext = tMaxX;
                tMaxX += tDeltaX;
                mx += stepX;
            } else if (tMaxY <= tMaxZ) {
                axis = 1;
                stepSign = stepY;
                tNext = tMaxY;
                tMaxY += tDeltaY;
                my += stepY;
            } else {
                axis = 2;
                stepSign = stepZ;
                tNext = tMaxZ;
                tMaxZ += tDeltaZ;
                mz += stepZ;
            }
            if (!Double.isFinite(tNext)) {
                return false;
            }
            tCur += tNext;
            if (tCur > tEnd + 1.0e-6) {
                return false;
            }
            lastAxis = axis;
            lastStep = stepSign;
            first = false;
        }
        return false;
    }

    private static double waterSurfaceT(ClientLevel level, int x, int y, int z,
                                        double oy, double dy, double maxT) {
        if (Math.abs(dy) < 1.0e-9) {
            return -1.0;
        }
        try {
            BlockState state = level.getBlockState(new BlockPos(x, y, z));
            float fluidHeight = state.getFluidState().getOwnHeight();
            if (!(fluidHeight > 0.0f) || !Float.isFinite(fluidHeight)) {
                return -1.0;
            }
            fluidHeight = Math.max(0.125f, Math.min(1.0f, fluidHeight));
            double targetY = y + fluidHeight;
            double t = (targetY - oy) / dy;
            if (t > 0.0 && t <= maxT + 1.0e-6) {
                return t;
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return -1.0;
    }

    // ------------------------------------------------------------------
    // Small math helpers
    // ------------------------------------------------------------------

    private static float[] continuousSpectrum(double t) {
        double scaled = clamp(t, 0.0, 1.0) * (SPECTRAL_COLORS.length - 1);
        int i0 = Math.min(SPECTRAL_COLORS.length - 2, Math.max(0, (int) Math.floor(scaled)));
        float f = (float) (scaled - i0);
        float[] a = SPECTRAL_COLORS[i0];
        float[] b = SPECTRAL_COLORS[i0 + 1];
        return new float[]{
                a[0] + (b[0] - a[0]) * f,
                a[1] + (b[1] - a[1]) * f,
                a[2] + (b[2] - a[2]) * f
        };
    }

    private static double[] reflect(double dx, double dy, double dz,
                                    double nx, double ny, double nz) {
        double d = dx * nx + dy * ny + dz * nz;
        return new double[]{dx - 2.0 * d * nx, dy - 2.0 * d * ny, dz - 2.0 * d * nz};
    }

    private static double[] refract(double dx, double dy, double dz,
                                    double nx, double ny, double nz,
                                    double eta, double cosI, double cosT) {
        double k = eta * cosI - cosT;
        double tx = eta * dx + k * nx;
        double ty = eta * dy + k * ny;
        double tz = eta * dz + k * nz;
        double len = Math.sqrt(tx * tx + ty * ty + tz * tz);
        if (!(len > 1.0e-9)) {
            return null;
        }
        tx /= len;
        ty /= len;
        tz /= len;
        if (!Double.isFinite(tx) || !Double.isFinite(ty) || !Double.isFinite(tz)) {
            return null;
        }
        return new double[]{tx, ty, tz};
    }

    private static double fresnel(double n1, double n2, double cosI, double cosT) {
        double rsDenom = n1 * cosI + n2 * cosT;
        double rpDenom = n2 * cosI + n1 * cosT;
        double rs = (n1 * cosI - n2 * cosT) / Math.max(rsDenom, 1.0e-9);
        double rp = (n2 * cosI - n1 * cosT) / Math.max(rpDenom, 1.0e-9);
        double f = 0.5 * (rs * rs + rp * rp);
        if (!Double.isFinite(f)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, f));
    }

    private static double smoothstep01(double edge0, double edge1, double x) {
        if (edge1 <= edge0) {
            return x < edge0 ? 0.0 : 1.0;
        }
        double t = Math.max(0.0, Math.min(1.0, (x - edge0) / (edge1 - edge0)));
        return t * t * (3.0 - 2.0 * t);
    }

    private static float clamp01(float value) {
        if (!(value > 0.0f)) {
            return 0.0f;
        }
        return Math.min(1.0f, value);
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int floorInt(double value) {
        int truncated = (int) value;
        return value < truncated ? truncated - 1 : truncated;
    }

    // ==================================================================
    // GPU renderer
    // ==================================================================

    public boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        if (failed) {
            return false;
        }
        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            programCapsule = linkProgram("mcoo_dyn_capsule",
                    CAPSULE_VERTEX_SHADER, CAPSULE_FRAGMENT_SHADER);
            programSurface = linkProgram("mcoo_dyn_surface",
                    SURFACE_VERTEX_SHADER, SURFACE_FRAGMENT_SHADER);
            programComposite = linkProgram("mcoo_dyn_composite",
                    COMPOSITE_VERTEX_SHADER, COMPOSITE_FRAGMENT_SHADER);

            uCapSegData = GlStateManager._glGetUniformLocation(programCapsule, "uSegData");
            uCapViewProj = GlStateManager._glGetUniformLocation(programCapsule, "uViewProj");
            uCapSceneDepth = GlStateManager._glGetUniformLocation(programCapsule, "uSceneDepth");
            uCapFullDepth = GlStateManager._glGetUniformLocation(programCapsule, "uFullDepth");
            uCapVoxelTex = GlStateManager._glGetUniformLocation(programCapsule, "uVoxelTex");
            uCapTexelBase = GlStateManager._glGetUniformLocation(programCapsule, "uTexelBase");
            uCapCamMinusVoxelMin = GlStateManager._glGetUniformLocation(programCapsule, "uCamMinusVoxelMin");
            uCapVoxelSize = GlStateManager._glGetUniformLocation(programCapsule, "uVoxelSize");
            uCapHasVoxelGrid = GlStateManager._glGetUniformLocation(programCapsule, "uHasVoxelGrid");
            uCapResolution = GlStateManager._glGetUniformLocation(programCapsule, "uResolution");
            uCapReverseZ = GlStateManager._glGetUniformLocation(programCapsule, "uReverseZ");
            uCapInvProj = GlStateManager._glGetUniformLocation(programCapsule, "uInvProj");
            uCapInvView = GlStateManager._glGetUniformLocation(programCapsule, "uInvView");
            uCapTime = GlStateManager._glGetUniformLocation(programCapsule, "uTime");
            uCapWaterScatterBoost = GlStateManager._glGetUniformLocation(programCapsule, "uWaterScatterBoost");
            uCapCamWorld = GlStateManager._glGetUniformLocation(programCapsule, "uCamWorld");

            uSurfSplatData = GlStateManager._glGetUniformLocation(programSurface, "uSplatData");
            uSurfViewProj = GlStateManager._glGetUniformLocation(programSurface, "uViewProj");
            uSurfSceneDepth = GlStateManager._glGetUniformLocation(programSurface, "uSceneDepth");
            uSurfFullDepth = GlStateManager._glGetUniformLocation(programSurface, "uFullDepth");
            uSurfVoxelTex = GlStateManager._glGetUniformLocation(programSurface, "uVoxelTex");
            uSurfTexelBase = GlStateManager._glGetUniformLocation(programSurface, "uTexelBase");
            uSurfCamMinusVoxelMin = GlStateManager._glGetUniformLocation(programSurface, "uCamMinusVoxelMin");
            uSurfVoxelSize = GlStateManager._glGetUniformLocation(programSurface, "uVoxelSize");
            uSurfHasVoxelGrid = GlStateManager._glGetUniformLocation(programSurface, "uHasVoxelGrid");
            uSurfResolution = GlStateManager._glGetUniformLocation(programSurface, "uResolution");
            uSurfReverseZ = GlStateManager._glGetUniformLocation(programSurface, "uReverseZ");
            uSurfInvProj = GlStateManager._glGetUniformLocation(programSurface, "uInvProj");
            uSurfInvView = GlStateManager._glGetUniformLocation(programSurface, "uInvView");
            uSurfTime = GlStateManager._glGetUniformLocation(programSurface, "uTime");
            uSurfCamWorld = GlStateManager._glGetUniformLocation(programSurface, "uCamWorld");

            uCompRadianceTex = GlStateManager._glGetUniformLocation(programComposite, "uRadianceTex");
            uCompSurfaceLitTex = GlStateManager._glGetUniformLocation(programComposite, "uSurfaceLitTex");
            uCompSceneColor = GlStateManager._glGetUniformLocation(programComposite, "uSceneColor");
            uCompSceneDepth = GlStateManager._glGetUniformLocation(programComposite, "uSceneDepth");
            uCompInvProj = GlStateManager._glGetUniformLocation(programComposite, "uInvProj");
            uCompReverseZ = GlStateManager._glGetUniformLocation(programComposite, "uReverseZ");
            uCompResolution = GlStateManager._glGetUniformLocation(programComposite, "uResolution");
            uCompHalfRes = GlStateManager._glGetUniformLocation(programComposite, "uHalfRes");
            uCompMaxOpacity = GlStateManager._glGetUniformLocation(programComposite, "uMaxOpacity");
            uCompFogColor = GlStateManager._glGetUniformLocation(programComposite, "uFogColor");
            uCompSurfaceLightEnabled = GlStateManager._glGetUniformLocation(programComposite, "uSurfaceLightEnabled");
            uCompSurfaceLightIntensity = GlStateManager._glGetUniformLocation(programComposite, "uSurfaceLightIntensity");

            if (programCapsule <= 0 || programSurface <= 0 || programComposite <= 0
                    || uCapSegData < 0 || uCapViewProj < 0 || uCapSceneDepth < 0
                    || uCapFullDepth < 0 || uCapVoxelTex < 0 || uCapTexelBase < 0
                    || uCapCamMinusVoxelMin < 0 || uCapVoxelSize < 0 || uCapHasVoxelGrid < 0
                    || uCapResolution < 0 || uCapReverseZ < 0 || uCapInvProj < 0
                    || uCapInvView < 0 || uCapTime < 0 || uCapWaterScatterBoost < 0
                    || uCapCamWorld < 0
                    || uSurfSplatData < 0 || uSurfViewProj < 0 || uSurfSceneDepth < 0
                    || uSurfFullDepth < 0 || uSurfVoxelTex < 0 || uSurfTexelBase < 0
                    || uSurfCamMinusVoxelMin < 0 || uSurfVoxelSize < 0 || uSurfHasVoxelGrid < 0
                    || uSurfResolution < 0 || uSurfReverseZ < 0 || uSurfInvProj < 0
                    || uSurfInvView < 0 || uSurfTime < 0 || uSurfCamWorld < 0
                    || uCompRadianceTex < 0 || uCompSurfaceLitTex < 0 || uCompSceneColor < 0
                    || uCompSceneDepth < 0 || uCompInvProj < 0 || uCompReverseZ < 0
                    || uCompResolution < 0 || uCompHalfRes < 0 || uCompMaxOpacity < 0
                    || uCompFogColor < 0 || uCompSurfaceLightEnabled < 0
                    || uCompSurfaceLightIntensity < 0) {
                throw new IllegalStateException("dynamic optical shader uniform missing");
            }

            // Unit box geometry (outward CCW winding, 36 vertices).
            FloatBuffer box = buildUnitBox();
            vboBox = GlStateManager._glGenBuffers();
            vaoBox = GlStateManager._glGenVertexArrays();
            vaoEmpty = GlStateManager._glGenVertexArrays();
            if (vaoBox <= 0 || vboBox <= 0 || vaoEmpty <= 0) {
                throw new IllegalStateException("dynamic optical VAO/VBO creation failed");
            }
            GlStateManager._glBindVertexArray(vaoBox);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vboBox);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, box, GL15.GL_STATIC_DRAW);
            GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false, 3 * Float.BYTES, 0L);
            GlStateManager._enableVertexAttribArray(0);
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);

            segTex = createDataTexture("mcoo_dyn_seg", SEG_TEX_W, SEG_TEX_H);
            splatTex = createDataTexture("mcoo_dyn_splat", SPLAT_TEX_W, SPLAT_TEX_H);
            initialized = true;
            LOGGER.info("DynamicOpticalRayPass 已就绪：2 张 RGBA32F 数据纹理（{}×{} 段 / {}×{} 光斑），"
                    + "半分辨率 RGBA16F HDR 胶囊 + 表面光斑缓冲，4 点 Gauss-Legendre 解析积分",
                    SEG_TEX_W, SEG_TEX_H, SPLAT_TEX_W, SPLAT_TEX_H);
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("DynamicOpticalRayPass 初始化失败，动态光学路径停用", throwable);
            destroy();
            failed = true;
            return false;
        } finally {
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        }
    }

    private static FloatBuffer buildUnitBox() {
        float[][] faces = {
                // +X
                {1, -1, -1, 1, -1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, 1, -1, -1},
                // -X
                {-1, -1, 1, -1, -1, -1, -1, 1, -1, -1, 1, -1, -1, 1, 1, -1, -1, 1},
                // +Y
                {-1, 1, -1, 1, 1, -1, 1, 1, 1, 1, 1, 1, -1, 1, 1, -1, 1, -1},
                // -Y
                {-1, -1, 1, 1, -1, 1, 1, -1, -1, 1, -1, -1, -1, -1, -1, -1, -1, 1},
                // +Z
                {1, -1, 1, -1, -1, 1, -1, 1, 1, -1, 1, 1, 1, 1, 1, 1, -1, 1},
                // -Z
                {-1, -1, -1, 1, -1, -1, 1, 1, -1, 1, 1, -1, -1, 1, -1, -1, -1, -1}
        };
        FloatBuffer buffer = BufferUtils.createFloatBuffer(36 * 3);
        for (float[] face : faces) {
            buffer.put(face);
        }
        buffer.flip();
        return buffer;
    }

    private int createDataTexture(String label, int width, int height) {
        int texture = GlStateManager._genTexture();
        if (texture <= 0) {
            throw new IllegalStateException(label + " glGenTextures returned 0");
        }
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        resetUnpackState();
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA32F, width, height, 0,
                GL11.GL_RGBA, GL11.GL_FLOAT, (FloatBuffer) null);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
        GlStateManager._bindTexture(0);
        return texture;
    }

    private void ensureTargets(int halfW, int halfH) {
        if (radianceFbo > 0 && surfaceFbo > 0 && targetW == halfW && targetH == halfH) {
            return;
        }
        destroyTargets();
        // Create both half-res RGBA16F color targets + FBOs.
        radianceTex = createHdrTexture(halfW, halfH);
        radianceFbo = createColorFramebuffer("mcoo_dyn_radiance", radianceTex);
        surfaceTex = createHdrTexture(halfW, halfH);
        surfaceFbo = createColorFramebuffer("mcoo_dyn_surface", surfaceTex);
        targetW = halfW;
        targetH = halfH;
    }

    private int createHdrTexture(int width, int height) {
        int texture = GlStateManager._genTexture();
        if (texture <= 0) {
            throw new IllegalStateException("dynamic optical HDR texture allocation failed");
        }
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA16F, width, height, 0,
                GL11.GL_RGBA, GL30.GL_HALF_FLOAT, (ByteBuffer) null);
        GlStateManager._bindTexture(0);
        return texture;
    }

    private int createColorFramebuffer(String label, int colorTexture) {
        int fbo = GlStateManager.glGenFramebuffers();
        if (fbo <= 0) {
            throw new IllegalStateException(label + " glGenFramebuffers returned 0");
        }
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
        GlStateManager._glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                GL11.GL_TEXTURE_2D, colorTexture, 0);
        GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
        GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
        int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
        if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException(label + " FBO incomplete: 0x" + Integer.toHexString(status));
        }
        return fbo;
    }

    private void destroyTargets() {
        if (radianceFbo > 0) {
            try { GlStateManager._glDeleteFramebuffers(radianceFbo); } catch (Throwable ignored) { }
            radianceFbo = -1;
        }
        if (surfaceFbo > 0) {
            try { GlStateManager._glDeleteFramebuffers(surfaceFbo); } catch (Throwable ignored) { }
            surfaceFbo = -1;
        }
        if (radianceTex > 0) {
            try { GlStateManager._deleteTexture(radianceTex); } catch (Throwable ignored) { }
            radianceTex = -1;
        }
        if (surfaceTex > 0) {
            try { GlStateManager._deleteTexture(surfaceTex); } catch (Throwable ignored) { }
            surfaceTex = -1;
        }
        targetW = -1;
        targetH = -1;
    }

    private static void resetUnpackState() {
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
        GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
        GL12.glPixelStorei(GL12.GL_UNPACK_IMAGE_HEIGHT, 0);
        GL12.glPixelStorei(GL12.GL_UNPACK_SKIP_IMAGES, 0);
    }

    private void uploadSegmentData() {
        int floats = segmentCount * SEG_STRIDE;
        int rows = (floats + 1023) / 1024;
        int limit = rows * 1024;
        segUpload.clear();
        segUpload.put(segments, 0, floats);
        for (int i = floats; i < limit; i++) {
            segUpload.put(0.0f);
        }
        segUpload.flip();
        GlStateManager._activeTexture(GL13.GL_TEXTURE1);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(segTex);
        resetUnpackState();
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, SEG_TEX_W, rows,
                GL11.GL_RGBA, GL11.GL_FLOAT, segUpload);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
    }

    private void uploadSplatData() {
        int floats = splatCount * SPLAT_STRIDE;
        int rows = (floats + 1023) / 1024;
        int limit = rows * 1024;
        splatUpload.clear();
        splatUpload.put(splats, 0, floats);
        for (int i = floats; i < limit; i++) {
            splatUpload.put(0.0f);
        }
        splatUpload.flip();
        GlStateManager._activeTexture(GL13.GL_TEXTURE2);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(splatTex);
        resetUnpackState();
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, SPLAT_TEX_W, rows,
                GL11.GL_RGBA, GL11.GL_FLOAT, splatUpload);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
    }

    /**
     * Render all dynamic capsules + surface splats traced this frame and composite them
     * ONCE onto {@code mainRenderTarget} with a single unified Beer-Lambert tone-map.
     */
    public void renderAndComposite(int width, int height,
                                   int depthId, int fullDepthId, int sceneColorTextureId,
                                   Matrix4f viewProjection, Matrix4f inverseProjection,
                                   Matrix4f invView, boolean reverseZ,
                                   GpuVoxelGrid voxelGrid, Vec3 eye, Vector3f fogColor,
                                   GlFramebuffer screenTarget, boolean sceneColorAvailable) {
        if (!hasGeometry() || screenTarget == null || width <= 0 || height <= 0) {
            return;
        }
        if (!ensureInitialized()) {
            return;
        }
        // Half-resolution for secondary bounced/refracted beams (75% less GPU fillrate!),
        // paired with a 4-tap depth-aware bilateral upsample in Pass 3 so foreground blocks
        // keep razor-sharp full-res edges with zero 2x2 jaggies!
        int halfW = Math.max(1, (width + 1) / 2);
        int halfH = Math.max(1, (height + 1) / 2);
        try {
            ensureTargets(halfW, halfH);
        } catch (Throwable throwable) {
            LOGGER.error("DynamicOpticalRayPass 目标分配失败，本帧跳过动态光学合成", throwable);
            destroyTargets();
            return;
        }
        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        int previousProgram = GlStateManager._getInteger(GL20.GL_CURRENT_PROGRAM);
        int previousVao = GlStateManager._getInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int previousDepthFunc = GlStateManager._getInteger(GL11.GL_DEPTH_FUNC);
        int[] viewport = new int[4];
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        boolean voxelReady = voxelGrid != null && voxelGrid.isReady();
        float time = (float) ((System.nanoTime() - TIME_ORIGIN_NANOS) * 1.0e-9);
        float camWorldX = (float) (eye.x - Math.floor(eye.x / 4096.0) * 4096.0);
        float camWorldY = (float) (eye.y - Math.floor(eye.y / 4096.0) * 4096.0);
        float camWorldZ = (float) (eye.z - Math.floor(eye.z / 4096.0) * 4096.0);
        try {
            // Upload traced geometry into the RGBA32F data textures.
            if (segmentCount > 0) {
                uploadSegmentData();
            }
            if (splatCount > 0) {
                uploadSplatData();
            }

            // Shared depth / voxel textures.
            bindRawTexture2D(0, depthId, GL11.GL_NEAREST);
            bindRawTexture2D(6, fullDepthId, GL11.GL_NEAREST);
            if (voxelReady) {
                GlStateManager._activeTexture(GL13.GL_TEXTURE5);
                GL11.glBindTexture(GL12.GL_TEXTURE_3D, voxelGrid.textureId());
            }
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);

            GlStateManager._disableScissorTest();
            GlStateManager._disableDepthTest();
            GlStateManager._depthMask(false);
            GlStateManager._enableCull();
            // buildUnitBox() has inward-pointing normals, so GL_BACK culls the near faces
            // and draws ONLY the far faces — works both outside AND when camera is inside!
            GL11.glCullFace(GL11.GL_BACK);

            // ---- clear half-res HDR buffers ----
            clearTarget(radianceFbo, halfW, halfH);
            clearTarget(surfaceFbo, halfW, halfH);

            // ---- Pass 1: instanced analytic Gaussian capsules ----
            if (segmentCount > 0) {
                bindOwnFramebuffer(radianceFbo);
                GlStateManager._viewport(0, 0, halfW, halfH);
                GlStateManager._enableBlend(0);
                GlStateManager._blendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE,
                        GL11.GL_ONE, GL11.GL_ONE);
                GlStateManager._colorMask(0, 0xF);
                GlStateManager._glUseProgram(programCapsule);
                matrixBuffer.clear();
                viewProjection.get(matrixBuffer);
                GL20.glUniformMatrix4fv(uCapViewProj, false, matrixBuffer);
                matrixBuffer.clear();
                inverseProjection.get(matrixBuffer);
                GL20.glUniformMatrix4fv(uCapInvProj, false, matrixBuffer);
                matrixBuffer.clear();
                invView.get(matrixBuffer);
                GL20.glUniformMatrix4fv(uCapInvView, false, matrixBuffer);
                GL20.glUniform1i(uCapSegData, 1);
                GL20.glUniform1i(uCapSceneDepth, 0);
                GL20.glUniform1i(uCapFullDepth, 6);
                GL20.glUniform1i(uCapVoxelTex, 5);
                GL20.glUniform1i(uCapHasVoxelGrid, voxelReady ? 1 : 0);
                if (voxelReady) {
                    GL20.glUniform3f(uCapCamMinusVoxelMin,
                            (float) (eye.x - voxelGrid.minBlockX()),
                            (float) (eye.y - voxelGrid.minBlockY()),
                            (float) (eye.z - voxelGrid.minBlockZ()));
                    GL20.glUniform3i(uCapVoxelSize,
                            voxelGrid.maxBlockX() - voxelGrid.minBlockX() + 1,
                            voxelGrid.maxBlockY() - voxelGrid.minBlockY() + 1,
                            voxelGrid.maxBlockZ() - voxelGrid.minBlockZ() + 1);
                    GL20.glUniform3i(uCapTexelBase,
                            voxelGrid.texelBaseX(), voxelGrid.texelBaseY(), voxelGrid.texelBaseZ());
                }
                GL20.glUniform2f(uCapResolution, (float) halfW, (float) halfH);
                GL20.glUniform1i(uCapReverseZ, reverseZ ? 1 : 0);
                GL20.glUniform1f(uCapTime, time);
                GL20.glUniform1f(uCapWaterScatterBoost, IrisAddonConfig.beamWaterScatterBoost());
                GL20.glUniform3f(uCapCamWorld, camWorldX, camWorldY, camWorldZ);
                GlStateManager._glBindVertexArray(vaoBox);
                GL31.glDrawArraysInstanced(GL11.GL_TRIANGLES, 0, 36, segmentCount);
            }

            // ---- Pass 2: instanced deferred surface spotlights / caustics ----
            if (splatCount > 0) {
                bindOwnFramebuffer(surfaceFbo);
                GlStateManager._viewport(0, 0, halfW, halfH);
                GlStateManager._enableBlend(0);
                GlStateManager._blendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE,
                        GL11.GL_ONE, GL11.GL_ONE);
                GlStateManager._colorMask(0, 0xF);
                GlStateManager._glUseProgram(programSurface);
                matrixBuffer.clear();
                viewProjection.get(matrixBuffer);
                GL20.glUniformMatrix4fv(uSurfViewProj, false, matrixBuffer);
                matrixBuffer.clear();
                inverseProjection.get(matrixBuffer);
                GL20.glUniformMatrix4fv(uSurfInvProj, false, matrixBuffer);
                matrixBuffer.clear();
                invView.get(matrixBuffer);
                GL20.glUniformMatrix4fv(uSurfInvView, false, matrixBuffer);
                GL20.glUniform1i(uSurfSplatData, 2);
                GL20.glUniform1i(uSurfSceneDepth, 0);
                GL20.glUniform1i(uSurfFullDepth, 6);
                GL20.glUniform1i(uSurfVoxelTex, 5);
                GL20.glUniform1i(uSurfHasVoxelGrid, voxelReady ? 1 : 0);
                if (voxelReady) {
                    GL20.glUniform3f(uSurfCamMinusVoxelMin,
                            (float) (eye.x - voxelGrid.minBlockX()),
                            (float) (eye.y - voxelGrid.minBlockY()),
                            (float) (eye.z - voxelGrid.minBlockZ()));
                    GL20.glUniform3i(uSurfVoxelSize,
                            voxelGrid.maxBlockX() - voxelGrid.minBlockX() + 1,
                            voxelGrid.maxBlockY() - voxelGrid.minBlockY() + 1,
                            voxelGrid.maxBlockZ() - voxelGrid.minBlockZ() + 1);
                    GL20.glUniform3i(uSurfTexelBase,
                            voxelGrid.texelBaseX(), voxelGrid.texelBaseY(), voxelGrid.texelBaseZ());
                }
                GL20.glUniform2f(uSurfResolution, (float) halfW, (float) halfH);
                GL20.glUniform1i(uSurfReverseZ, reverseZ ? 1 : 0);
                GL20.glUniform1f(uSurfTime, time);
                GL20.glUniform3f(uSurfCamWorld, camWorldX, camWorldY, camWorldZ);
                GlStateManager._glBindVertexArray(vaoBox);
                GL31.glDrawArraysInstanced(GL11.GL_TRIANGLES, 0, 36, splatCount);
            }

            // ---- Pass 3: one unified screen-blend composite onto mainRenderTarget ----
            IrisPipelineAccess.forceBindFramebuffer(screenTarget);
            GlStateManager._viewport(0, 0, width, height);
            GlStateManager._disableCull();
            GlStateManager._disableDepthTest();
            GlStateManager._depthMask(false);
            GlStateManager._enableBlend(0);
            GlStateManager._blendFuncSeparate(
                    GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR,
                    GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR);
            GlStateManager._colorMask(0, 0x7);
            GlStateManager._glUseProgram(programComposite);
            bindTextureUnit(GL13.GL_TEXTURE3, radianceTex);
            bindTextureUnit(GL13.GL_TEXTURE7, surfaceTex);
            int sceneColor = sceneColorAvailable ? sceneColorTextureId : 0;
            bindTextureUnit(GL13.GL_TEXTURE4, sceneColor);
            GL20.glUniform1i(uCompRadianceTex, 3);
            GL20.glUniform1i(uCompSurfaceLitTex, 7);
            GL20.glUniform1i(uCompSceneColor, 4);
            GL20.glUniform1i(uCompSceneDepth, 0);
            matrixBuffer.clear();
            inverseProjection.get(matrixBuffer);
            GL20.glUniformMatrix4fv(uCompInvProj, false, matrixBuffer);
            GL20.glUniform1i(uCompReverseZ, reverseZ ? 1 : 0);
            GL20.glUniform2f(uCompResolution, (float) width, (float) height);
            GL20.glUniform2f(uCompHalfRes, (float) halfW, (float) halfH);
            GL20.glUniform1f(uCompMaxOpacity, IrisAddonConfig.beamMaxOpacity());
            GL20.glUniform3f(uCompFogColor, fogColor.x, fogColor.y, fogColor.z);
            boolean surfaceOn = sceneColorAvailable && IrisAddonConfig.beamSurfaceLightEnabled();
            if (!loggedFirstComposite) {
                loggedFirstComposite = true;
                LOGGER.info("DynamicOpticalRayPass 首次合成：segments={} splats={} (waterSplats={}) "
                                + "sceneColorAvailable={} surfaceOn={} halfTarget={}x{} full={}x{}",
                        segmentCount, splatCount, debugWaterSplats, sceneColorAvailable,
                        surfaceOn, halfW, halfH, width, height);
            }
            if (BENCH_LOG) {
                long now = System.nanoTime();
                if (lastFrameNanos > 0L) {
                    benchFrameTimeAccumNanos += (now - lastFrameNanos);
                    benchFrames++;
                }
                lastFrameNanos = now;
                if (benchStartNanos == 0L) {
                    benchStartNanos = now;
                } else if (now - benchStartNanos >= 2_000_000_000L && benchFrames > 0) {
                    double avgMs = (benchFrameTimeAccumNanos / (double) benchFrames) * 1.0e-6;
                    Minecraft mc = Minecraft.getInstance();
                    int mcFps = mc != null ? mc.getFps() : (int) Math.round(1000.0 / Math.max(0.1, avgMs));
                    LOGGER.info("[BENCH] fps={} avgFrameMs={} dynSegs={} dynSplats={} "
                                    + "cacheHits={} cacheMisses={} halfTarget={}x{} full={}x{}",
                            mcFps, String.format(java.util.Locale.ROOT, "%.2f", avgMs),
                            segmentCount, splatCount, cacheHitsFrame, cacheMissesFrame,
                            halfW, halfH, width, height);
                    benchStartNanos = now;
                    benchFrames = 0;
                    benchFrameTimeAccumNanos = 0L;
                }
            }
            GL20.glUniform1i(uCompSurfaceLightEnabled, surfaceOn ? 1 : 0);
            GL20.glUniform1f(uCompSurfaceLightIntensity,
                    IrisAddonConfig.beamSurfaceLightIntensity());
            GlStateManager._glBindVertexArray(vaoEmpty);
            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);
        } catch (Throwable throwable) {
            LOGGER.error("DynamicOpticalRayPass 渲染失败（已捕获，不影响其他光束）", throwable);
        } finally {
            GlStateManager._glBindVertexArray(previousVao > 0 ? previousVao : 0);
            GlStateManager._glUseProgram(previousProgram > 0 ? previousProgram : 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
            GlStateManager._viewport(viewport[0], viewport[1], viewport[2], viewport[3]);
            GL11.glDepthFunc(previousDepthFunc);
            GL11.glCullFace(GL11.GL_BACK);
            GlStateManager._enableCull();
            GlStateManager._disableBlend(0);
            GlStateManager._enableDepthTest();
            GlStateManager._depthMask(true);
            GlStateManager._colorMask(0, 0xF);
            GlStateManager._activeTexture(GL13.GL_TEXTURE7);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE4);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE3);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE2);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE1);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        }
    }

    private static void clearTarget(int fbo, int width, int height) {
        bindOwnFramebuffer(fbo);
        GlStateManager._viewport(0, 0, width, height);
        GlStateManager._disableScissorTest();
        GlStateManager._disableBlend(0);
        GlStateManager._disableDepthTest();
        GlStateManager._depthMask(false);
        GlStateManager._colorMask(0, 0xF);
        GL11.glClearColor(0.0f, 0.0f, 0.0f, 0.0f);
        GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);
    }

    private static void bindOwnFramebuffer(int fbo) {
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
    }

    private static void bindRawTexture2D(int unit, int texture, int filter) {
        GlStateManager._activeTexture(GL13.GL_TEXTURE0 + unit);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, filter);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, filter);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL30.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
    }

    private static void bindTextureUnit(int unit, int texture) {
        GlStateManager._activeTexture(unit);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
    }

    private static int linkProgram(String label, String vertexSource, String fragmentSource) {
        int vertex = GlShaders.compile(GL20.GL_VERTEX_SHADER, label + ".vsh", vertexSource);
        int fragment = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, label + ".fsh", fragmentSource);
        return GlShaders.link(label, vertex, fragment);
    }

    public void destroy() {
        if (programCapsule > 0) {
            try { GlStateManager.glDeleteProgram(programCapsule); } catch (Throwable ignored) { }
        }
        if (programSurface > 0) {
            try { GlStateManager.glDeleteProgram(programSurface); } catch (Throwable ignored) { }
        }
        if (programComposite > 0) {
            try { GlStateManager.glDeleteProgram(programComposite); } catch (Throwable ignored) { }
        }
        programCapsule = -1;
        programSurface = -1;
        programComposite = -1;
        destroyTargets();
        if (segTex > 0) {
            try { GlStateManager._deleteTexture(segTex); } catch (Throwable ignored) { }
            segTex = -1;
        }
        if (splatTex > 0) {
            try { GlStateManager._deleteTexture(splatTex); } catch (Throwable ignored) { }
            splatTex = -1;
        }
        if (vboBox > 0) {
            try { GlStateManager._glDeleteBuffers(vboBox); } catch (Throwable ignored) { }
            vboBox = -1;
        }
        if (vaoBox > 0) {
            try { GL30.glDeleteVertexArrays(vaoBox); } catch (Throwable ignored) { }
            vaoBox = -1;
        }
        if (vaoEmpty > 0) {
            try { GL30.glDeleteVertexArrays(vaoEmpty); } catch (Throwable ignored) { }
            vaoEmpty = -1;
        }
        initialized = false;
        failed = false;
        segmentCount = 0;
        splatCount = 0;
    }
}
