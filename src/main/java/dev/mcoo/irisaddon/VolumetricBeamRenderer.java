package dev.mcoo.irisaddon;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.textures.GpuTexture;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.RenderTargets;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.FloatBuffer;
import java.util.List;

/**
 * 通用体积光锥 GPU Pass（探照灯 + Round 2 飞机探照灯共用）。
 *
 * <h2>执行时机</h2>
 * <p>{@code IrisStageHooks#onAfterFinalPass}：{@code FinalPassRenderer.renderFinalPass()} 之后、
 * HUD/GUI 之前。此时完整世界画面（地形/天空/云/水/玻璃/色调映射）已经在
 * {@code gameRenderer.mainRenderTarget().getColorTexture()} 里，Iris 的 {@code depthtex1}
 * （不透明深度）仍然完好。</p>
 *
 * <h2>Round 1 相对 Phase 2 的关键重制</h2>
 * <ol>
 *   <li><b>删除 {@code midCut} 单扇区硬平面截断</b>：光程区间 {@code [tEnter, tExit]} 只由
 *       圆锥解析交点与场景欧氏深度 {@code tScene} 决定。天空刀切线 / 交叉暗楔块的根因被移除。</li>
 *   <li><b>10 段自适应积分</b>：沿可见光程分配采样区间，复用相邻端点，
 *       在遮挡和染色边界补采样，避免逐像素随机抖动在暗部产生亮点。</li>
 *   <li><b>2D 圆盘遮挡图 + 柔和半影</b>：{@code ConeOcclusion2D} 提供的 {@code G×G} 圆盘数据
 *       用硬件 {@code GL_LINEAR} 采样；{@code cut} 处用随轴向变宽的 {@code smoothstep} 半影，
 *       遮挡阴影不再是刀切。</li>
 *   <li><b>利落探照灯轮廓</b>：{@code rim = 1 - smoothstep(edgeStart, 1, rNorm)}，
 *       {@code edgeStart = beam.edgeSharpness}（默认 0.72）。内部饱满、外缘干净收边。</li>
 *   <li><b>三张独立遮挡纹理</b>（{@code cut/cross}/{@code color1}/{@code color2}），
 *       绝不拼在同一张纹理不同行，杜绝 {@code GL_LINEAR} 跨行串色。</li>
 * </ol>
 *
 * <h2>混合</h2>
 * <p>Screen Blend：{@code src*1 + dst*(1-src)}（{@code GL_ONE, GL_ONE_MINUS_SRC_COLOR}），
 * 片元只写 RGB。多束光交叉严格单调增亮，绝不会变暗或产生黑边。
 * Beer-Lambert {@code (1-exp(-radiance)) * uMaxOpacity} 保证最亮也只吃掉配置上限的背光，
 * 石砖纹理 / 玻璃格线 / 星空始终清晰透出。</p>
 */
public final class VolumetricBeamRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger(McooLightIrisAddon.MOD_ID);

    /** 单位圆锥侧面 + 封盖的分段数（固定 32；与遮挡射线栅格解耦）。 */
    private static final int CONE_SEGMENTS = 32;
    private static final int FLOATS_PER_VERTEX = 3;
    private static final int CONE_VERTEX_COUNT = CONE_SEGMENTS * 6;

    /** 全局亮度标定（100% / 45° / 100 格在实机上目视标定）。 */
    private static final float INTENSITY_BASE = 0.55F;
    /** 贴墙软交界宽度（格）。 */
    private static final float SOFT_DEPTH = 0.65F;
    /** 渲染长度不超过远平面的这个比例，避免远端封盖被裁剪。 */
    private static final float FAR_PLANE_MARGIN = 0.92F;
    private static final float MIN_RENDER_LENGTH = 0.05F;
    /** 光程积分区间数。 */
    private static final int INTERVALS = 10;
    /** Monotonic animation clock origin for underwater caustics / light curtains. */
    private static final long TIME_ORIGIN_NANOS = System.nanoTime();

    private static final String VERTEX_SHADER = """
            #version 330 core
            layout(location = 0) in vec3 aPos;

            uniform mat4 uViewProj;
            uniform vec3 uApex;
            uniform vec3 uSideScaled;
            uniform vec3 uSide2Scaled;
            uniform vec3 uAxisScaled;

            uniform int uMirrorPass;
            out vec3 vCamRelPos;

            void main() {
                if (uMirrorPass != 0) {
                    // Clockwise fullscreen triangle, front faces are culled.
                    vec2 uv = vec2(gl_VertexID & 2, (gl_VertexID << 1) & 2);
                    gl_Position = vec4(uv * 2.0 - 1.0, 0.0, 1.0);
                    vCamRelPos = vec3(0.0);
                    return;
                }
                // Unit cone (apex at origin, base z=1 radius 1) transformed into
                // camera-relative world space, once per beam.
                vec3 p = uApex + uSideScaled * aPos.x + uSide2Scaled * aPos.y + uAxisScaled * aPos.z;
                vCamRelPos = p;
                gl_Position = uViewProj * vec4(p, 1.0);
            }
            """;

    private static final String FRAGMENT_SHADER = """
            #version 330 core

            in vec3 vCamRelPos;
            out vec4 fragColor;
            uniform bool uHdrCapture;

            uniform sampler2D uSceneDepth;
            uniform sampler2D uFullDepth;
            uniform int uPromoteFullDepth;
            uniform int uMirrorPass;
            uniform sampler2D uMirrorData;
            uniform sampler3D uVoxelTex;
            uniform sampler2D uOccCutTex;
            uniform sampler2D uOccCol1Tex;
            uniform sampler2D uOccCol2Tex;
            uniform sampler2D uSceneColor;
            uniform mat4 uInvView;
            uniform int uHasVoxelGrid;
            uniform vec3 uCamMinusVoxelMin;
            uniform ivec3 uVoxelSize;
            uniform ivec3 uTexelBase;
            uniform vec2 uResolution;
            uniform int uReverseZ;
            uniform mat4 uInvProj;
            uniform vec3 uFogColor;
            uniform float uSoftDepth;
            uniform float uIntensity;
            uniform float uMaxOpacity;
            uniform float uEdgeSharpness;
            uniform int uHasOcclusion;
            uniform int uSurfaceLightEnabled;
            uniform float uSurfaceLightIntensity;
            uniform float uTime;
            uniform float uWaterScatterBoost;
            uniform int uBeamUnderwater;
            uniform int uHasClipPlane;
            uniform vec4 uClipPlane;
            uniform int uHasClipPlane2;
            uniform vec4 uClipPlane2;
            uniform int uGlassInterior;
            uniform vec3 uCamWorld;

            uniform vec3 uApex;
            uniform vec3 uAxis;
            uniform vec3 uSide;
            uniform vec3 uSide2;
            uniform float uCosHalf;
            uniform float uTanHalf;
            uniform float uConeLen;
            uniform float uAxialStart;
            uniform float uAxialOrigin;
            uniform float uBrightness;
            uniform vec3 uBaseColor;
            uniform vec3 uWorldOriginCamRel;
            uniform float uAxialPathOffset;
            uniform float uTotalRange;
            uniform float uNormOverride;
            uniform float uAspectY;

            const float INF = 1.0e6;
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

            /**
             * 2-octave animated underwater light-curtain / Tyndall-wave modulation.
             * Returns 0.78 .. 1.35, world-anchored in XZ so it flows through the beam.
             */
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

            /**
             * Animated underwater caustic web on riverbeds / sea floors (0..1).
             * Summed sine interference warped in world XZ and time.
             */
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
                // Sharp bright interference ridges (cellular caustic net lines).
                float ridge = 1.0 - clamp(abs(sum) * 0.55, 0.0, 1.0);
                return clamp(pow(clamp(ridge, 0.0, 1.0), 3.0), 0.0, 1.0);
            }

            /**
             * Evaluate a single occlusion-map texel with texelFetch BEFORE any spatial
             * filtering. Hardware GL_LINEAR on uOccCutTex would linearly mix real glass
             * distances (~4 blocks) with NO_CROSSING (1e6), snapping smoothstep to 0 and
             * causing blocky staircases and seam glitches on stained-glass edges.
             */
            void evalOccTexel(ivec2 tc, ivec2 maxTc, float axial, float shadowLow, float shadowHigh,
                              out float vis, out vec3 tint) {
                ivec2 c = clamp(tc, ivec2(0), maxTc);
                vec4 occ = texelFetch(uOccCutTex, c, 0);
                vis = 1.0 - smoothstep(occ.r + shadowLow, occ.r + shadowHigh, axial);
                // Crossing distances are ordered. Only fetch a layer when it contributes.
                tint = vec3(1.0);
                if (axial <= occ.g - 0.18) return;
                float k0 = smoothstep(occ.g - 0.18, occ.g + 0.18, axial);
                tint = mix(tint, texelFetch(uOccCol1Tex, c, 0).rgb, k0);
                if (axial <= occ.b - 0.18) return;
                float k1 = smoothstep(occ.b - 0.18, occ.b + 0.18, axial);
                tint = mix(tint, texelFetch(uOccCol2Tex, c, 0).rgb, k1);
            }

            /** Post-evaluation 2x2 bilinear filter for volumetric ray-marching samples. */
            void sampleOccBilinear(vec2 occUv, float axial, float penumbra,
                                   out float vis, out vec3 tint) {
                ivec2 texSz = textureSize(uOccCutTex, 0);
                ivec2 maxTc = texSz - ivec2(1);
                vec2 fCoord = occUv * vec2(texSz) - vec2(0.5);
                ivec2 base = ivec2(floor(fCoord));
                vec2 f = clamp(fCoord - vec2(base), vec2(0.0), vec2(1.0));
                float v00, v10, v01, v11;
                vec3 c00, c10, c01, c11;
                evalOccTexel(base + ivec2(0, 0), maxTc, axial, -penumbra, penumbra, v00, c00);
                evalOccTexel(base + ivec2(1, 0), maxTc, axial, -penumbra, penumbra, v10, c10);
                evalOccTexel(base + ivec2(0, 1), maxTc, axial, -penumbra, penumbra, v01, c01);
                evalOccTexel(base + ivec2(1, 1), maxTc, axial, -penumbra, penumbra, v11, c11);
                float w00 = (1.0 - f.x) * (1.0 - f.y);
                float w10 = f.x * (1.0 - f.y);
                float w01 = (1.0 - f.x) * f.y;
                float w11 = f.x * f.y;
                vis = v00 * w00 + v10 * w10 + v01 * w01 + v11 * w11;
                tint = c00 * w00 + c10 * w10 + c01 * w01 + c11 * w11;
            }

            // Premultiply tint by visibility before integrating a shadow or glass edge.
            vec4 beamVisibility(vec3 rel, float remaining, bool refine) {
                float a = max(dot(rel, uAxis), 1.0e-4);
                vec2 disk = vec2(dot(rel, uSide), dot(rel, uSide2) / max(uAspectY, 0.25));
                vec2 uv = 0.5 + 0.5 * disk / max(uTanHalf * a, 1.0e-4);
                float penumbra = 0.30 + 0.035 * a;
                float vis;
                vec3 tint;
                if (refine) {
                    // The filtered endpoints already locate the transition. Only probe
                    // one texel per bisection, without repeating the full scattering math.
                    ivec2 size = textureSize(uOccCutTex, 0);
                    evalOccTexel(ivec2(uv * vec2(size)), size - 1, a, -penumbra, penumbra, vis, tint);
                } else {
                    sampleOccBilinear(uv, a, penumbra, vis, tint);
                }
                vis *= smoothstep(0.0, uSoftDepth, remaining);
                return vec4(tint * vis, vis);
            }

            float contrast(vec4 a, vec4 b) {
                vec4 d = abs(b - a);
                return max(max(d.x, d.y), max(d.z, d.w));
            }

            // Bisect the higher-contrast half and integrate the other half immediately.
            // The two endpoints are shared with neighbouring intervals.
            vec4 intervalVisibility(vec3 origin, vec3 dir, float sceneDist, float lo, float hi,
                                    vec4 left, vec4 right) {
                vec4 sum = vec4(0.0);
                float weight = 0.5;
                for (int j = 0; j < 3; ++j) {
                    // At the scene surface both endpoints can be dark even though
                    // the penumbra and the contact fade overlap inside the interval.
                    if (contrast(left, right) < 0.06 && (j > 0 || sceneDist - hi > uSoftDepth)) break;
                    float mid = 0.5 * (lo + hi);
                    vec4 center = beamVisibility(origin + mid * dir, sceneDist - mid, true);
                    weight *= 0.5;
                    if (contrast(left, center) > contrast(center, right)) {
                        sum += (center + right) * weight;
                        hi = mid;
                        right = center;
                    } else {
                        sum += (left + center) * weight;
                        lo = mid;
                        left = center;
                    }
                }
                return sum + (left + right) * weight;
            }

            /** C2-continuous non-negative Cubic B-Spline weights on offsets {-1, 0, +1, +2}. */
            vec4 bsplineWeights(float t) {
                float t2 = t * t;
                float t3 = t2 * t;
                float omt = 1.0 - t;
                return vec4(
                    (omt * omt * omt) / 6.0,
                    (3.0 * t3 - 6.0 * t2 + 4.0) / 6.0,
                    (-3.0 * t3 + 3.0 * t2 + 3.0 * t + 1.0) / 6.0,
                    t3 / 6.0
                );
            }

            /**
             * Post-evaluation 4x4 Cubic B-Spline filter for deferred surface projection:
             * completely eliminates grid staircases, jagged corners, and NO_CROSSING snaps
             * on both stained-glass colors and cast shadows on walls/floors.
             */
            void sampleOccSmoothSurface(vec2 occUv, float axial, float shadowBias,
                                        out float vis, out vec3 tint) {
                ivec2 texSz = textureSize(uOccCutTex, 0);
                ivec2 maxTc = texSz - ivec2(1);
                vec2 fCoord = occUv * vec2(texSz) - vec2(0.5);
                ivec2 base = ivec2(floor(fCoord));
                vec2 f = clamp(fCoord - vec2(base), vec2(0.0), vec2(1.0));
                vec4 wx = bsplineWeights(f.x);
                vec4 wy = bsplineWeights(f.y);
                float sumVis = 0.0;
                vec3 sumTint = vec3(0.0);
                for (int dy = -1; dy <= 2; dy++) {
                    float wRow = wy[dy + 1];
                    for (int dx = -1; dx <= 2; dx++) {
                        float w = wRow * wx[dx + 1];
                        float v;
                        vec3 c;
                        evalOccTexel(base + ivec2(dx, dy), maxTc, axial,
                                shadowBias, shadowBias + 1.0, v, c);
                        sumVis += v * w;
                        sumTint += c * w;
                    }
                }
                vis = sumVis;
                tint = sumTint;
            }

            /**
             * Closed-form ray / single-nappe cone intersection.
             * Cone: apex + axis*a for a in [axialMin, uConeLen], radius = tanHalf * a.
             * Starting at axialMin = max(0, uAxialStart) clips off the virtual cone tail
             * behind finite-radius lamp mouths (e.g. aircraft nose lights) so light never
             * leaks backward into the cockpit.
             */
            bool intersectCone(vec3 ro, vec3 rd, float axialMin, out float tEnter, out float tExit) {
                float coneLen = max(uConeLen, axialMin + 0.001);
                // Compress only the incidence-plane component into a canonical circular cone,
                // then recover exact world ray distances by dividing by dScale.
                float invAY = 1.0 / max(uAspectY, 0.25);
                vec3 relO = ro - uApex;
                vec3 oScaled = relO + uSide2 * (dot(relO, uSide2) * (invAY - 1.0));
                vec3 dRaw = rd + uSide2 * (dot(rd, uSide2) * (invAY - 1.0));
                float dScale = length(dRaw);
                float invDScale = 1.0 / max(dScale, 1.0e-6);
                vec3 dScaled = dRaw * invDScale;
                vec3 co = oScaled;
                float dv = dot(dScaled, uAxis);
                float cov = dot(co, uAxis);
                float dco = dot(dScaled, co);
                float coco = dot(co, co);
                float cos2 = uCosHalf * uCosHalf;

                // Axial slab a in [axialMin, coneLen]. The camera can be anywhere, so the
                // far bound starts at +INF (not coneLen).
                float s0 = 0.0;
                float s1 = INF;
                if (abs(dv) < 1.0e-6) {
                    if (cov < axialMin || cov > coneLen) {
                        return false;
                    }
                } else {
                    float ta = (axialMin - cov) / dv;
                    float tb = (coneLen - cov) / dv;
                    s0 = max(s0, min(ta, tb));
                    s1 = min(s1, max(ta, tb));
                    if (s1 <= s0) {
                        return false;
                    }
                }

                // Lateral quadric: q(t) = a t^2 + 2 b t + c, inside when q >= 0.
                float a = dv * dv - cos2;
                float b = dv * cov - dco * cos2;
                float c = cov * cov - coco * cos2;
                float disc = b * b - a * c;

                if (a > 1.0e-7) {
                    if (disc > 0.0) {
                        float sq = sqrt(disc);
                        float r0 = (-b - sq) / a;
                        float r1 = (-b + sq) / a;
                        float lo = min(r0, r1);
                        float hi = max(r0, r1);
                        float lenA = min(s1, lo) - s0;
                        float lenB = s1 - max(s0, hi);
                        if (lenA >= lenB) {
                            s1 = min(s1, lo);
                        } else {
                            s0 = max(s0, hi);
                        }
                    }
                } else if (a < -1.0e-7) {
                    if (disc <= 0.0) {
                        return false;
                    }
                    float sq = sqrt(disc);
                    float r0 = (-b - sq) / a;
                    float r1 = (-b + sq) / a;
                    s0 = max(s0, min(r0, r1));
                    s1 = min(s1, max(r0, r1));
                } else {
                    if (abs(b) < 1.0e-9) {
                        if (c < 0.0) {
                            return false;
                        }
                    } else if (b > 0.0) {
                        s0 = max(s0, -c / (2.0 * b));
                    } else {
                        s1 = min(s1, -c / (2.0 * b));
                    }
                }

                tEnter = s0 * invDScale;
                tExit = s1 * invDScale;
                return tExit > tEnter + 1.0e-4;
            }

            bool isTransmissiveCode(int c) {
                return c >= 2 && c <= 19;
            }

            bool nearTransmissiveBlock(vec3 p, vec3 rd) {
                if (isTransmissiveCode(sampleWorldVoxel(p + rd * 0.04))
                        || isTransmissiveCode(sampleWorldVoxel(p - rd * 0.04))) {
                    return true;
                }
                const float eps = 0.06;
                return isTransmissiveCode(sampleWorldVoxel(p + vec3(eps, 0.0, 0.0)))
                        || isTransmissiveCode(sampleWorldVoxel(p - vec3(eps, 0.0, 0.0)))
                        || isTransmissiveCode(sampleWorldVoxel(p + vec3(0.0, 0.0, eps)))
                        || isTransmissiveCode(sampleWorldVoxel(p - vec3(0.0, 0.0, eps)))
                        || isTransmissiveCode(sampleWorldVoxel(p + vec3(0.0, eps, 0.0)))
                        || isTransmissiveCode(sampleWorldVoxel(p - vec3(0.0, eps, 0.0)));
            }

            void main() {
                vec2 screenUv = gl_FragCoord.xy / uResolution;

                // Real Euclidean scene distance (exact under wide FOV, no z-delta hack).
                // Players (and 3D Skin Layers) render in entityTranslucent so they exist ONLY in
                // depthtex0 (uFullDepth), NOT depthtex1 (uSceneDepth). Compare both depths and
                // consult the 3D voxel grid: transmissive glass/water (clear glass 2, stained glass
                // 3..18, water 19 -> all in 2..19) keeps depthtex1, while translucent entities/
                // players in air (code < 2) promote to depthtex0!
                vec4 mirror = vec4(0.0);
                if (uMirrorPass != 0) {
                    mirror = texelFetch(uMirrorData, ivec2(gl_FragCoord.xy), 0);
                    if (mirror.a < 0.025 || mirror.a >= 1.0 || dot(mirror.rgb,mirror.rgb) < 0.8) discard;
                }
                float dFull = texture(uFullDepth, screenUv).r;
                float dOpaque = uMirrorPass != 0 ? dFull : texture(uSceneDepth, screenUv).r;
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
                if (uMirrorPass == 0 && uPromoteFullDepth != 0 && !fullSky) {
                    vec3 fullViewPos = fullView.xyz / fullView.w;
                    float tFull = length(fullViewPos);
                    if (tFull + 0.04 < tScene) {
                        vec3 pFull = (uInvView * vec4(fullViewPos, 1.0)).xyz;
                        vec3 dirToFull = normalize(pFull - camOrigin);
                        // code in [2..19] means clear glass (2), stained glass (3..18), or water (19)
                        // -> keep depthtex1. Probe a tiny 0.06-block cross around pFull so grazing
                        // glass block corners/silhouettes never misclassify as translucent players!
                        if (!nearTransmissiveBlock(pFull, dirToFull)) {
                            sceneViewPos = fullViewPos;
                            tScene = tFull;
                            isSky = false;
                        }
                    }
                }

                // ---- deferred surface reconstruction (camera-relative world) ----
                // Evaluated before any discard so the 2x2 quad derivatives stay well
                // defined for every fragment of the tile. Uses full inverse gbufferModelView
                // so 3-axis roll/pitch and cockpit head offsets stay pixel-locked.
                vec3 pSurf = (uInvView * vec4(sceneViewPos, 1.0)).xyz;
                vec3 nRaw = cross(dFdx(pSurf), dFdy(pSurf));
                float nLen = length(nRaw);
                vec3 nSurf = nLen > 1.0e-8 ? nRaw / nLen : vec3(0.0, 1.0, 0.0);
                if (dot(nSurf, camOrigin - pSurf) < 0.0) {
                    nSurf = -nSurf;
                }
                // Reject silhouettes and depth cliffs: derivatives across two surfaces
                // would give a nonsense normal.
                float depthJump = max(abs(dFdx(tScene)), abs(dFdy(tScene)));
                bool surfaceOk = !isSky && nLen > 1.0e-8
                        && depthJump < 1.0 + tScene * 0.03
                        && !any(isnan(nSurf));

                float axialMin = max(0.0, uAxialStart);
                float axialOrigin = max(0.0, uAxialOrigin);
                vec3 rayDir;
                if (uMirrorPass != 0) {
                    if (isSky || tScene < 0.35) discard;
                    vec3 n = normalize(mirror.rgb);
                    vec3 incident = normalize(pSurf - camOrigin);
                    if (dot(incident, n) >= 0.0) discard;
                    rayDir = reflect(incident, n);
                    camOrigin = pSurf + n * 0.025;
                    tScene = 1.0e9;
                } else {
                    rayDir = normalize(vCamRelPos - camOrigin);
                }
                float tEnter;
                float tExit;
                if (!intersectCone(camOrigin, rayDir, axialMin, tEnter, tExit)) {
                    discard;
                }
                tEnter = max(tEnter, 0.0);
                if (uMirrorPass != 0 && uHasVoxelGrid != 0) {
                    // Bound the cost of checking the return path, even at long range.
                    float stride = max(0.45, tExit / 32.0);
                    for (int i = 0; i < 32; ++i) {
                        float d = (float(i) + 0.5) * stride;
                        if (d >= tExit) break;
                        if (sampleWorldVoxel(camOrigin + rayDir * d) == 1) {
                            tScene = d;
                            break;
                        }
                    }
                }
                tExit = min(tExit, tScene);
                if (tExit <= tEnter) {
                    discard;
                }

                // ---- analytic clip planes: dot(p, n) + w >= 0 (camera-relative) ----
                // Primary and refracted/reflected cones join exactly at the water or glass
                // interface with zero double-bright seam. The optional second plane bounds
                // a glass-interior segment between its entry and exit faces.
                if (uHasClipPlane != 0) {
                    float clipF0 = dot(camOrigin, uClipPlane.xyz) + uClipPlane.w;
                    float clipFd = dot(rayDir, uClipPlane.xyz);
                    if (abs(clipFd) < 1.0e-6) {
                        if (clipF0 < 0.0) {
                            discard;
                        }
                    } else {
                        float clipT = -clipF0 / clipFd;
                        if (clipFd > 0.0) {
                            tEnter = max(tEnter, clipT);
                        } else {
                            tExit = min(tExit, clipT);
                        }
                        if (tExit <= tEnter) {
                            discard;
                        }
                    }
                }
                if (uHasClipPlane2 != 0) {
                    float clipF0b = dot(camOrigin, uClipPlane2.xyz) + uClipPlane2.w;
                    float clipFdb = dot(rayDir, uClipPlane2.xyz);
                    if (abs(clipFdb) < 1.0e-6) {
                        if (clipF0b < 0.0) {
                            discard;
                        }
                    } else {
                        float clipTb = -clipF0b / clipFdb;
                        if (clipFdb > 0.0) {
                            tEnter = max(tEnter, clipTb);
                        } else {
                            tExit = min(tExit, clipTb);
                        }
                        if (tExit <= tEnter) {
                            discard;
                        }
                    }
                }

                // Distribute the same integration budget along the visible chord. More
                // samples near the lamp resolve the rapid change of shadow UV (1/axial).
                float span = tExit - tEnter;
                float slope = dot(rayDir, uAxis);
                float start = dot(camOrigin - uApex, uAxis) + slope * tEnter;
                float end = start + slope * span;
                float ratio = sqrt((max(start, 0.0) + 1.0) / (max(end, 0.0) + 1.0));
                float prev = tEnter;
                vec3 origin = camOrigin - uApex;
                vec4 left = vec4(1.0);
                if (uHasOcclusion != 0) left = beamVisibility(origin + tEnter * rayDir, tScene - tEnter, false);
                vec3 accum = vec3(0.0);

                // Cluster near both ends when looking along the axis. A continuous
                // warp avoids a visible ring where a discrete sample mode would switch.
                float cluster = smoothstep(0.15, 0.85, abs(slope));
                const int intervals = 10;
                for (int k = 0; k < intervals; k++) {
                    float s = float(k + 1) / float(intervals);
                    s = mix(s, smoothstep(0.0, 1.0, s), cluster);
                    float next = k == intervals - 1 ? tExit : tEnter + span * (s * ratio / mix(1.0, ratio, s));
                    float dt = next - prev;
                    float t = prev + 0.5 * dt;
                    vec3 tint = vec3(1.0);
                    float occMask = smoothstep(0.0, uSoftDepth, tScene - t);
                    if (uHasOcclusion != 0) {
                        vec4 right = beamVisibility(origin + next * rayDir, tScene - next, false);
                        vec4 integrated = intervalVisibility(origin, rayDir, tScene, prev, next, left, right);
                        left = right;
                        occMask = integrated.a;
                        tint = integrated.rgb / max(occMask, 1.0e-6);
                    }
                    prev = next;
                    if (occMask <= 0.0) continue;
                    vec3 p = camOrigin + t * rayDir;
                    vec3 rel = p - uApex;
                    float axial = dot(rel, uAxis);
                    if (axial < axialMin + 1.0e-4) {
                        continue;
                    }
                    vec3 perp = rel - uAxis * axial;
                    float maxR = max(uTanHalf * axial, 1.0e-4);
                    float ux = dot(perp, uSide) / maxR;
                    float uy = dot(perp, uSide2) / (maxR * max(uAspectY, 0.25));
                    float rNorm = length(vec2(ux, uy));
                    if (rNorm >= 1.0) {
                        continue;
                    }

                    // ---- natural white -> cool rim, vivid stained-glass hues ----
                    float tintPeak = max(max(tint.r, tint.g), tint.b);
                    float tintMin = min(min(tint.r, tint.g), tint.b);
                    float tintSat = (tintPeak - tintMin) / max(tintPeak, 1.0e-4);
                    vec3 warmWhite = vec3(1.0, 0.96, 0.87);
                    vec3 rimWhite = vec3(0.88, 0.93, 1.0);
                    vec3 naturalWhite = mix(warmWhite, rimWhite, smoothstep(0.0, 1.0, rNorm));
                    float isTinted = max(smoothstep(0.08, 0.40, tintSat), 1.0 - smoothstep(0.65, 0.92, tintPeak));
                    tint = mix(naturalWhite, tint, isTinted);
                    tint *= uBaseColor;

                    // ---- underwater volumetric scattering + animated caustic curtain ----
                    bool inWater = (uHasVoxelGrid != 0)
                            ? (sampleWorldVoxel(p) == 19)
                            : (uBeamUnderwater != 0);
                    float waterBoost = 1.0;
                    // Distance budget is anchored at the lamp mouth plane (uAxialOrigin), NOT
                    // at the extended cone-tail bound uAxialStart: otherwise the virtual tail
                    // behind a tilted water/glass mouth would restart the axial falloff.
                    float distFromStart = max(axial - axialOrigin, 0.0);
                    if (inWater) {
                        float waterDepth = distFromStart;
                        float waterExtinction = exp(-0.032 * waterDepth);
                        tint = mix(tint, tint * vec3(0.62, 0.94, 1.00), 0.45);
                        waterBoost = uWaterScatterBoost * waterExtinction
                                * waterCausticCurtain(p + uCamWorld);
                    }

                    // ---- crisp spotlight rim: full core, clean feathered edge ----
                    float edgeStart = clamp(uEdgeSharpness, 0.30, 0.92);
                    if (uGlassInterior != 0) {
                        // Optical glass interior: slightly tighter, cool-crystal clarity.
                        tint = mix(tint, tint * vec3(0.88, 0.97, 1.05), 0.35);
                        edgeStart = clamp(edgeStart + 0.08, 0.30, 0.94);
                    }
                    float rim = 1.0 - smoothstep(edgeStart, 1.0, rNorm);
                    float core = 0.76 + 0.24 * (1.0 - rNorm * rNorm);
                    float radial = rim * core;

                    // Seamless axial attenuation across refracted/reflected interfaces:
                    // continue the ORIGINAL lamp's distance budget with zero brightness jump.
                    float trueDist = uAxialPathOffset + distFromStart;
                    float u = clamp(trueDist / max(uTotalRange, 1.0), 0.0, 1.0);
                    float muzzleFade = (uAxialPathOffset > 0.01) ? 1.0 : smoothstep(0.0, 0.025, u);
                    float axialFalloff = muzzleFade * pow(1.0 - u, 1.55);

                    // Sectional flux normalisation using the effective elliptical radius:
                    // a grazing stretched cone must not boost its own brightness.
                    float effR = maxR * sqrt(max(uAspectY, 0.25));
                    float spreadNorm = 1.0 / max(0.85, 0.55 + effR * 0.55);

                    accum += tint * radial * axialFalloff * occMask * dt * spreadNorm * waterBoost;
                }

                float norm = (uNormOverride > 0.01) ? uNormOverride : max(0.45, uTanHalf * 2.5 + 0.35);
                vec3 radiance = accum * (uBrightness / norm) * uIntensity;

                // Fade only the low-saturation haze towards the fog colour.
                float peak = max(max(radiance.r, radiance.g), radiance.b);
                float minc = min(min(radiance.r, radiance.g), radiance.b);
                float saturation = (peak - minc) / max(peak, 1.0e-4);
                radiance = mix(radiance, uFogColor * peak, 0.10 * (1.0 - saturation));

                // ---- Beer-Lambert transmission cap ----
                // Underwater beams stay translucent/crystal-clear so the riverbed and
                // caustic filaments remain visible through the water column.
                float beamOpacity = (uBeamUnderwater != 0)
                        ? min(uMaxOpacity * 0.68, 0.42)
                        : uMaxOpacity;
                if (uGlassInterior != 0) {
                    // Match air-beam opacity closely so glass walls don't show a dark grey dip.
                    beamOpacity = uMaxOpacity * 0.92;
                }
                vec3 beamOut = (1.0 - exp(-radiance)) * beamOpacity;

                // ---- deferred spotlight surface illumination ----
                // Reuses the exact same G x G occlusion / stained-glass map that was
                // just baked for this beam (GPU 3D voxel DDA by default).
                vec3 litDelta = vec3(0.0);
                if (uMirrorPass == 0 && uSurfaceLightEnabled != 0 && !isSky
                        && (uHasClipPlane == 0
                            || dot(pSurf, uClipPlane.xyz) + uClipPlane.w >= 0.0)
                        && (uHasClipPlane2 == 0
                            || dot(pSurf, uClipPlane2.xyz) + uClipPlane2.w >= -0.22)) {
                    vec3 relSurf = pSurf - uApex;
                    float axialSurf = dot(relSurf, uAxis);
                    if (axialSurf > axialMin + 0.08 && axialSurf < uConeLen) {
                        vec3 perpSurf = relSurf - uAxis * axialSurf;
                        float maxRSurf = max(uTanHalf * axialSurf, 1.0e-4);
                        float uxSurf = dot(perpSurf, uSide) / maxRSurf;
                        float uySurf = dot(perpSurf, uSide2)
                                / (maxRSurf * max(uAspectY, 0.25));
                        float rNormSurf = length(vec2(uxSurf, uySurf));
                        if (rNormSurf < 1.0) {
                            vec2 occUv = vec2(uxSurf, uySurf) * 0.5 + 0.5;
                            float shadowVis = 1.0;
                            vec3 spotTint = uBaseColor;
                            if (uHasOcclusion != 0) {
                                // Voxel-sized tolerance: the lit wall/entity front sits at
                                // axialSurf ~= occ.r, so bias the shadow test outward;
                                // 4x4 Cubic B-Spline smooths both stained-glass colors and
                                // cast shadows without any NO_CROSSING = 1e6 stair-stepping.
                                float shadowBias = 0.85;
                                vec3 rawTint;
                                sampleOccSmoothSurface(occUv, axialSurf, shadowBias, shadowVis, rawTint);
                                spotTint = rawTint * uBaseColor;
                            }

                            // Refracted/reflected wide-mouth beams illuminate the whole underwater
                            // footprint evenly using their parallel axis instead of a single point.
                            vec3 toLight = (uAxialPathOffset > 0.01)
                                    ? -uAxis
                                    : normalize(uWorldOriginCamRel - pSurf);
                            // On silhouette edges (e.g. small entities / player limbs) where
                            // 2x2 depth derivatives span a cliff, fall back to a gentle front-lit
                            // factor instead of dropping the whole pixel to black.
                            float ndotl = surfaceOk
                                    ? max(0.0, dot(nSurf, toLight))
                                    : (0.45 * shadowVis);
                            float edgeStart = clamp(uEdgeSharpness, 0.30, 0.92);
                            // A focused centre over a broad feathered spill, independent of the fog rim.
                            float focus = exp(-rNormSurf * rNormSurf * mix(4.5, 2.8, edgeStart));
                            float rimSpot = (0.42 + 0.78 * focus)
                                    * (1.0 - smoothstep(0.24 * edgeStart, 1.0, rNormSurf));
                            float trueSurfDist = uAxialPathOffset + max(axialSurf - axialOrigin, 0.0);
                            float uSurf = clamp(trueSurfDist / max(uTotalRange, 1.0), 0.0, 1.0);
                            float distAtten = (1.0 - smoothstep(0.0, 1.0, uSurf))
                                    / (1.0 + 0.0016 * trueSurfDist * trueSurfDist);
                            float spotEnergy = ndotl * rimSpot * distAtten * shadowVis * uBrightness;
                            // ---- animated underwater caustics on riverbeds / sea floors ----
                            bool surfInWater = (uBeamUnderwater != 0)
                                    || (sampleWorldVoxel(pSurf + nSurf * 0.15) == 19);
                            if (surfInWater) {
                                float causticWeb = 0.55 + 1.15 * waterCaustics(pSurf + uCamWorld);
                                spotTint = mix(spotTint, spotTint * vec3(0.74, 0.96, 1.00), 0.50);
                                spotEnergy *= 1.35 * causticWeb;
                            }
                            vec3 spotLight = spotTint * spotEnergy * uSurfaceLightIntensity;

                            // Chromatic albedo illumination: recover the surface's true hue even in
                            // dark nighttime scenes so players, mobs, grass, and blocks light up in
                            // their OWN real colours instead of washing out to flat white.
                            vec3 sceneCol = texture(uSceneColor, screenUv).rgb;
                            float sceneLuma = max(dot(sceneCol, vec3(0.2126, 0.7152, 0.0722)), 1.0e-4);
                            float night = 1.0 - smoothstep(0.035, 0.36, sceneLuma);
                            vec3 response = mix(sceneCol, sqrt(max(sceneCol, vec3(0.0))), 0.68 * night);
                            vec3 reflected = spotLight * (response * 2.45 + 0.018);
                            float strongest = max(reflected.r, max(reflected.g, reflected.b));
                            litDelta = uHdrCapture ? reflected : reflected / (1.0 + 0.94 * strongest);
                        }
                    }
                }

                if (uHdrCapture) {
                    vec3 light = radiance * beamOpacity + litDelta * 0.85;
                    if (uMirrorPass != 0) light *= mirror.a;
                    fragColor = vec4(max(light, vec3(0.0)), 0.0);
                    return;
                }
                // Screen-blend safe composition of the volumetric beam and the spot.
                litDelta = min(litDelta * 0.85, vec3(0.985));
                vec3 finalOut = 1.0 - (1.0 - beamOut) * (1.0 - litDelta);
                if (uMirrorPass != 0) finalOut *= mirror.a;
                if (max(max(finalOut.r, finalOut.g), finalOut.b) < 1.0e-4) {
                    discard;
                }
                fragColor = vec4(finalOut, 0.0);
            }
            """;

    private int program = -1;
    private int vao = -1;
    private int vbo = -1;
    private int occCutTexture = -1;
    private int occCol1Texture = -1;
    private int occCol2Texture = -1;
    private int occlusionSize = -1;
    private boolean initialized;
    private boolean failed;

    /** Round 2A：GPU 3D 体素滑窗 + GPU DDA 遮挡烘焙 Pass。 */
    private final GpuVoxelGrid voxelGrid = new GpuVoxelGrid();
    private final GpuBeamOcclusionPass gpuOcclusion = new GpuBeamOcclusionPass();
    /** v1.11.0: true 3D articulated entity model light-space shadow map. */
    private final EntityModelShadowPass entityShadowPass = new EntityModelShadowPass();
    /** v1.12.0: true dynamic per-ray volumetric optical engine (refraction/reflection/dispersion). */
    private static final java.util.Comparator<VolumetricBeam> SECONDARY_ORDER =
            java.util.Comparator.nullsLast(java.util.Comparator.comparingDouble(VolumetricBeam::originX)
                    .thenComparingDouble(VolumetricBeam::originY)
                    .thenComparingDouble(VolumetricBeam::originZ)
                    .thenComparingDouble(b -> b.axis().x)
                    .thenComparingDouble(b -> b.axis().y)
                    .thenComparingDouble(b -> b.axis().z)
                    .thenComparingDouble(VolumetricBeam::range)
                    .thenComparingDouble(VolumetricBeam::angleDeg));
    private final java.util.ArrayList<VolumetricBeam> batch = new java.util.ArrayList<>();
    private long lastOpticalError;
    private final DynamicOpticalRayPass dynamicOptics = new DynamicOpticalRayPass();

    // Vertex shader uniforms
    private int uniformViewProj = -1;
    private int uniformApex = -1;
    private int uniformSideScaled = -1;
    private int uniformSide2Scaled = -1;
    private int uniformAxisScaled = -1;
    // Fragment shader uniforms
    private int uniformSceneDepth = -1;
    private int uniformMirrorPass, uniformMirrorData, uniformHdrCapture;
    private int uniformFullDepth = -1;
    private int uniformPromoteFullDepth = -1;
    private int uniformVoxelTex = -1;
    private int uniformHasVoxelGrid = -1;
    private int uniformCamMinusVoxelMin = -1;
    private int uniformVoxelSize = -1;
    private int uniformTexelBase = -1;
    private int uniformOccCutTex = -1;
    private int uniformOccCol1Tex = -1;
    private int uniformOccCol2Tex = -1;
    private int uniformSceneColor = -1;
    private int uniformInvView = -1;
    private int uniformSurfaceLightEnabled = -1;
    private int uniformSurfaceLightIntensity = -1;
    private int uniformWorldOriginCamRel = -1;
    private int uniformResolution = -1;
    private int uniformReverseZ = -1;
    private int uniformInvProj = -1;
    private int uniformFogColor = -1;
    private int uniformSoftDepth = -1;
    private int uniformIntensity = -1;
    private int uniformMaxOpacity = -1;
    private int uniformEdgeSharpness = -1;
    private int uniformHasOcclusion = -1;
    private int uniformAxis = -1;
    private int uniformSide = -1;
    private int uniformSide2 = -1;
    private int uniformCosHalf = -1;
    private int uniformTanHalf = -1;
    private int uniformConeLen = -1;
    private int uniformAxialStart = -1;
    private int uniformAxialOrigin = -1;
    private int uniformBrightness = -1;
    private int uniformBaseColor = -1;
    private int uniformTime = -1;
    private int uniformWaterScatterBoost = -1;
    private int uniformBeamUnderwater = -1;
    private int uniformHasClipPlane = -1;
    private int uniformClipPlane = -1;
    private int uniformHasClipPlane2 = -1;
    private int uniformClipPlane2 = -1;
    private int uniformGlassInterior = -1;
    private int uniformCamWorld = -1;
    private int uniformAxialPathOffset = -1;
    private int uniformTotalRange = -1;
    private int uniformNormOverride = -1;
    private int uniformAspectY = -1;

    private final FloatBuffer matrixBuffer = BufferUtils.createFloatBuffer(16);
    private final FloatBuffer matrix3Buffer = BufferUtils.createFloatBuffer(9);
    private final Vector3f fogColor = new Vector3f();

    private boolean loggedFirstDraw;
    private boolean loggedDepthUnavailable;
    private boolean loggedFallbackProjection;
    private boolean loggedDepthFallback;

    public boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            int vertexShader = compileShader(GL20.GL_VERTEX_SHADER, "mcoo_iris_beam.vsh", VERTEX_SHADER);
            int fragmentShader = compileShader(GL20.GL_FRAGMENT_SHADER, "mcoo_iris_beam.fsh", FRAGMENT_SHADER);
            program = linkProgram("mcoo_iris_beam", vertexShader, fragmentShader);

            uniformViewProj = GlStateManager._glGetUniformLocation(program, "uViewProj");
            uniformApex = GlStateManager._glGetUniformLocation(program, "uApex");
            uniformSideScaled = GlStateManager._glGetUniformLocation(program, "uSideScaled");
            uniformSide2Scaled = GlStateManager._glGetUniformLocation(program, "uSide2Scaled");
            uniformAxisScaled = GlStateManager._glGetUniformLocation(program, "uAxisScaled");

            uniformSceneDepth = GlStateManager._glGetUniformLocation(program, "uSceneDepth");
            uniformMirrorPass = GlStateManager._glGetUniformLocation(program, "uMirrorPass");
            uniformHdrCapture = GlStateManager._glGetUniformLocation(program, "uHdrCapture");
            uniformMirrorData = GlStateManager._glGetUniformLocation(program, "uMirrorData");
            uniformFullDepth = GlStateManager._glGetUniformLocation(program, "uFullDepth");
            uniformPromoteFullDepth = GlStateManager._glGetUniformLocation(program, "uPromoteFullDepth");
            uniformVoxelTex = GlStateManager._glGetUniformLocation(program, "uVoxelTex");
            uniformHasVoxelGrid = GlStateManager._glGetUniformLocation(program, "uHasVoxelGrid");
            uniformCamMinusVoxelMin = GlStateManager._glGetUniformLocation(program, "uCamMinusVoxelMin");
            uniformVoxelSize = GlStateManager._glGetUniformLocation(program, "uVoxelSize");
            uniformTexelBase = GlStateManager._glGetUniformLocation(program, "uTexelBase");
            uniformOccCutTex = GlStateManager._glGetUniformLocation(program, "uOccCutTex");
            uniformOccCol1Tex = GlStateManager._glGetUniformLocation(program, "uOccCol1Tex");
            uniformOccCol2Tex = GlStateManager._glGetUniformLocation(program, "uOccCol2Tex");
            uniformSceneColor = GlStateManager._glGetUniformLocation(program, "uSceneColor");
            uniformInvView = GlStateManager._glGetUniformLocation(program, "uInvView");
            uniformSurfaceLightEnabled = GlStateManager._glGetUniformLocation(program, "uSurfaceLightEnabled");
            uniformSurfaceLightIntensity = GlStateManager._glGetUniformLocation(program, "uSurfaceLightIntensity");
            uniformWorldOriginCamRel = GlStateManager._glGetUniformLocation(program, "uWorldOriginCamRel");
            uniformResolution = GlStateManager._glGetUniformLocation(program, "uResolution");
            uniformReverseZ = GlStateManager._glGetUniformLocation(program, "uReverseZ");
            uniformInvProj = GlStateManager._glGetUniformLocation(program, "uInvProj");
            uniformFogColor = GlStateManager._glGetUniformLocation(program, "uFogColor");
            uniformSoftDepth = GlStateManager._glGetUniformLocation(program, "uSoftDepth");
            uniformIntensity = GlStateManager._glGetUniformLocation(program, "uIntensity");
            uniformMaxOpacity = GlStateManager._glGetUniformLocation(program, "uMaxOpacity");
            uniformEdgeSharpness = GlStateManager._glGetUniformLocation(program, "uEdgeSharpness");
            uniformHasOcclusion = GlStateManager._glGetUniformLocation(program, "uHasOcclusion");
            uniformAxis = GlStateManager._glGetUniformLocation(program, "uAxis");
            uniformSide = GlStateManager._glGetUniformLocation(program, "uSide");
            uniformSide2 = GlStateManager._glGetUniformLocation(program, "uSide2");
            uniformCosHalf = GlStateManager._glGetUniformLocation(program, "uCosHalf");
            uniformTanHalf = GlStateManager._glGetUniformLocation(program, "uTanHalf");
            uniformConeLen = GlStateManager._glGetUniformLocation(program, "uConeLen");
            uniformAxialStart = GlStateManager._glGetUniformLocation(program, "uAxialStart");
            uniformAxialOrigin = GlStateManager._glGetUniformLocation(program, "uAxialOrigin");
            uniformBrightness = GlStateManager._glGetUniformLocation(program, "uBrightness");
            uniformBaseColor = GlStateManager._glGetUniformLocation(program, "uBaseColor");
            uniformTime = GlStateManager._glGetUniformLocation(program, "uTime");
            uniformWaterScatterBoost = GlStateManager._glGetUniformLocation(program, "uWaterScatterBoost");
            uniformBeamUnderwater = GlStateManager._glGetUniformLocation(program, "uBeamUnderwater");
            uniformHasClipPlane = GlStateManager._glGetUniformLocation(program, "uHasClipPlane");
            uniformClipPlane = GlStateManager._glGetUniformLocation(program, "uClipPlane");
            uniformHasClipPlane2 = GlStateManager._glGetUniformLocation(program, "uHasClipPlane2");
            uniformClipPlane2 = GlStateManager._glGetUniformLocation(program, "uClipPlane2");
            uniformGlassInterior = GlStateManager._glGetUniformLocation(program, "uGlassInterior");
            uniformCamWorld = GlStateManager._glGetUniformLocation(program, "uCamWorld");
            uniformAxialPathOffset = GlStateManager._glGetUniformLocation(program, "uAxialPathOffset");
            uniformTotalRange = GlStateManager._glGetUniformLocation(program, "uTotalRange");
            uniformNormOverride = GlStateManager._glGetUniformLocation(program, "uNormOverride");
            uniformAspectY = GlStateManager._glGetUniformLocation(program, "uAspectY");

            if (program <= 0) {
                throw new IllegalStateException("VolumetricBeamRenderer program creation failed");
            }
            if (uniformViewProj < 0 || uniformApex < 0 || uniformSideScaled < 0
                    || uniformSide2Scaled < 0 || uniformAxisScaled < 0
                    || uniformSceneDepth < 0 || uniformFullDepth < 0 || uniformVoxelTex < 0
                    || uniformHasVoxelGrid < 0 || uniformCamMinusVoxelMin < 0
                    || uniformVoxelSize < 0 || uniformTexelBase < 0
                    || uniformOccCutTex < 0 || uniformOccCol1Tex < 0
                    || uniformOccCol2Tex < 0 || uniformResolution < 0 || uniformReverseZ < 0
                    || uniformInvProj < 0 || uniformFogColor < 0 || uniformSoftDepth < 0
                    || uniformIntensity < 0 || uniformMaxOpacity < 0 || uniformEdgeSharpness < 0
                    || uniformHasOcclusion < 0 || uniformAxis < 0 || uniformSide < 0
                    || uniformSide2 < 0 || uniformCosHalf < 0 || uniformTanHalf < 0
                    || uniformConeLen < 0 || uniformAxialStart < 0 || uniformAxialOrigin < 0
                    || uniformBrightness < 0 || uniformBaseColor < 0
                    || uniformTime < 0 || uniformWaterScatterBoost < 0 || uniformBeamUnderwater < 0
                    || uniformHasClipPlane < 0 || uniformClipPlane < 0
                    || uniformHasClipPlane2 < 0 || uniformClipPlane2 < 0
                    || uniformGlassInterior < 0 || uniformCamWorld < 0
                    || uniformAxialPathOffset < 0 || uniformTotalRange < 0
                    || uniformNormOverride < 0 || uniformAspectY < 0
                    || uniformSceneColor < 0 || uniformInvView < 0
                    || uniformSurfaceLightEnabled < 0 || uniformSurfaceLightIntensity < 0
                    || uniformWorldOriginCamRel < 0) {
                throw new IllegalStateException("VolumetricBeamRenderer shader uniform missing");
            }

            FloatBuffer cone = buildUnitCone();
            int coneFloats = cone.remaining();
            vao = GlStateManager._glGenVertexArrays();
            vbo = GlStateManager._glGenBuffers();
            if (vao <= 0 || vbo <= 0) {
                throw new IllegalStateException("VolumetricBeamRenderer VAO/VBO creation failed");
            }
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, cone, GL15.GL_STATIC_DRAW);
            GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false,
                    FLOATS_PER_VERTEX * Float.BYTES, 0L);
            GlStateManager._enableVertexAttribArray(0);
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);

            ensureOcclusionTextures(IrisAddonConfig.beamGridSize());

            initialized = true;
            LOGGER.info("VolumetricBeamRenderer: 通用体积光锥程序编译完成（program={}, vao={}, vbo={}, "
                            + "coneFloats={}, coneVertices={}, segments={}, occTex={}/{}/{} {}x{} RGBA32F GL_LINEAR）",
                    program, vao, vbo, coneFloats, CONE_VERTEX_COUNT, CONE_SEGMENTS,
                    occCutTexture, occCol1Texture, occCol2Texture, occlusionSize, occlusionSize);
            return true;
        } catch (Throwable throwable) {
            failed = true;
            LOGGER.error("VolumetricBeamRenderer: 初始化失败，Iris 光束停用", throwable);
            destroy();
            return false;
        }
    }

    /**
     * 单位圆锥：顶点 (0,0,0)，底面 z=1、半径 1；侧面 + 远端封盖。
     * 逆时针外法线（CCW），配合 {@code glCullFace(GL_FRONT)} 只画背面。
     */
    private static FloatBuffer buildUnitCone() {
        FloatBuffer buffer = BufferUtils.createFloatBuffer(CONE_VERTEX_COUNT * FLOATS_PER_VERTEX);
        float[] cos = new float[CONE_SEGMENTS];
        float[] sin = new float[CONE_SEGMENTS];
        for (int i = 0; i < CONE_SEGMENTS; i++) {
            double angle = Math.PI * 2.0 * i / CONE_SEGMENTS;
            cos[i] = (float) Math.cos(angle);
            sin[i] = (float) Math.sin(angle);
        }
        for (int i = 0; i < CONE_SEGMENTS; i++) {
            int j = (i + 1) % CONE_SEGMENTS;
            buffer.put(0.0F).put(0.0F).put(0.0F);
            buffer.put(cos[j]).put(sin[j]).put(1.0F);
            buffer.put(cos[i]).put(sin[i]).put(1.0F);
        }
        for (int i = 0; i < CONE_SEGMENTS; i++) {
            int j = (i + 1) % CONE_SEGMENTS;
            buffer.put(cos[i]).put(sin[i]).put(1.0F);
            buffer.put(cos[j]).put(sin[j]).put(1.0F);
            buffer.put(0.0F).put(0.0F).put(1.0F);
        }
        buffer.flip();
        return buffer;
    }

    /** 三张独立 G×G RGBA32F 遮挡纹理；尺寸变化（beam.gridSize 热重载）时重建。 */
    private void ensureOcclusionTextures(int size) {
        if (size <= 0) {
            size = IrisAddonConfig.DEFAULT_GRID_SIZE;
        }
        if (occlusionSize == size
                && occCutTexture > 0 && occCol1Texture > 0 && occCol2Texture > 0) {
            return;
        }
        destroyOcclusionTextures();
        occCutTexture = createOcclusionTexture("mcoo_beam_occ_cut", size);
        occCol1Texture = createOcclusionTexture("mcoo_beam_occ_col1", size);
        occCol2Texture = createOcclusionTexture("mcoo_beam_occ_col2", size);
        occlusionSize = size;
        LOGGER.info("光束遮挡纹理已分配：3 张独立 {}×{} RGBA32F（GL_LINEAR / GL_CLAMP_TO_EDGE）", size, size);
    }

    private int createOcclusionTexture(String label, int size) {
        int texture = GlStateManager._genTexture();
        if (texture <= 0) {
            throw new IllegalStateException(label + " glGenTextures returned 0");
        }
        // Bypass GlStateManager's binding cache: bind 0 first, then the real texture.
        GlStateManager._activeTexture(GL13.GL_TEXTURE1);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        if (prevPbo != 0) {
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        }
        try {
            resetUnpackState();
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA32F, size, size,
                    0, GL11.GL_RGBA, GL11.GL_FLOAT, (FloatBuffer) null);
        } finally {
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            if (prevPbo != 0) {
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
            }
        }
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        return texture;
    }

    private void destroyOcclusionTextures() {
        occCutTexture = deleteTexture(occCutTexture);
        occCol1Texture = deleteTexture(occCol1Texture);
        occCol2Texture = deleteTexture(occCol2Texture);
        occlusionSize = -1;
    }

    private static int deleteTexture(int texture) {
        if (texture > 0) {
            try {
                GlStateManager._deleteTexture(texture);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
        }
        return -1;
    }

    /** 共享 3D 体素网格（供 Bloom EmissionMask 共用，区分玻璃/水与半透明玩家实体）。 */
    public GpuVoxelGrid voxelGrid() {
        return voxelGrid;
    }

    /** 每帧在主渲染前按需更新一次 3D 环绕体素滑窗。 */
    public void syncVoxelGrid(Minecraft minecraft) {
        if (minecraft == null || minecraft.level == null || minecraft.player == null) {
            return;
        }
        if (voxelGrid.ensureInitialized()) {
            voxelGrid.update(minecraft.level, minecraft.player.getX(),
                    minecraft.player.getY(), minecraft.player.getZ());
        }
    }

    /** 在 final pass 之后绘制本帧全部光束。无候选时立即返回（零 GPU 开销）。 */
    public void render(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets) {
        List<VolumetricBeam> candidates = VolumetricBeamCollector.candidates();
        if (candidates.isEmpty() || pipeline == null || renderTargets == null) {
            return;
        }
        if (!IrisAddonConfig.beamEnabled()) {
            VolumetricBeamCollector.clear();
            return;
        }
        if (!ensureInitialized()) {
            VolumetricBeamCollector.clear();
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.gameRenderer == null) {
            VolumetricBeamCollector.clear();
            return;
        }
        RenderTarget mainTarget = minecraft.gameRenderer.mainRenderTarget();
        Camera camera = minecraft.gameRenderer.mainCamera();
        if (mainTarget == null || camera == null) {
            VolumetricBeamCollector.clear();
            return;
        }
        int width = mainTarget.width;
        int height = mainTarget.height;
        if (width <= 0 || height <= 0) {
            VolumetricBeamCollector.clear();
            return;
        }
        RenderTargets targets = IrisPipelineAccess.renderTargets(pipeline);
        if (targets == null) {
            VolumetricBeamCollector.clear();
            return;
        }
        GpuTexture depthTexture = selectDepthTexture(targets);
        if (!(depthTexture instanceof GlTexture glDepth) || glDepth.glId() <= 0) {
            logDepthUnavailable("深度纹理不可用: " + IrisPipelineAccess.describeTexture(depthTexture));
            VolumetricBeamCollector.clear();
            return;
        }
        int depthId = glDepth.glId();
        GpuTexture fullDepthTexture = targets.getDepthTexture();
        int fullDepthId = (fullDepthTexture instanceof GlTexture glFull && !fullDepthTexture.isClosed() && glFull.glId() > 0)
                ? glFull.glId() : depthId;
        String depthSource = depthTexture == targets.getDepthTextureNoTranslucents()
                ? "depthtex1(noTranslucents)" : "depthtex0(scene)";
        if ("depthtex0(scene)".equals(depthSource) && !loggedDepthFallback) {
            loggedDepthFallback = true;
            LOGGER.warn("VolumetricBeamRenderer: depthtex1 不可用，遮挡采样退回 depthtex0");
        }

        Matrix4fc projection = IrisPipelineAccess.projection();
        boolean reverseZ = IrisPipelineAccess.reverseZ(pipeline);
        if (projection == null || !finite(projection)) {
            projection = fallbackProjection(camera, width, height);
            reverseZ = false;
            if (!loggedFallbackProjection) {
                loggedFallbackProjection = true;
                LOGGER.warn("VolumetricBeamRenderer: Iris 捕获投影矩阵不可用，改用 Camera FOV 标准 Z 投影");
            }
        }
        Matrix4f inverseProjection;
        try {
            inverseProjection = new Matrix4f(projection).invert();
        } catch (Throwable throwable) {
            LOGGER.warn("VolumetricBeamRenderer: 投影矩阵不可逆", throwable);
            VolumetricBeamCollector.clear();
            return;
        }
        Matrix4f viewMatrix = IrisPipelineAccess.viewMatrix(camera);
        Matrix4f invView;
        try {
            invView = new Matrix4f(viewMatrix).invert();
        } catch (Throwable throwable) {
            viewMatrix = camera.getViewRotationMatrix(new Matrix4f());
            invView = new Matrix4f(viewMatrix).invert();
        }
        Matrix4f viewProjection = new Matrix4f(projection).mul(viewMatrix);
        float farPlane = farPlane(inverseProjection, IrisPipelineAccess.projectionReverseZ(projection));

        Vec3 eye = camera.position();
        readFogColor(minecraft.level, fogColor);

        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        GlFramebuffer screenTarget = renderTargets.screenFramebuffer();
        if (screenTarget == null) {
            VolumetricBeamCollector.clear();
            return;
        }
        int drawnBeams = 0;
        int mirror = 0;
        try {
            ensureOcclusionTextures(IrisAddonConfig.beamGridSize());
            boolean entityDepthAuthoritative = false;
            if (IrisAddonConfig.beamEntityOcclusionEnabled()) {
                entityShadowPass.beginFrame(minecraft, minecraft.level, BeamEntityOccluder.currentPartialTick());
                if (depthId != fullDepthId && depthTexture.getWidth(0) == width && depthTexture.getHeight(0) == height) {
                    depthId = entityShadowPass.mergeSceneDepth(minecraft.level, camera, eye, viewProjection,
                            depthId, width, height, reverseZ);
                    entityDepthAuthoritative = entityShadowPass.hasAuthoritativeSceneDepth();
                }
            }
            IrisPipelineAccess.forceBindFramebuffer(screenTarget);
            GlStateManager._viewport(0, 0, width, height);
            GlStateManager._disableScissorTest();

            // Iris opaque depth -> unit 0
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(depthId);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL30.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);

            // Occlusion textures -> units 1..3 (three separate textures, never rows).
            bindTextureUnit(GL13.GL_TEXTURE1, occCutTexture);
            bindTextureUnit(GL13.GL_TEXTURE2, occCol1Texture);
            bindTextureUnit(GL13.GL_TEXTURE3, occCol2Texture);

            // Full depth (depthtex0, includes translucent players) -> unit 6
            GlStateManager._activeTexture(GL13.GL_TEXTURE6);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(fullDepthId);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL30.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);

            // 3D voxel grid -> unit 5 (for distinguishing glass/water vs translucent players)
            boolean voxelReady = voxelGrid.isReady();
            if (voxelReady) {
                GlStateManager._activeTexture(GL13.GL_TEXTURE5);
                GL11.glBindTexture(GL12.GL_TEXTURE_3D, voxelGrid.textureId());
            }
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);

            // Round 2A: copy the finished scene colour once, before any beam writes to
            // mainRenderTarget, so the deferred spot light can read the real block
            // texture without ever reading and writing the same target.
            boolean sceneCopied = false;
            if (IrisAddonConfig.beamSurfaceLightEnabled()) {
                sceneCopied = renderTargets.ensureSceneColorCopy(width, height)
                        && renderTargets.copySceneColor(width, height);
            }

            mirror = mirrorTexture(pipeline, targets, width, height);
            if (mirror > 0) bindTextureUnit(GL13.GL_TEXTURE9, mirror);
            beginBeamState();
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glUseProgram(program);
            matrixBuffer.clear();
            viewProjection.get(matrixBuffer);
            GL20.glUniformMatrix4fv(uniformViewProj, false, matrixBuffer);
            matrixBuffer.clear();
            inverseProjection.get(matrixBuffer);
            GL20.glUniformMatrix4fv(uniformInvProj, false, matrixBuffer);
            matrixBuffer.clear();
            invView.get(matrixBuffer);
            GL20.glUniformMatrix4fv(uniformInvView, false, matrixBuffer);
            GL20.glUniform1i(uniformSceneDepth, 0);
            GL20.glUniform1i(uniformFullDepth, 6);
            if (uniformPromoteFullDepth >= 0) {
                GL20.glUniform1i(uniformPromoteFullDepth, entityDepthAuthoritative ? 0 : 1);
            }
            GL20.glUniform1i(uniformMirrorPass, 0);
            GL20.glUniform1i(uniformMirrorData, 9);
            GL20.glUniform1i(uniformVoxelTex, 5);
            GL20.glUniform1i(uniformHasVoxelGrid, voxelReady ? 1 : 0);
            if (voxelReady) {
                GL20.glUniform3f(uniformCamMinusVoxelMin,
                        (float) (eye.x - voxelGrid.minBlockX()),
                        (float) (eye.y - voxelGrid.minBlockY()),
                        (float) (eye.z - voxelGrid.minBlockZ()));
                GL20.glUniform3i(uniformVoxelSize,
                        voxelGrid.maxBlockX() - voxelGrid.minBlockX() + 1,
                        voxelGrid.maxBlockY() - voxelGrid.minBlockY() + 1,
                        voxelGrid.maxBlockZ() - voxelGrid.minBlockZ() + 1);
                GL20.glUniform3i(uniformTexelBase,
                        voxelGrid.texelBaseX(), voxelGrid.texelBaseY(), voxelGrid.texelBaseZ());
            }
            GL20.glUniform1i(uniformOccCutTex, 1);
            GL20.glUniform1i(uniformOccCol1Tex, 2);
            GL20.glUniform1i(uniformOccCol2Tex, 3);
            GL20.glUniform1i(uniformSceneColor, 4);
            GL20.glUniform1i(uniformSurfaceLightEnabled, sceneCopied ? 1 : 0);
            GL20.glUniform1f(uniformSurfaceLightIntensity, IrisAddonConfig.beamSurfaceLightIntensity());
            GL20.glUniform2f(uniformResolution, (float) width, (float) height);
            GL20.glUniform1i(uniformReverseZ, reverseZ ? 1 : 0);
            GL20.glUniform3f(uniformFogColor, fogColor.x, fogColor.y, fogColor.z);
            GL20.glUniform1f(uniformSoftDepth, SOFT_DEPTH);
            GL20.glUniform1f(uniformIntensity, INTENSITY_BASE * IrisAddonConfig.beamIntensity());
            GL20.glUniform1f(uniformMaxOpacity, IrisAddonConfig.beamMaxOpacity());
            GL20.glUniform1f(uniformEdgeSharpness, IrisAddonConfig.beamEdgeSharpness());
            GL20.glUniform1f(uniformTime,
                    (float) ((System.nanoTime() - TIME_ORIGIN_NANOS) * 1.0e-9));
            GL20.glUniform1f(uniformWaterScatterBoost, IrisAddonConfig.beamWaterScatterBoost());
            GL20.glUniform3f(uniformCamWorld,
                    (float) (eye.x - Math.floor(eye.x / 4096.0) * 4096.0),
                    (float) (eye.y - Math.floor(eye.y / 4096.0) * 4096.0),
                    (float) (eye.z - Math.floor(eye.z / 4096.0) * 4096.0));

            boolean gpuMode = IrisAddonConfig.beamOcclusionGpu() && voxelGrid.isReady();
            // Entity shadow capture may re-enter renderer callbacks. Freeze the batch
            // for both passes so nested submissions cannot invalidate iteration.
            batch.clear();
            batch.addAll(candidates);
            int primaryCount = batch.size();
            for (int i = 0; i < primaryCount; i++) {
                VolumetricBeam beam = batch.get(i);
                if (beam == null) {
                    continue;
                }
                boolean gpuBaked = false;
                if (gpuMode && voxelGrid.coversForBake(beam.originX(), beam.originY(), beam.originZ())) {
                    int entityShadowStatus = EntityModelShadowPass.SHADOW_NONE;
                    if (IrisAddonConfig.beamEntityOcclusionEnabled()) {
                        entityShadowStatus = entityShadowPass.bakeForBeam(beam, minecraft.level);
                    }
                    int entityShadowTexture = entityShadowStatus == EntityModelShadowPass.SHADOW_TEXTURE
                            ? entityShadowPass.textureId() : 0;
                    boolean allowEntityBoxFallback =
                            entityShadowStatus == EntityModelShadowPass.SHADOW_FAILED;
                    gpuBaked = gpuOcclusion.bake(beam, voxelGrid, entityShadowTexture,
                            allowEntityBoxFallback);
                    // The bake pass rebinds FBO / program / VAO and disables cull, blend
                    // and depth: restore everything the cone draw relies on (also after a
                    // failed bake, which may have touched GL state already).
                    IrisPipelineAccess.forceBindFramebuffer(screenTarget);
                    GlStateManager._viewport(0, 0, width, height);
                    GlStateManager._glUseProgram(program);
                    GlStateManager._glBindVertexArray(vao);
                    beginBeamState();
                    if (gpuBaked) {
                        bindTextureUnit(GL13.GL_TEXTURE1, gpuOcclusion.cutTexture());
                        bindTextureUnit(GL13.GL_TEXTURE2, gpuOcclusion.color1Texture());
                        bindTextureUnit(GL13.GL_TEXTURE3, gpuOcclusion.color2Texture());
                    }
                    if (voxelReady) {
                        GlStateManager._activeTexture(GL13.GL_TEXTURE5);
                        GL11.glBindTexture(GL12.GL_TEXTURE_3D, voxelGrid.textureId());
                        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
                    }
                }
                if (drawBeam(beam, eye, farPlane, gpuBaked)) {
                    drawnBeams++;
                    if (mirror > 0) {
                        GL20.glUniform1i(uniformMirrorPass, 1);
                        try {
                            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);
                            HdrLightCapture.replay(uniformHdrCapture, 3);
                        } finally {
                            GL20.glUniform1i(uniformMirrorPass, 0);
                        }
                    }
                }
            }
            // No secondary probe, material lookup or trace may interrupt primary draws.
            dynamicOptics.beginFrame(primaryCount);
            dynamicOptics.mapStats = gpuOcclusion;
            LabMaterials.beginFrame();
            if (IrisAddonConfig.beamRefractionEnabled() || IrisAddonConfig.reflection()) {
                // Submission order can change with camera orientation. At saturation
                // a stationary light must not randomly lose its share to a different lamp.
                if (primaryCount > 1) batch.sort(SECONDARY_ORDER);
                for (int i = 0; i < primaryCount && !dynamicOptics.segmentBudgetFull(); i++) {
                    VolumetricBeam beam = batch.get(i);
                    if (beam == null) continue;
                    try {
                        dynamicOptics.traceSecondary(beam, minecraft.level, voxelGrid, entityShadowPass, eye);
                    } catch (RuntimeException failure) {
                        long now = System.nanoTime();
                        if (lastOpticalError == 0 || now - lastOpticalError > 5_000_000_000L) {
                            lastOpticalError = now;
                            LOGGER.warn("跳过异常灯具的次级光线，保留入射光", failure);
                        }
                    }
                }
            }
            if (dynamicOptics.hasGeometry()) {
                // Render all dynamic optical capsules + surface splats smoothly onto
                // mainRenderTarget in one unified composite pass per frame.
                dynamicOptics.renderAndComposite(width, height, depthId,
                        entityDepthAuthoritative ? depthId : fullDepthId,
                        sceneCopied ? renderTargets.sceneColorCopyTexture() : 0,
                        viewProjection, inverseProjection, invView, reverseZ,
                        voxelGrid, eye, fogColor, screenTarget, sceneCopied);
            }

            if (!loggedFirstDraw && drawnBeams > 0) {
                loggedFirstDraw = true;
                LOGGER.info("Iris 通用体积光锥 Pass 已激活：candidates={} drawnBeams={} intervals={} "
                                + "target=mainRenderTarget({}x{}) depthSource={} reverseZ={} farPlane={} "
                                + "occlusionMode={} grid={} surfaceLight={} intensity={} edgeSharpness={} maxOpacity={}",
                        candidates.size(), drawnBeams, INTERVALS, width, height, depthSource, reverseZ,
                        farPlane, gpuMode ? "gpu(3d-voxel-dda)" : "cpu(2d-disk)",
                        gpuMode ? gpuOcclusion.gridSize() : occlusionSize,
                        sceneCopied, IrisAddonConfig.beamIntensity(),
                        IrisAddonConfig.beamEdgeSharpness(), IrisAddonConfig.beamMaxOpacity());
            }
        } catch (Throwable throwable) {
            HdrLightCapture.invalidate();
            LOGGER.error("Iris 光束 Pass 绘制失败（已捕获，不影响 HUD/GUI）", throwable);
        } finally {
            voxelGrid.clearTraceSections();
            batch.clear();
            if (mirror > 0) {
                GlStateManager._activeTexture(GL13.GL_TEXTURE9);
                GlStateManager._bindTexture(0);
            }
            endBeamState();
            GlStateManager._activeTexture(GL13.GL_TEXTURE6);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE5);
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
            VolumetricBeamCollector.clear();
        }
    }

    // Complementary stores world normals and final Fresnel weight in signed colortex4.
    private static int mirrorTexture(IrisRenderingPipeline pipeline, RenderTargets targets, int w, int h) {
        if (!IrisAddonConfig.beamMirror() || !IrisAddonConfig.pbr() || targets.getRenderTargetCount() <= 4) return 0;
        String pack = IrisPipelineAccess.packName().toLowerCase(java.util.Locale.ROOT);
        if (!pack.contains("complementary") && !pack.contains("euphoria")) return 0;
        var data = targets.get(4);
        if (data == null || data.getWidth() != w || data.getHeight() != h
                || !"RGBA8_SNORM".equals(data.getInternalFormat().toString())) return 0;
        return pipeline.getFlippedAfterTranslucent().contains(4) ? data.getAltTexture() : data.getMainTexture();
    }

    private static void bindTextureUnit(int unit, int texture) {
        GlStateManager._activeTexture(unit);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
    }

    /**
     * 画一盏灯：逐灯 uniform + 遮挡纹理绑定 + 一次 drawArrays。
     *
     * @param gpuOcclusionBound {@code true} 表示调用方刚刚用 GPU DDA 烘焙好这盏灯的
     *                          {@code color0/1/2} 并已绑定到 unit 1..3，这里不再上传 CPU 圆盘数据
     */
    private boolean drawBeam(VolumetricBeam beam, Vec3 eye, float farPlane, boolean gpuOcclusionBound) {
        float brightness = beam.brightness();
        if (!(brightness > 0.0F) || Float.isNaN(brightness)) {
            return false;
        }
        Vector3f axis = new Vector3f(beam.axis()).normalize();
        Vector3f[] basis = beam.basis();
        Vector3f side = basis[0];
        Vector3f side2 = basis[1];
        float aspectY = Math.max(0.25F, beam.aspectY());

        float tanHalf = beam.tanHalf();
        if (!(tanHalf > 0.0F) || !Float.isFinite(tanHalf)) {
            return false;
        }
        float cosHalf = (float) (1.0 / Math.sqrt(1.0 + (double) tanHalf * tanHalf));
        float coneLen = beam.coneLength();
        float renderLength = Math.min(coneLen, farPlane * FAR_PLANE_MARGIN);
        renderLength = Math.max(renderLength, MIN_RENDER_LENGTH);

        Vector3f apex = new Vector3f(
                (float) (beam.originX() - eye.x),
                (float) (beam.originY() - eye.y),
                (float) (beam.originZ() - eye.z))
                .fma(beam.startOffset(), axis);
        Vector3f originCamRel = new Vector3f(apex).fma(-beam.startOffset(), axis);

        float radiusScale = tanHalf * renderLength;
        Vector3f sideScaled = new Vector3f(side).mul(radiusScale);
        Vector3f side2Scaled = new Vector3f(side2).mul(radiusScale * aspectY);
        Vector3f axisScaled = new Vector3f(axis).mul(renderLength);

        GL20.glUniform3f(uniformApex, apex.x, apex.y, apex.z);
        GL20.glUniform3f(uniformSideScaled, sideScaled.x, sideScaled.y, sideScaled.z);
        GL20.glUniform3f(uniformSide2Scaled, side2Scaled.x, side2Scaled.y, side2Scaled.z);
        GL20.glUniform3f(uniformAxisScaled, axisScaled.x, axisScaled.y, axisScaled.z);

        GL20.glUniform3f(uniformAxis, axis.x, axis.y, axis.z);
        GL20.glUniform3f(uniformSide, side.x, side.y, side.z);
        GL20.glUniform3f(uniformSide2, side2.x, side2.y, side2.z);
        GL20.glUniform1f(uniformCosHalf, cosHalf);
        GL20.glUniform1f(uniformTanHalf, tanHalf);
        GL20.glUniform1f(uniformConeLen, coneLen);
        float axialOrigin = Math.max(0.0F, -beam.startOffset());
        float axialStart = axialOrigin;
        if (beam.clipPlane() != null) {
            // A tilted water/glass interface plane cuts the cone mouth obliquely: the
            // upstream half of the elliptical mouth lies behind the perpendicular mouth
            // plane (axial < -startOffset). Extend the geometry bound back toward the
            // apex so the analytic clip plane - not the axial slab - shapes the mouth.
            float mouthR = axialOrigin * tanHalf * Math.max(aspectY, 1.0F);
            axialStart = Math.max(0.0F, axialOrigin - mouthR * 3.5F - 0.5F);
        }
        GL20.glUniform1f(uniformAxialStart, axialStart);
        GL20.glUniform1f(uniformAxialOrigin, axialOrigin);
        GL20.glUniform1f(uniformBrightness, brightness);
        GL20.glUniform3f(uniformBaseColor, beam.baseR(), beam.baseG(), beam.baseB());
        GL20.glUniform3f(uniformWorldOriginCamRel,
                originCamRel.x, originCamRel.y, originCamRel.z);
        GL20.glUniform1f(uniformAxialPathOffset, beam.axialPathOffset());
        GL20.glUniform1f(uniformTotalRange, Math.max(1.0F, beam.totalRange()));
        GL20.glUniform1f(uniformNormOverride, beam.normOverride());
        GL20.glUniform1f(uniformAspectY, aspectY);
        GL20.glUniform1i(uniformBeamUnderwater, beam.underwater() ? 1 : 0);
        Vector4f clip = beam.clipPlane();
        if (clip != null) {
            float clipW = (float) (clip.x * eye.x + clip.y * eye.y + clip.z * eye.z + clip.w);
            GL20.glUniform1i(uniformHasClipPlane, 1);
            GL20.glUniform4f(uniformClipPlane, clip.x, clip.y, clip.z, clipW);
        } else {
            GL20.glUniform1i(uniformHasClipPlane, 0);
            GL20.glUniform4f(uniformClipPlane, 0.0f, 0.0f, 0.0f, 0.0f);
        }
        Vector4f clip2 = beam.clipPlane2();
        if (clip2 != null) {
            float clipW2 = (float) (clip2.x * eye.x + clip2.y * eye.y + clip2.z * eye.z + clip2.w);
            GL20.glUniform1i(uniformHasClipPlane2, 1);
            GL20.glUniform4f(uniformClipPlane2, clip2.x, clip2.y, clip2.z, clipW2);
        } else {
            GL20.glUniform1i(uniformHasClipPlane2, 0);
            GL20.glUniform4f(uniformClipPlane2, 0.0f, 0.0f, 0.0f, 0.0f);
        }
        GL20.glUniform1i(uniformGlassInterior, beam.glassInterior() ? 1 : 0);

        if (gpuOcclusionBound) {
            // The caller baked + bound this beam's GPU DDA occlusion map already.
            GL20.glUniform1i(uniformHasOcclusion, 1);
        } else {
            ConeOcclusion2D.Grid grid = beam.occlusion();
            if (grid != null && grid.size() == occlusionSize) {
                GL20.glUniform1i(uniformHasOcclusion, 1);
                uploadOcclusion(grid);
            } else {
                GL20.glUniform1i(uniformHasOcclusion, 0);
            }
        }

        GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, CONE_VERTEX_COUNT);
        HdrLightCapture.replay(uniformHdrCapture, CONE_VERTEX_COUNT);
        return true;
    }

    private FloatBuffer occUploadBuffer = BufferUtils.createFloatBuffer(0);

    private static void resetUnpackState() {
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
        GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
        GL12.glPixelStorei(GL12.GL_UNPACK_IMAGE_HEIGHT, 0);
        GL12.glPixelStorei(GL12.GL_UNPACK_SKIP_IMAGES, 0);
    }

    /** 把一盏灯的 2D 圆盘数据写进三张独立纹理（每帧每灯 3 次 glTexSubImage2D）。 */
    private void uploadOcclusion(ConeOcclusion2D.Grid grid) {
        int size = grid.size();
        int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        if (prevPbo != 0) {
            // ImmediatelyFast / Sodium / MC 26.2 可能残留已绑定的 PBO，不解绑直接传客户端指针会在驱动内崩溃！
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        }
        try {
            resetUnpackState();
            uploadTextureUnit(GL13.GL_TEXTURE1, occCutTexture, grid.cutCross(), size);
            uploadTextureUnit(GL13.GL_TEXTURE2, occCol1Texture, grid.color1(), size);
            uploadTextureUnit(GL13.GL_TEXTURE3, occCol2Texture, grid.color2(), size);
        } finally {
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            if (prevPbo != 0) {
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
            }
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        }
    }

    private void uploadTextureUnit(int unit, int texture, float[] data, int size) {
        int expected = size * size * 4;
        if (data == null || data.length < expected || texture <= 0) {
            return;
        }
        if (occUploadBuffer.capacity() < expected) {
            occUploadBuffer = BufferUtils.createFloatBuffer(expected);
        }
        occUploadBuffer.clear();
        occUploadBuffer.put(data, 0, expected);
        occUploadBuffer.flip();
        GlStateManager._activeTexture(unit);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, size, size,
                GL11.GL_RGBA, GL11.GL_FLOAT, occUploadBuffer);
    }

    private GpuTexture selectDepthTexture(RenderTargets targets) {
        GpuTexture noTranslucents = targets.getDepthTextureNoTranslucents();
        if (noTranslucents != null && !noTranslucents.isClosed()) {
            return noTranslucents;
        }
        return targets.getDepthTexture();
    }

    private void readFogColor(ClientLevel level, Vector3f out) {
        out.set(0.02F, 0.03F, 0.05F);
        if (level == null) {
            return;
        }
        try {
            Integer fog = level.environmentAttributes().getDimensionValue(EnvironmentAttributes.FOG_COLOR);
            Integer sky = level.environmentAttributes().getDimensionValue(EnvironmentAttributes.SKY_COLOR);
            if (fog != null) {
                out.set(((fog >> 16) & 0xFF) / 255.0F, ((fog >> 8) & 0xFF) / 255.0F, (fog & 0xFF) / 255.0F);
            }
            if (sky != null) {
                Vector3f skyColor = new Vector3f(((sky >> 16) & 0xFF) / 255.0F,
                        ((sky >> 8) & 0xFF) / 255.0F, (sky & 0xFF) / 255.0F);
                out.lerp(skyColor, 0.25F);
            }
            float skyDarken = level.getSkyDarken();
            float dark = 1.0F - Math.min(1.0F, skyDarken / 15.0F) * 0.45F;
            out.mul(dark);
        } catch (Throwable ignored) {
            // Dimension without those attributes / API drift: keep the safe colour.
        }
    }

    private void logDepthUnavailable(String reason) {
        if (loggedDepthUnavailable) {
            return;
        }
        loggedDepthUnavailable = true;
        LOGGER.warn("VolumetricBeamRenderer: 无法取得深度纹理，跳过光束绘制：{}", reason);
    }

    /** 从逆投影反推远平面距离（标准 Z 取 NDC +1，Reverse-Z 取 NDC -1）。 */
    private static float farPlane(Matrix4f inverseProjection, boolean reverseZ) {
        try {
            Vector4f far = new Vector4f(0.0F, 0.0F, reverseZ ? -1.0F : 1.0F, 1.0F);
            inverseProjection.transform(far);
            if (Math.abs(far.w) > 1.0e-6F) {
                float distance = Math.abs(far.z / far.w);
                if (Float.isFinite(distance) && distance > 1.0F && distance < 1.0e6F) {
                    return distance;
                }
            }
        } catch (Throwable ignored) {
            // Fall through to the safe value.
        }
        return 2048.0F;
    }

    private static int compileShader(int type, String label, String source) {
        int shader = GlStateManager.glCreateShader(type);
        GlStateManager.glShaderSource(shader, source);
        GlStateManager.glCompileShader(shader);
        if (GlStateManager.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) == 0) {
            String log = GlStateManager.glGetShaderInfoLog(shader, 8192);
            GlStateManager.glDeleteShader(shader);
            throw new IllegalStateException(label + " compile failed: " + log);
        }
        return shader;
    }

    private static int linkProgram(String label, int vertexShader, int fragmentShader) {
        int linked = GlStateManager.glCreateProgram();
        GlStateManager.glAttachShader(linked, vertexShader);
        GlStateManager.glAttachShader(linked, fragmentShader);
        GlStateManager.glLinkProgram(linked);
        GlStateManager.glDeleteShader(vertexShader);
        GlStateManager.glDeleteShader(fragmentShader);
        if (GlStateManager.glGetProgrami(linked, GL20.GL_LINK_STATUS) == 0) {
            String log = GlStateManager.glGetProgramInfoLog(linked, 8192);
            GlStateManager.glDeleteProgram(linked);
            throw new IllegalStateException(label + " link failed: " + log);
        }
        return linked;
    }

    private static boolean finite(Matrix4fc matrix) {
        float[] values = new float[16];
        new Matrix4f(matrix).get(values);
        for (float value : values) {
            if (!Float.isFinite(value)) {
                return false;
            }
        }
        return true;
    }

    private static Matrix4f fallbackProjection(Camera camera, int width, int height) {
        float fov = camera.getFov();
        if (!Float.isFinite(fov) || fov <= 1.0F) {
            fov = 70.0F;
        }
        float aspect = (float) width / (float) height;
        return new Matrix4f().perspective((float) Math.toRadians(fov), aspect, 0.05F, 1024.0F, false);
    }

    private static void beginBeamState() {
        GlStateManager._colorMask(0, 0x7); // RGB only, preserve scene alpha
        GlStateManager._enableCull();
        GL11.glCullFace(GL11.GL_FRONT); // convex cone: back faces only, exactly one hit
        GlStateManager._disableDepthTest();
        GlStateManager._depthMask(false);
        GlStateManager._enableBlend(0);
        GlStateManager._blendFuncSeparate(
                GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR,
                GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR);
    }

    private static void endBeamState() {
        GL11.glCullFace(GL11.GL_BACK);
        GlStateManager._disableBlend(0);
        GlStateManager._enableDepthTest();
        GlStateManager._depthMask(true);
        GlStateManager._enableCull();
        GlStateManager._colorMask(0, 0xF);
        GlStateManager._glUseProgram(0);
        GlStateManager._glBindVertexArray(0);
        GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
    }

    public void destroy() {
        if (program != -1) {
            try {
                GlStateManager.glDeleteProgram(program);
            } catch (Throwable ignored) {
                // GL context may already be destroyed.
            }
            program = -1;
        }
        destroyOcclusionTextures();
        // Round 2A: release the 3D voxel texture and the GPU DDA MRT pass completely.
        gpuOcclusion.destroy();
        entityShadowPass.destroy();
        dynamicOptics.destroy();
        voxelGrid.destroy();
        if (vbo != -1) {
            try {
                GlStateManager._glDeleteBuffers(vbo);
            } catch (Throwable ignored) {
                // GL context may already be destroyed.
            }
            vbo = -1;
        }
        if (vao != -1) {
            try {
                GL30.glDeleteVertexArrays(vao);
            } catch (Throwable ignored) {
                // GL context may already be destroyed.
            }
            vao = -1;
        }
        uniformViewProj = -1;
        uniformApex = -1;
        uniformSideScaled = -1;
        uniformSide2Scaled = -1;
        uniformAxisScaled = -1;
        uniformSceneDepth = -1;
        uniformFullDepth = -1;
        uniformVoxelTex = -1;
        uniformHasVoxelGrid = -1;
        uniformCamMinusVoxelMin = -1;
        uniformVoxelSize = -1;
        uniformTexelBase = -1;
        uniformOccCutTex = -1;
        uniformOccCol1Tex = -1;
        uniformOccCol2Tex = -1;
        uniformSceneColor = -1;
        uniformInvView = -1;
        uniformSurfaceLightEnabled = -1;
        uniformSurfaceLightIntensity = -1;
        uniformWorldOriginCamRel = -1;
        uniformResolution = -1;
        uniformReverseZ = -1;
        uniformInvProj = -1;
        uniformFogColor = -1;
        uniformSoftDepth = -1;
        uniformIntensity = -1;
        uniformMaxOpacity = -1;
        uniformEdgeSharpness = -1;
        uniformHasOcclusion = -1;
        uniformAxis = -1;
        uniformSide = -1;
        uniformSide2 = -1;
        uniformCosHalf = -1;
        uniformTanHalf = -1;
        uniformConeLen = -1;
        uniformAxialStart = -1;
        uniformAxialOrigin = -1;
        uniformBrightness = -1;
        uniformBaseColor = -1;
        uniformTime = -1;
        uniformWaterScatterBoost = -1;
        uniformBeamUnderwater = -1;
        uniformHasClipPlane = -1;
        uniformClipPlane = -1;
        uniformHasClipPlane2 = -1;
        uniformClipPlane2 = -1;
        uniformGlassInterior = -1;
        uniformCamWorld = -1;
        uniformAxialPathOffset = -1;
        uniformTotalRange = -1;
        uniformNormOverride = -1;
        uniformAspectY = -1;
        loggedFirstDraw = false;
        loggedDepthUnavailable = false;
        loggedFallbackProjection = false;
        loggedDepthFallback = false;
        initialized = false;
        failed = false;
        VolumetricBeamCollector.clear();
    }
}
