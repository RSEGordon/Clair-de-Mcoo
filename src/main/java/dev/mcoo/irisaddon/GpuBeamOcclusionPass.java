package dev.mcoo.irisaddon;

import java.nio.ByteBuffer;
import java.util.List;

import com.mojang.blaze3d.opengl.GlStateManager;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.AABB;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 纯 OpenGL 3.3 GPU DDA 遮挡 / 染色图烘焙 Pass（Round 2A）。
 *
 * <p>维护一个可复用的 {@code G×G} MRT FBO（{@code G = beam.gridSize}，默认 64，可选
 * 32 / 64 / 128；尺寸变化自动重建），3 个 {@code RGBA32F} 颜色附件：</p>
 * <ul>
 *   <li>{@code color0} ({@code uOccCutTex})：{@code (cut, cross0, cross1, 1.0)}；</li>
 *   <li>{@code color1} ({@code uOccCol1Tex})：{@code (col1.rgb, 1.0)}；</li>
 *   <li>{@code color2} ({@code uOccCol2Tex})：{@code (col2.rgb, 1.0)}。</li>
 * </ul>
 *
 * <p>全屏三角形片元着色器对每一条射线执行 <b>Amanatides &amp; Woo 3D 网格 DDA</b>：
 * 从灯口沿 {@code normalize(axis + tanHalf*(ux*side + uy*side2))} 步进
 * {@link GpuVoxelGrid} 的 3D 体素纹理，命中实心块（code 1）即为 {@code cut}；
 * 穿过染色玻璃（code 3..18）记录最多两层交点与颜色（第二层与第一层相乘并重新拉满亮度，
 * 与原 {@code BeamOcclusion.multiplyTint} 一致）。</p>
 *
 * <h2>为什么不会漂移</h2>
 * <p>灯口世界坐标在 CPU 侧先用 {@code double} 减去滑窗整数原点，只把“相对滑窗”的小数值
 * 传给着色器；纹素坐标再用 {@code (localCell + texelBase) & (255/127/255)} 还原，
 * 单精度浮点在 20 万格外依然精确。</p>
 *
 * <h2>为什么没有边界黑边</h2>
 * <p>片元把 {@code vUV} 转成圆盘坐标后，超出半径 1.04 的分量沿径向夹紧到 1.04，
 * 相当于天然 radial clamp：{@code GL_LINEAR} 永远不会采到“圆外未发射射线”的零值。</p>
 */
public final class GpuBeamOcclusionPass {
    private static final Logger LOGGER = LoggerFactory.getLogger(McooLightIrisAddon.MOD_ID);

    /** 射线步数硬上限（与着色器一致）。 */
    private static final int MAX_DDA_STEPS = 260;
    private static final int[] DRAW_BUFFERS = {
            GL30.GL_COLOR_ATTACHMENT0, GL30.GL_COLOR_ATTACHMENT1, GL30.GL_COLOR_ATTACHMENT2
    };

    private static final String VERTEX_SHADER = """
            #version 330 core
            out vec2 vUV;

            void main() {
                // Fullscreen triangle (no vertex buffer: gl_VertexID only).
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

    private static final String FRAGMENT_SHADER = """
            #version 330 core

            in vec2 vUV;
            layout(location = 0) out vec4 outCut;
            layout(location = 1) out vec4 outCol1;
            layout(location = 2) out vec4 outCol2;

            uniform sampler3D uVoxelTex;
            uniform sampler2D uShapePalette;
            uniform ivec3 uTexelBase;
            uniform vec3 uBoxMin;
            uniform vec3 uBoxMax;
            uniform vec3 uWorldOrigin;
            uniform vec3 uAxis;
            uniform vec3 uSide;
            uniform vec3 uSide2;
            uniform float uAspectY;
            uniform float uTanHalf;
            uniform float uConeLen;
            uniform float uAxialOrigin;
            uniform int uRefractionEnabled;
            uniform int uHasClipPlane;
            uniform vec4 uClipPlaneWorld;
            uniform int uEntityCount;
            uniform vec4 uEntityMin[32];
            uniform vec4 uEntityMax[32];
            uniform sampler2D uEntityShadowTex;
            uniform int uHasEntityShadow;

            const float NO_CROSSING = 1.0e6;
            const ivec3 VOXEL_MASK = ivec3(255, 255, 255);

            // Exact vanilla Minecraft DyeColor.getTextureDiffuseColor() (sRGB 0..1),
            // matching BeaconBlockEntity so single & multi-layer stained-glass mixing
            // produces authentic Beacon colors (true forest green, royal blue, beacon
            // purple, dark smoked black, etc.).
            const vec3 DYE_COLORS[16] = vec3[16](
                vec3(0.9765, 1.0000, 0.9961), // 0 white      #F9FFFE
                vec3(0.9765, 0.5020, 0.1137), // 1 orange     #F9801D
                vec3(0.7804, 0.3059, 0.7412), // 2 magenta    #C74EBD
                vec3(0.2275, 0.7020, 0.8549), // 3 light_blue #3AB3DA
                vec3(0.9961, 0.8471, 0.2392), // 4 yellow     #FED83D
                vec3(0.5020, 0.7804, 0.1216), // 5 lime       #80C71F
                vec3(0.9529, 0.5451, 0.6667), // 6 pink       #F38BAA
                vec3(0.2784, 0.3098, 0.3216), // 7 gray       #474F52
                vec3(0.6157, 0.6157, 0.5922), // 8 light_gray #9D9D97
                vec3(0.0863, 0.6118, 0.6118), // 9 cyan       #169C9C
                vec3(0.5373, 0.1961, 0.7216), // 10 purple    #8932B8
                vec3(0.2353, 0.2667, 0.6667), // 11 blue      #3C44AA
                vec3(0.5137, 0.3294, 0.1961), // 12 brown     #835432
                vec3(0.3686, 0.4863, 0.0863), // 13 green     #5E7C16
                vec3(0.6902, 0.1804, 0.1490), // 14 red       #B02E26
                vec3(0.1137, 0.1137, 0.1294)  // 15 black     #1D1D21
            );

            /** 1 字节体素编码取回（R8 存储，不用整型采样器）。 */
            int sampleVoxel(ivec3 local) {
                ivec3 texel = (local + uTexelBase) & VOXEL_MASK;
                vec2 rg = texelFetch(uVoxelTex, texel, 0).rg;
                return int(floor(rg.r * 255.0 + 0.5)) + (int(floor(rg.g * 255.0 + 0.5)) << 8);
            }

            /**
             * v1.11.0: sample one bit of the 16×16×16 micro-voxel model palette.
             * Texture layout (256×128 GL_RGBA8): column x = block model code,
             * row y = my * 8 + (mz >> 1); each RGBA8 texel stores two 16-bit X rows
             * (R,G = even mz; B,A = odd mz). Pure GL 3.3 normalized sampling, no
             * integer samplers.
             */
            bool sampleMicroVoxel(int code, ivec3 m) {
                int row = m.y * 8 + (m.z >> 1);
                vec4 tex = texelFetch(uShapePalette, ivec2(code, row), 0);
                bool oddZ = ((m.z & 1) != 0);
                bool hiX = (m.x >= 8);
                float ch = oddZ ? (hiX ? tex.a : tex.b) : (hiX ? tex.g : tex.r);
                int byteVal = int(floor(ch * 255.0 + 0.5));
                int bit = m.x & 7;
                return ((byteVal >> bit) & 1) != 0;
            }

            /**
             * Exact 16×16×16 local micro-DDA inside a single non-full block cell.
             * Returns ray distance from ro to the first solid micro-voxel, or -1.0 if
             * the ray passes through the model's hollow gaps / window holes.
             */
            float intersectMicroVoxels(int code, ivec3 cell, vec3 ro, vec3 dir,
                                       vec3 invDir, float tMaxCell) {
                vec3 local = clamp((ro - vec3(cell)) * 16.0, vec3(0.001), vec3(15.999));
                ivec3 m = clamp(ivec3(floor(local)), ivec3(0), ivec3(15));
                ivec3 mStep = ivec3(dir.x >= 0.0 ? 1 : -1, dir.y >= 0.0 ? 1 : -1,
                                    dir.z >= 0.0 ? 1 : -1);
                vec3 microInv = invDir / 16.0;
                vec3 microDelta = abs(microInv);
                vec3 boundary = vec3(
                    dir.x >= 0.0 ? float(m.x + 1) : float(m.x),
                    dir.y >= 0.0 ? float(m.y + 1) : float(m.y),
                    dir.z >= 0.0 ? float(m.z + 1) : float(m.z));
                vec3 tMaxMicro = (boundary - local) * microInv;
                float t = 0.0;
                for (int s = 0; s < 48; s++) {
                    if (any(lessThan(m, ivec3(0))) || any(greaterThan(m, ivec3(15)))) {
                        break;
                    }
                    if (sampleMicroVoxel(code, m)) {
                        return t;
                    }
                    float tHit = min(tMaxMicro.x, min(tMaxMicro.y, tMaxMicro.z));
                    if (t + tHit >= tMaxCell - 1.0e-5) {
                        break;
                    }
                    int axis;
                    if (tMaxMicro.x <= tMaxMicro.y && tMaxMicro.x <= tMaxMicro.z) {
                        axis = 0;
                    } else if (tMaxMicro.y <= tMaxMicro.z) {
                        axis = 1;
                    } else {
                        axis = 2;
                    }
                    if (axis == 0) {
                        m.x += mStep.x;
                    } else if (axis == 1) {
                        m.y += mStep.y;
                    } else {
                        m.z += mStep.z;
                    }
                    t += tHit;
                    tMaxMicro -= vec3(tHit);
                    if (axis == 0) {
                        tMaxMicro.x += microDelta.x;
                    } else if (axis == 1) {
                        tMaxMicro.y += microDelta.y;
                    } else {
                        tMaxMicro.z += microDelta.z;
                    }
                }
                return -1.0;
            }

            /**
             * Exact vanilla Minecraft Beacon-style color mixing (ARGB.average in raw
             * DyeColor space): (current + next) * 0.5 with zero premature normalization.
             */
            vec3 beaconMix(vec3 current, vec3 nextGlass) {
                return 0.5 * (current + nextGlass);
            }

            /**
             * Gentle output luminance lift applied ONCE after all beacon layers are mixed:
             * keeps rich hues (green, blue, purple) vivid on dark walls while preserving
             * exact vanilla hue ratios and keeping black/gray smoked glass genuinely dim.
             */
            vec3 liftBeaconColor(vec3 c) {
                float peak = max(max(c.r, c.g), c.b);
                float scale = peak > 0.20 ? mix(1.0, 1.0 / peak, 0.45) : 1.0;
                return clamp(c * scale, vec3(0.0), vec3(1.0));
            }

            void writeDefault() {
                outCut = vec4(uConeLen, NO_CROSSING, NO_CROSSING, 1.0);
                outCol1 = vec4(1.0);
                outCol2 = vec4(1.0);
            }

            vec3 safeDirection(vec3 d) {
                return vec3(
                    abs(d.x) < 1.0e-8 ? (d.x < 0.0 ? -1.0e-8 : 1.0e-8) : d.x,
                    abs(d.y) < 1.0e-8 ? (d.y < 0.0 ? -1.0e-8 : 1.0e-8) : d.y,
                    abs(d.z) < 1.0e-8 ? (d.z < 0.0 ? -1.0e-8 : 1.0e-8) : d.z);
            }

            vec3 reflectDir(vec3 incident, vec3 normal) {
                return incident - 2.0 * dot(incident, normal) * normal;
            }

            void main() {
                vec2 disk = vUV * 2.0 - 1.0;
                float radius = length(disk);
                if (radius > 1.04) {
                    disk *= 1.04 / radius;
                }

                vec3 mouthVec = disk.x * uSide + (disk.y * max(uAspectY, 0.25)) * uSide2;
                vec3 rayOriginWorld = uWorldOrigin + (uTanHalf * uAxialOrigin) * mouthVec;
                vec3 initialDir = normalize(uAxis + uTanHalf * mouthVec);
                vec3 dir = initialDir;
                float initialAxisCos = max(dot(initialDir, uAxis), 1.0e-4);
                float maxRayDist = (uConeLen - uAxialOrigin) / initialAxisCos;
                if (maxRayDist <= 1.0e-4) {
                    writeDefault();
                    return;
                }

                vec3 safeDir = safeDirection(dir);
                vec3 invDir = 1.0 / safeDir;
                vec3 near3 = (uBoxMin - rayOriginWorld) * invDir;
                vec3 far3 = (uBoxMax - rayOriginWorld) * invDir;
                vec3 tNear = min(near3, far3);
                vec3 tFar = max(near3, far3);
                float tEnter = max(max(tNear.x, tNear.y), tNear.z);
                float tExit = min(min(tFar.x, tFar.y), tFar.z);
                tEnter = max(tEnter, 0.0);
                tExit = min(tExit, maxRayDist);
                if (uHasClipPlane != 0) {
                    float f0 = dot(rayOriginWorld, uClipPlaneWorld.xyz) + uClipPlaneWorld.w;
                    float fd = dot(dir, uClipPlaneWorld.xyz);
                    if (f0 < 0.0 && fd > 1.0e-5) {
                        float tClip = -f0 / fd;
                        tEnter = max(tEnter, tClip + 0.02);
                    }
                }
                if (tExit <= tEnter + 1.0e-4) {
                    writeDefault();
                    return;
                }

                ivec3 boxMin = ivec3(floor(uBoxMin + vec3(1.0e-3)));
                ivec3 boxMax = ivec3(ceil(uBoxMax - vec3(1.0e-3)));
                float tStart = tEnter + 1.0e-4;
                vec3 rayPos = rayOriginWorld + dir * tStart;
                ivec3 cell = clamp(ivec3(floor(rayPos)), boxMin, boxMax - ivec3(1));

                ivec3 stepDir = ivec3(dir.x >= 0.0 ? 1 : -1, dir.y >= 0.0 ? 1 : -1, dir.z >= 0.0 ? 1 : -1);
                vec3 delta = abs(invDir);
                vec3 boundary = vec3(
                    dir.x >= 0.0 ? float(cell.x + 1) : float(cell.x),
                    dir.y >= 0.0 ? float(cell.y + 1) : float(cell.y),
                    dir.z >= 0.0 ? float(cell.z + 1) : float(cell.z));
                vec3 tMax = vec3(
                    (boundary.x - rayPos.x) / safeDir.x,
                    (boundary.y - rayPos.y) / safeDir.y,
                    (boundary.z - rayPos.z) / safeDir.z);

                float cut = uConeLen;
                float cross0 = NO_CROSSING;
                float cross1 = NO_CROSSING;
                vec3 color1 = vec3(1.0);
                vec3 color2 = vec3(1.0);
                vec3 runningColor = vec3(1.0);
                int glassLayers = 0;
                int lastGlassCode = -1;

                // maxSteps = 260 strictly enforced even when Snell refraction bends rays.
                for (int i = 0; i < 260; i++) {
                    if (any(lessThan(cell, boxMin)) || any(greaterThanEqual(cell, boxMax))) {
                        break;
                    }
                    vec3 relPos = rayPos - uWorldOrigin;
                    float axialPos = uAxialOrigin + dot(relPos, uAxis);
                    if (axialPos > uConeLen + 0.5) {
                        break;
                    }
                    float dirAxisDot = dot(dir, uAxis);
                    int code = sampleVoxel(cell);
                    if (code == 1) {
                        cut = axialPos;
                        break;
                    }
                    float tNextCell = min(tMax.x, min(tMax.y, tMax.z));
                    if (code >= 20) {
                        float subHit = intersectMicroVoxels(code, cell, rayPos, dir, invDir, tNextCell);
                        if (subHit >= 0.0) {
                            cut = axialPos + subHit * dirAxisDot;
                            break;
                        }
                    }
                    if (code >= 3 && code <= 18) {
                        vec3 glassColor = DYE_COLORS[code - 3];
                        if (glassLayers == 0) {
                            if (axialPos > 0.05) {
                                cross0 = axialPos;
                                runningColor = glassColor;
                                color1 = runningColor;
                                glassLayers = 1;
                                lastGlassCode = code;
                            }
                        } else if (code != lastGlassCode && axialPos > cross0 + 0.05) {
                            runningColor = beaconMix(runningColor, glassColor);
                            if (glassLayers == 1) {
                                cross1 = axialPos;
                            }
                            color2 = runningColor;
                            glassLayers++;
                            lastGlassCode = code;
                        } else if (code == lastGlassCode && glassLayers >= 2) {
                            // Passing through another block of the same glass keeps beacon-style
                            // weighting towards the repeated color (just like stacking panes on a beacon).
                            runningColor = beaconMix(runningColor, glassColor);
                            color2 = runningColor;
                        }
                    }

                    int axis = 0;
                    float tStep;
                    if (tMax.x <= tMax.y && tMax.x <= tMax.z) {
                        axis = 0;
                        tStep = tMax.x;
                    } else if (tMax.y <= tMax.z) {
                        axis = 1;
                        tStep = tMax.y;
                    } else {
                        axis = 2;
                        tStep = tMax.z;
                    }
                    ivec3 nextCell = cell;
                    if (axis == 0) {
                        nextCell.x += stepDir.x;
                    } else if (axis == 1) {
                        nextCell.y += stepDir.y;
                    } else {
                        nextCell.z += stepDir.z;
                    }
                    if (any(lessThan(nextCell, boxMin)) || any(greaterThanEqual(nextCell, boxMax))) {
                        break;
                    }
                    vec3 boundaryPos = rayPos + dir * tStep;
                    int nextCode = sampleVoxel(nextCell);

                    // When refraction is enabled, DynamicOpticalRayPass renders all secondary
                    // bounced/refracted/rainbow rays (bounce >= 1). Here the 256x256 primary cone
                    // cuts per-pixel right at AIR<->WATER surfaces and oblique AIR->GLASS faces
                    // (cosI < 0.985, > ~10 deg) so:
                    //  - empty air around a 1x1 glass block keeps going 100% straight at 65,536 rays;
                    //  - uneven water shorelines cut per-pixel on the exact water surface;
                    //  - straight-on windows keep full 65,536-ray Beacon tinting & razor-sharp shadows!
                    if (uRefractionEnabled != 0) {
                        vec3 faceNormal = vec3(
                            axis == 0 ? -float(stepDir.x) : 0.0,
                            axis == 1 ? -float(stepDir.y) : 0.0,
                            axis == 2 ? -float(stepDir.z) : 0.0);
                        bool curGlass = code >= 2 && code <= 18;
                        bool nxtGlass = nextCode >= 2 && nextCode <= 18;
                        bool curWater = code == 19;
                        bool nxtWater = nextCode == 19;
                        if (curWater != nxtWater) {
                            vec3 hitP = boundaryPos;
                            // Align top horizontal water face to MC's rendered 8/9 fluid height.
                            if (axis == 1 && !curWater && nxtWater && dir.y < -1.0e-4) {
                                float extraT = -0.1111 / dir.y;
                                hitP = boundaryPos + dir * extraT;
                            } else if (axis == 1 && curWater && !nxtWater && dir.y > 1.0e-4) {
                                float backT = -0.1111 / dir.y;
                                hitP = boundaryPos + dir * backT;
                            }
                            cut = uAxialOrigin + dot(hitP - uWorldOrigin, uAxis);
                            break;
                        }
                        if (!curGlass && nxtGlass) {
                            float cosI = clamp(-dot(faceNormal, dir), 0.0, 1.0);
                            if (cosI < 0.985) {
                                cut = uAxialOrigin + dot(boundaryPos - uWorldOrigin, uAxis);
                                break;
                            }
                        } else if (curGlass && !nxtGlass) {
                            // Exiting glass (e.g. side wall of a glass optical fiber / prism corner):
                            // cut the primary cone whenever exit is oblique (especially TIR > 41.8 deg)
                            // so light stays guided inside the glass fiber via DynamicOpticalRayPass!
                            float cosI = clamp(-dot(faceNormal, dir), 0.0, 1.0);
                            if (cosI < 0.985) {
                                cut = uAxialOrigin + dot(boundaryPos - uWorldOrigin, uAxis);
                                break;
                            }
                        }
                    }

                    cell = nextCell;
                    rayPos = boundaryPos;
                    tMax -= vec3(tStep);
                    if (axis == 0) {
                        tMax.x += delta.x;
                    } else if (axis == 1) {
                        tMax.y += delta.y;
                    } else {
                        tMax.z += delta.z;
                    }
                }

                // v1.11.0: true 3D articulated entity model light-space shadow map.
                // The shadow map stores the exact axial distance from the beam apex to the
                // nearest entity model triangle along this ray (same normalized disk UV).
                if (uHasEntityShadow != 0) {
                    float entCut = texture(uEntityShadowTex, vUV).r;
                    if (entCut > uAxialOrigin + 0.05 && entCut < cut) {
                        cut = entCut;
                    }
                }

                // Fallback only when the entity model shadow map could not be baked:
                // analytic Slab Ray-AABB test against nearby entity boxes.
                if (uEntityCount > 0) {
                    vec3 entityInvDir = 1.0 / mix(initialDir, vec3(1.0e-6),
                            lessThan(abs(initialDir), vec3(1.0e-6)));
                    vec3 mouthOffset = rayOriginWorld - uWorldOrigin;
                    for (int e = 0; e < uEntityCount; e++) {
                        vec3 t0 = (uEntityMin[e].xyz - mouthOffset) * entityInvDir;
                        vec3 t1 = (uEntityMax[e].xyz - mouthOffset) * entityInvDir;
                        vec3 tMin = min(t0, t1);
                        vec3 tMaxEntity = max(t0, t1);
                        float tNear = max(max(tMin.x, tMin.y), tMin.z);
                        float tFar = min(min(tMaxEntity.x, tMaxEntity.y), tMaxEntity.z);
                        if (tFar > max(tNear, 0.05) && tNear > 0.05) {
                            float entityAxial = uAxialOrigin + tNear * initialAxisCos;
                            if (entityAxial < cut) {
                                cut = entityAxial;
                            }
                        }
                    }
                }

                outCut = vec4(cut, cross0, cross1, 1.0);
                outCol1 = vec4(glassLayers >= 1 ? liftBeaconColor(color1) : vec3(1.0), 1.0);
                outCol2 = vec4(glassLayers >= 2 ? liftBeaconColor(color2) : vec3(1.0), 1.0);
            }
            """;
    private int program = -1;
    private int vao = -1;
    private int framebuffer = -1;
    // Store world-space maps only. Never use camera direction or lamp visibility for admission.
    private record Key(double x, double y, double z, Vector3f axis, float range, float angle,
                       float offset, float aspect, Vector3f side, Vector4f clip, boolean refraction) {
        Key(VolumetricBeam b) {
            this(b.originX(), b.originY(), b.originZ(), new Vector3f(b.axis()), b.range(),
                    b.angleDeg(), b.startOffset(), b.aspectY(),
                    b.sideHint() == null ? null : new Vector3f(b.sideHint()),
                    b.clipPlane() == null ? null : new Vector4f(b.clipPlane()),
                    IrisAddonConfig.beamRefractionEnabled());
        }
    }
    private record Target(int fbo, int[] ids) {}
    private record Entry(Target target, long generation, AABB bounds) {}
    private final java.util.LinkedHashMap<Key, Entry> maps = new java.util.LinkedHashMap<>(16, .75f, true);
    private final java.util.LinkedHashSet<Key> recent = new java.util.LinkedHashSet<>();
    private Target scratch;
    private long hits, draws;
    private static final boolean FULL_COLOR = Boolean.getBoolean("mcoo.irisaddon.fullColor32");
    private static final boolean NO_CACHE = Boolean.getBoolean("mcoo.irisaddon.noMapCache");

    private void select(Target target) {
        framebuffer = target.fbo();
        textures = target.ids();
    }

    private boolean selectMap(VolumetricBeam beam, GpuVoxelGrid grid, boolean eligible) {
        if (scratch == null) scratch = new Target(framebuffer, textures);
        select(scratch);
        if (!eligible || NO_CACHE) return false;
        Key key = new Key(beam);
        Entry entry = maps.get(key);
        long gen = grid.modificationGeneration();
        if (entry != null && grid.unchanged(entry.generation(), entry.bounds())) {
            select(entry.target());
            if (gen != entry.generation()) maps.put(key, new Entry(entry.target(), gen, entry.bounds()));
            hits++;
            return true;
        }
        // Moving beams share the scratch framebuffer until they repeat a pose.
        if (entry == null && recent.add(key)) {
            if (recent.size() > 256) recent.removeFirst();
            return false;
        }
        Target target;
        if (entry != null) {
            target = entry.target();
        } else if (maps.size() >= Math.min(32, (96 << 20) / (size * size * (FULL_COLOR ? 48 : 32)))) {
            target = maps.pollFirstEntry().getValue().target();
        } else {
            framebuffer = -1;
            textures = new int[] {-1,-1,-1};
            try {
                for (int i = 0; i < 3; i++) textures[i] = createTargetTexture(size, i);
                createFramebuffer(size);
                target = new Target(framebuffer, textures);
            } catch (RuntimeException failure) {
                releaseTarget(new Target(framebuffer, textures));
                select(scratch);
                return false;
            }
        }
        select(target);
        double extra = (Math.max(1, beam.aspectY()) * 1.04 - 1) * beam.coneLength() * beam.tanHalf();
        maps.put(key, new Entry(target, gen, BeamEntityOccluder.coneBounds(beam).inflate(extra + 2)));
        return false;
    }

    private static void releaseTarget(Target target) {
        if (target.fbo() > 0) GlStateManager._glDeleteFramebuffers(target.fbo());
        for (int id : target.ids()) if (id > 0) GlStateManager._deleteTexture(id);
    }

    private int[] textures = {-1, -1, -1};
    private int size = -1;
    private boolean failed;
    private boolean loggedBake;
    private long lastBakeNanos;

    private int uniformVoxelTex = -1;
    private int uniformShapePalette = -1;
    private int uniformTexelBase = -1;
    private int uniformBoxMin = -1;
    private int uniformBoxMax = -1;
    private int uniformWorldOrigin = -1;
    private int uniformAxis = -1;
    private int uniformSide = -1;
    private int uniformSide2 = -1;
    private int uniformAspectY = -1;
    private int uniformTanHalf = -1;
    private int uniformConeLen = -1;
    private int uniformAxialOrigin = -1;
    private int uniformRefractionEnabled = -1;
    private int uniformHasClipPlane = -1;
    private int uniformClipPlaneWorld = -1;
    private int uniformEntityCount = -1;
    private final int[] uniformEntityMin = new int[BeamEntityOccluder.MAX_ENTITIES];
    private final int[] uniformEntityMax = new int[BeamEntityOccluder.MAX_ENTITIES];
    private int uniformEntityShadowTex = -1;
    private int uniformHasEntityShadow = -1;

    /**
     * 确保程序 / FBO / 3 张 RGBA32F 附件就绪；{@code gridSize} 变化时重建附件。
     */
    public boolean ensureInitialized(int gridSize) {
        if (failed) {
            return false;
        }
        int baseGrid = gridSize <= 0 ? IrisAddonConfig.DEFAULT_GRID_SIZE : gridSize;
        // GPU 4× 超采样（默认 64 -> 256×256，128 -> 512×512）：把墙面实体/方块阴影与彩色玻璃
        // 投影分辨率提升 16 倍，彻底消除低分辨率遮挡图的锯齿台阶，同时显存仅 3~12 MB。
        int requested = Math.max(64, Math.min(512, baseGrid * 4));
        try {
            if (program <= 0) {
                int vertexShader = GlShaders.compile(GL20.GL_VERTEX_SHADER,
                        "mcoo_gpu_dda.vsh", VERTEX_SHADER);
                int fragmentShader = GlShaders.compile(GL20.GL_FRAGMENT_SHADER,
                        "mcoo_gpu_dda.fsh", FRAGMENT_SHADER);
                program = GlShaders.link("mcoo_gpu_dda", vertexShader, fragmentShader);
                uniformVoxelTex = GlStateManager._glGetUniformLocation(program, "uVoxelTex");
                uniformShapePalette = GlStateManager._glGetUniformLocation(program, "uShapePalette");
                uniformTexelBase = GlStateManager._glGetUniformLocation(program, "uTexelBase");
                uniformBoxMin = GlStateManager._glGetUniformLocation(program, "uBoxMin");
                uniformBoxMax = GlStateManager._glGetUniformLocation(program, "uBoxMax");
                uniformWorldOrigin = GlStateManager._glGetUniformLocation(program, "uWorldOrigin");
                uniformAxis = GlStateManager._glGetUniformLocation(program, "uAxis");
                uniformSide = GlStateManager._glGetUniformLocation(program, "uSide");
                uniformSide2 = GlStateManager._glGetUniformLocation(program, "uSide2");
                uniformAspectY = GlStateManager._glGetUniformLocation(program, "uAspectY");
                uniformTanHalf = GlStateManager._glGetUniformLocation(program, "uTanHalf");
                uniformConeLen = GlStateManager._glGetUniformLocation(program, "uConeLen");
                uniformAxialOrigin = GlStateManager._glGetUniformLocation(program, "uAxialOrigin");
                uniformRefractionEnabled = GlStateManager._glGetUniformLocation(program, "uRefractionEnabled");
                uniformHasClipPlane = GlStateManager._glGetUniformLocation(program, "uHasClipPlane");
                uniformClipPlaneWorld = GlStateManager._glGetUniformLocation(program, "uClipPlaneWorld");
                uniformEntityCount = GlStateManager._glGetUniformLocation(program, "uEntityCount");
                uniformEntityShadowTex = GlStateManager._glGetUniformLocation(program, "uEntityShadowTex");
                uniformHasEntityShadow = GlStateManager._glGetUniformLocation(program, "uHasEntityShadow");
                for (int i = 0; i < BeamEntityOccluder.MAX_ENTITIES; i++) {
                    uniformEntityMin[i] = GlStateManager._glGetUniformLocation(
                            program, "uEntityMin[" + i + "]");
                    uniformEntityMax[i] = GlStateManager._glGetUniformLocation(
                            program, "uEntityMax[" + i + "]");
                }
                if (program <= 0 || uniformVoxelTex < 0 || uniformShapePalette < 0 || uniformTexelBase < 0 || uniformBoxMin < 0
                        || uniformBoxMax < 0 || uniformWorldOrigin < 0 || uniformAxis < 0
                        || uniformSide < 0 || uniformSide2 < 0 || uniformAspectY < 0 || uniformTanHalf < 0
                        || uniformConeLen < 0 || uniformAxialOrigin < 0 || uniformRefractionEnabled < 0
                        || uniformHasClipPlane < 0
                        || uniformClipPlaneWorld < 0 || uniformEntityCount < 0
                        || uniformEntityShadowTex < 0 || uniformHasEntityShadow < 0
                        || uniformEntityMin[0] < 0 || uniformEntityMax[0] < 0) {
                    throw new IllegalStateException("GPU DDA 程序 / uniform 缺失 program=" + program);
                }
                vao = GlStateManager._glGenVertexArrays();
                if (vao <= 0) {
                    throw new IllegalStateException("GPU DDA VAO 创建失败");
                }
            }
            if (framebuffer > 0 && size == requested) {
                return true;
            }
            destroyTargets();
            for (int i = 0; i < 3; i++) {
                textures[i] = createTargetTexture(requested, i);
            }
            createFramebuffer(requested);
            size = requested;
            LOGGER.info("GPU DDA 遮挡 Pass 就绪：{}×{} 圆盘射线，3 MRT (32F depth, 16F/32F color)（GL_LINEAR / "
                            + "GL_CLAMP_TO_EDGE），最多 {} 步 Amanatides & Woo DDA",
                    requested, requested, MAX_DDA_STEPS);
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("GPU DDA 遮挡 Pass 初始化失败，遮挡退回 CPU 路径", throwable);
            destroy();
            failed = true;
            return false;
        }
    }

    private static int createTargetTexture(int targetSize, int attachment) {
        int texture = GlStateManager._genTexture();
        if (texture <= 0) {
            throw new IllegalStateException("GPU DDA glGenTextures 返回 0");
        }
        GlStateManager._activeTexture(GL13.GL_TEXTURE1);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texture);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, attachment == 0 || FULL_COLOR ? GL30.GL_RGBA32F : GL30.GL_RGBA16F, targetSize, targetSize,
                0, GL11.GL_RGBA, GL11.GL_FLOAT, (ByteBuffer) null);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        return texture;
    }

    private void createFramebuffer(int targetSize) throws IllegalStateException {
        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            framebuffer = GlStateManager.glGenFramebuffers();
            if (framebuffer <= 0) {
                throw new IllegalStateException("GPU DDA glGenFramebuffers 返回 0");
            }
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, framebuffer);
            for (int i = 0; i < 3; i++) {
                GlStateManager._glFramebufferTexture2D(GL30.GL_FRAMEBUFFER,
                        GL30.GL_COLOR_ATTACHMENT0 + i, GL11.GL_TEXTURE_2D, textures[i], 0);
            }
            GL20.glDrawBuffers(DRAW_BUFFERS);
            GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
            int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
            if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("GPU DDA FBO incomplete: 0x" + Integer.toHexString(status)
                        + " size=" + targetSize);
            }
        } finally {
            // Never leak the bake FBO into the caller's screen-space pass.
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
        }
    }

    /**
     * 用 GPU DDA 实时烘焙一盏灯的遮挡 / 染色图。成功返回 {@code true}，随后
     * {@link #cutTexture()} / {@link #color1Texture()} / {@link #color2Texture()} 可直接绑定采样。
     */
    public boolean bake(VolumetricBeam beam, GpuVoxelGrid grid) {
        return bake(beam, grid, 0, true);
    }

    /**
     * @param entityShadowTexture    v1.11.0 entity model light-space shadow map texture id, or 0
     * @param allowEntityBoxFallback when no model shadow map is supplied, use the legacy 32-AABB
     *                               test (only after a failed bake; no entities = skip)
     */
    public boolean bake(VolumetricBeam beam, GpuVoxelGrid grid,
                        int entityShadowTexture, boolean allowEntityBoxFallback) {
        if (beam == null || grid == null || !grid.isReady()) {
            return false;
        }
        // 灯口在 GPU 3D 体素滑窗外（例如水平 >120 格、高空俯视地面机场，或所在区块段尚未上传完）时返回 false，
        // 让调用方无缝回落到覆盖更远的 CPU ConeOcclusion2D，避免突然丢失染色与遮挡！
        if (!grid.coversForBake(beam.originX(), beam.originY(), beam.originZ())) {
            return false;
        }
        if (!ensureInitialized(IrisAddonConfig.beamGridSize())) {
            return false;
        }
        try {
            if (selectMap(beam, grid, entityShadowTexture <= 0 && !allowEntityBoxFallback)) return true;
            draws++;
            long started = System.nanoTime();
            Vector3f axis = new Vector3f(beam.axis()).normalize();
            Vector3f[] basis = beam.basis();
            Vector3f side = basis[0];
            Vector3f side2 = basis[1];
            float aspectY = Math.max(0.25F, beam.aspectY());
            float tanHalf = beam.tanHalf();
            if (!(tanHalf > 0.0F) || !Float.isFinite(tanHalf)) {
                return false;
            }
            float coneLen = beam.coneLength();
            float axialOrigin = -beam.startOffset();
            float originX = (float) (beam.originX() - grid.minBlockX());
            float originY = (float) (beam.originY() - grid.minBlockY());
            float originZ = (float) (beam.originZ() - grid.minBlockZ());
            float boxMaxX = grid.maxBlockX() - grid.minBlockX() + 1;
            float boxMaxY = grid.maxBlockY() - grid.minBlockY() + 1;
            float boxMaxZ = grid.maxBlockZ() - grid.minBlockZ() + 1;

            int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
            int[] viewport = new int[4];
            GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
            int previousProgram = GlStateManager._getInteger(GL20.GL_CURRENT_PROGRAM);
            int previousVao = GlStateManager._getInteger(GL30.GL_VERTEX_ARRAY_BINDING);
            Minecraft minecraft = Minecraft.getInstance();
            boolean hasEntityShadow = entityShadowTexture > 0;
            List<AABB> entityBoxes = (!hasEntityShadow && allowEntityBoxFallback && minecraft != null)
                    ? BeamEntityOccluder.collect(minecraft.level, beam) : List.of();
            try {
                GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
                GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, framebuffer);
                GlStateManager._viewport(0, 0, size, size);
                GlStateManager._disableScissorTest();
                GlStateManager._disableDepthTest();
                GlStateManager._depthMask(false);
                GlStateManager._disableBlend(0);
                GlStateManager._disableCull();
                GlStateManager._colorMask(0, 0xF);

                GlStateManager._glUseProgram(program);
                GL20.glUniform1i(uniformVoxelTex, grid.textureUnit());
                GL20.glUniform1i(uniformShapePalette, grid.shapePaletteUnit());
                GL20.glUniform3i(uniformTexelBase,
                        grid.texelBaseX(), grid.texelBaseY(), grid.texelBaseZ());
                GL20.glUniform3f(uniformBoxMin, 0.0F, 0.0F, 0.0F);
                GL20.glUniform3f(uniformBoxMax, boxMaxX, boxMaxY, boxMaxZ);
                GL20.glUniform3f(uniformWorldOrigin, originX, originY, originZ);
                GL20.glUniform3f(uniformAxis, axis.x, axis.y, axis.z);
                GL20.glUniform3f(uniformSide, side.x, side.y, side.z);
                GL20.glUniform3f(uniformSide2, side2.x, side2.y, side2.z);
                GL20.glUniform1f(uniformAspectY, aspectY);
                GL20.glUniform1f(uniformTanHalf, tanHalf);
                GL20.glUniform1f(uniformConeLen, coneLen);
                GL20.glUniform1f(uniformAxialOrigin, axialOrigin);
                GL20.glUniform1i(uniformRefractionEnabled,
                        IrisAddonConfig.beamRefractionEnabled() ? 1 : 0);
                Vector4f clipPlane = beam.clipPlane();
                if (clipPlane != null) {
                    // Shader ray coordinates are relative to the voxel window's min corner;
                    // shift the world plane constant into that local frame.
                    float clipW = (float) (clipPlane.x * grid.minBlockX()
                            + clipPlane.y * grid.minBlockY()
                            + clipPlane.z * grid.minBlockZ() + clipPlane.w);
                    GL20.glUniform1i(uniformHasClipPlane, 1);
                    GL20.glUniform4f(uniformClipPlaneWorld,
                            clipPlane.x, clipPlane.y, clipPlane.z, clipW);
                } else {
                    GL20.glUniform1i(uniformHasClipPlane, 0);
                    GL20.glUniform4f(uniformClipPlaneWorld, 0.0F, 0.0F, 0.0F, 0.0F);
                }
                GL20.glUniform1i(uniformEntityShadowTex, EntityModelShadowPass.TEXTURE_UNIT);
                GL20.glUniform1i(uniformHasEntityShadow, hasEntityShadow ? 1 : 0);
                GL20.glUniform1i(uniformEntityCount, entityBoxes.size());
                for (int i = 0; i < entityBoxes.size(); i++) {
                    AABB box = entityBoxes.get(i);
                    GL20.glUniform4f(uniformEntityMin[i],
                            (float) (box.minX - beam.originX()),
                            (float) (box.minY - beam.originY()),
                            (float) (box.minZ - beam.originZ()), 0.0F);
                    GL20.glUniform4f(uniformEntityMax[i],
                            (float) (box.maxX - beam.originX()),
                            (float) (box.maxY - beam.originY()),
                            (float) (box.maxZ - beam.originZ()), 0.0F);
                }

                GlStateManager._activeTexture(GL13.GL_TEXTURE0 + grid.textureUnit());
                GL11.glBindTexture(GL12.GL_TEXTURE_3D, grid.textureId());
                if (hasEntityShadow) {
                    GlStateManager._activeTexture(GL13.GL_TEXTURE0 + EntityModelShadowPass.TEXTURE_UNIT);
                    GlStateManager._bindTexture(0);
                    GlStateManager._bindTexture(entityShadowTexture);
                }
                GlStateManager._activeTexture(GL13.GL_TEXTURE0 + grid.shapePaletteUnit());
                GlStateManager._bindTexture(0);
                GlStateManager._bindTexture(grid.shapePaletteTextureId());
                GlStateManager._glBindVertexArray(vao);
                GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);
            } finally {
                GlStateManager._activeTexture(GL13.GL_TEXTURE0 + EntityModelShadowPass.TEXTURE_UNIT);
                GlStateManager._bindTexture(0);
                GlStateManager._activeTexture(GL13.GL_TEXTURE0 + grid.shapePaletteUnit());
                GlStateManager._bindTexture(0);
                GlStateManager._activeTexture(GL13.GL_TEXTURE0 + grid.textureUnit());
                GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
                GlStateManager._activeTexture(GL13.GL_TEXTURE0);
                GlStateManager._glBindVertexArray(previousVao > 0 ? previousVao : 0);
                GlStateManager._glUseProgram(previousProgram > 0 ? previousProgram : 0);
                GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
                GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
                GlStateManager._viewport(viewport[0], viewport[1], viewport[2], viewport[3]);
                GlStateManager._depthMask(true);
                GlStateManager._enableDepthTest();
                GlStateManager._enableCull();
                GlStateManager._colorMask(0, 0xF);
                // The caller re-applies beginBeamState(), but restore blend here too so a
                // failed bake can never leave the following beam draw in overwrite mode.
                GlStateManager._enableBlend(0);
                GlStateManager._blendFuncSeparate(
                        GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR,
                        GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR);
            }
            lastBakeNanos = System.nanoTime() - started;
            if (!loggedBake) {
                loggedBake = true;
                LOGGER.info("GPU DDA 遮挡烘焙已激活：grid={}×{}，体素滑窗包围盒 [{},{}]×[{},{}]×[{},{}]，"
                                + "首帧耗时 {} µs",
                        size, size,
                        grid.minBlockX(), grid.maxBlockX(), grid.minBlockY(), grid.maxBlockY(),
                        grid.minBlockZ(), grid.maxBlockZ(), lastBakeNanos / 1000L);
            }
            return true;
        } catch (Throwable throwable) {
            failed = true;
            LOGGER.error("GPU DDA 烘焙失败，本帧光束退回无 GPU 遮挡", throwable);
            return false;
        }
    }

    public int cutTexture() {
        return textures[0];
    }

    public int color1Texture() {
        return textures[1];
    }

    public int color2Texture() {
        return textures[2];
    }

    public int gridSize() {
        return size;
    }

    public long lastBakeNanos() {
        return lastBakeNanos;
    }

    String drainStats() {
        String result = "mapHits=" + hits + " mapDraws=" + draws + " maps=" + maps.size();
        hits = draws = 0;
        return result;
    }

    private void destroyTargets() {
        if (scratch != null) select(scratch);
        scratch = null;
        for (Entry entry : maps.values()) releaseTarget(entry.target());
        maps.clear();
        recent.clear();
        if (framebuffer > 0) {
            try {
                GlStateManager._glDeleteFramebuffers(framebuffer);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            framebuffer = -1;
        }
        for (int i = 0; i < 3; i++) {
            if (textures[i] > 0) {
                try {
                    GlStateManager._deleteTexture(textures[i]);
                } catch (Throwable ignored) {
                    // GL context may already be gone.
                }
                textures[i] = -1;
            }
        }
        size = -1;
    }

    public void destroy() {
        destroyTargets();
        if (vao > 0) {
            try {
                GL30.glDeleteVertexArrays(vao);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            vao = -1;
        }
        if (program > 0) {
            try {
                GlStateManager.glDeleteProgram(program);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            program = -1;
        }
        uniformVoxelTex = -1;
        uniformTexelBase = -1;
        uniformBoxMin = -1;
        uniformBoxMax = -1;
        uniformWorldOrigin = -1;
        uniformAxis = -1;
        uniformSide = -1;
        uniformSide2 = -1;
        uniformAspectY = -1;
        uniformTanHalf = -1;
        uniformConeLen = -1;
        uniformAxialOrigin = -1;
        uniformRefractionEnabled = -1;
        uniformHasClipPlane = -1;
        uniformClipPlaneWorld = -1;
        uniformEntityCount = -1;
        uniformEntityShadowTex = -1;
        uniformHasEntityShadow = -1;
        java.util.Arrays.fill(uniformEntityMin, -1);
        java.util.Arrays.fill(uniformEntityMax, -1);
        loggedBake = false;
        failed = false;
        lastBakeNanos = 0L;
    }
}
