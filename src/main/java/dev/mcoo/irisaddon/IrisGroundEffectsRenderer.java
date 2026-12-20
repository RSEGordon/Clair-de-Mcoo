package dev.mcoo.irisaddon;

import java.nio.FloatBuffer;
import java.util.List;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.textures.GpuTexture;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.RenderTargets;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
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
 * v2.1.0 — 地面载具轮胎特效 GPU 渲染器（纯 OpenGL 3.3 Core）。
 *
 * <ul>
 *   <li><b>Pass A — 持久地面刹车印 / 漂移胎印</b>：按 {@code depthtex0} 精确被车轮与车身遮挡，
 *       按 {@code depthtex1} 紧贴地面不悬浮，带双槽橡胶胎纹与平滑老化淡出；</li>
 *   <li><b>Pass B — 3D 体积烧胎浓烟 &amp; 路面彩色扬尘</b>：按距离由远及近排序，使用 3 阶域扭曲
 *       FBM 体积云纹 + 软深度交界淡出（从车轮底部自然绕出不穿模）+ 昼夜环境光自适应。</li>
 * </ul>
 */
public final class IrisGroundEffectsRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Clair de Mcoo");

    // Pass A: position, track coordinates, slip, colour.
    private static final int SKID_FLOATS_PER_VERTEX = 10;
    private static final int SKID_VERTICES_PER_SEG = 6;

    // Pass B: True 3D ray-marched evolving ellipsoid smoke/dust cloud:
    // Position, centre, colour, radius, age, seed, spin, material and half-span of wheel track.
    private static final int PUFF_FLOATS_PER_VERTEX = 19;
    private static final int PUFF_VERTICES_PER_PUFF = 6;
    // Pass C: High-speed (>= 27 m/s) taillight light-stream ribbon:
    // pos(3) + rgb(3) + meta(4: side -1..+1, ageNorm 0..1, intensity, arcLen) = 10 floats
    private static final int TAIL_FLOATS_PER_VERTEX = 10;
    private static final int MAX_SCATTER_POINTS = 16;
    private static final int MAX_SCATTER_BEAMS = 8;

    private static final String SKID_VERTEX_SHADER = """
            #version 330 core
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aUv;
            layout(location = 2) in vec4 aColor;

            uniform mat4 uViewProj;

            out vec2 vUv;
            out float vSlip;
            out vec4 vColor;
            out float vLinearZ;

            void main() {
                vUv = aUv.xy;
                vSlip = aUv.z;
                vColor = aColor;
                vec4 clip = uViewProj * vec4(aPos, 1.0);
                vLinearZ = clip.w;
                gl_Position = clip;
            }
            """;

    private static final String SKID_FRAGMENT_SHADER = """
            #version 330 core

            in vec2 vUv;
            in float vSlip;
            in vec4 vColor;
            in float vLinearZ;
            layout(location = 0) out vec4 fragColor;

            uniform sampler2D uFullDepth;
            uniform sampler2D uOpaqueDepth;
            uniform mat4 uInvProj;
            uniform vec2 uResolution;
            uniform int uReverseZ;
            uniform float uAmbient;

            float linearViewZ(sampler2D depthTex, vec2 uv) {
                float d = texture(depthTex, uv).r;
                float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
                if (abs(d - farValue) <= 1.0e-7) {
                    return 1.0e6;
                }
                float ndcZ = (uReverseZ != 0) ? (1.0 - d) * 2.0 - 1.0 : d * 2.0 - 1.0;
                vec4 view = uInvProj * vec4(uv * 2.0 - 1.0, ndcZ, 1.0);
                if (abs(view.w) < 1.0e-6) {
                    return 1.0e6;
                }
                return -(view.z / view.w);
            }

            void main() {
                vec2 screenUv = gl_FragCoord.xy / uResolution;
                float fullZ = linearViewZ(uFullDepth, screenUv);
                float opaqueZ = linearViewZ(uOpaqueDepth, screenUv);
                vec2 footprint = fwidth(vUv);

                // 被车轮、车身、玩家或前景方块挡住的刹车印直接丢弃（绝不穿模透出车底！）
                if (fullZ + 0.05 < vLinearZ) {
                    discard;
                }
                // 必须紧贴真实不透明地面（防止悬空飘在台阶边缘或水面上）
                if (abs(opaqueZ - vLinearZ) > 0.35) {
                    discard;
                }

                // 程序化真实橡胶胎纹：左右羽化 + 中央双排水槽纹理 + 细微橡胶颗粒感
                float u = vUv.x; // -1..+1 across tire width
                float edge = 1.0 - smoothstep(0.58, 1.0, abs(u));
                float detail = 1.0 - smoothstep(0.08, 0.38, footprint.x);
                float channel = (abs(u) - 0.30) * 11.0;
                float groove1 = 1.0 - detail * 0.32 * exp(-channel * channel);
                float groove2 = 1.0 - detail * 0.20 * exp(-u * u * 256.0);
                float grain = 0.90 + 0.10 * (1.0 - smoothstep(0.05, 0.16, footprint.y))
                        * sin(vUv.y * 24.0 + abs(u) * 7.0);
                float tread = smoothstep(0.35, 0.85, cos(vUv.y * 42.0 - abs(u) * 4.5));
                float cuts = 1.0 - 0.56 * tread * detail * (1.0 - smoothstep(0.035, 0.09, footprint.y));
                float alpha = vColor.a * edge * mix(groove1 * groove2 * cuts, 1.0, vSlip) * grain;
                if (alpha < 0.008) {
                    discard;
                }
                // 夜晚略压暗、白天保持真实深炭黑/泥沙压痕
                vec3 col = vColor.rgb * mix(0.45, 1.0, uAmbient);
                fragColor = vec4(col, clamp(alpha, 0.0, 0.88));
            }
            """;

    private static final String PUFF_VERTEX_SHADER = """
            #version 330 core
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aCenter;
            layout(location = 2) in vec4 aColor;
            layout(location = 3) in float aRadius;
            layout(location = 4) in float aAgeNorm;
            layout(location = 5) in float aSeed;
            layout(location = 6) in float aSpin;
            layout(location = 7) in vec2 aMeta;
            layout(location = 8) in vec3 aSpan;

            uniform mat4 uViewProj;

            out vec3 vCenter;
            out vec4 vColor;
            out float vRadius;
            out float vAgeNorm;
            out float vSeed;
            out float vSpin;
            out float vIsDust;
            out float vBlockLight;
            flat out int vLightMask;
            flat out int vBeamMask;
            flat out vec3 vSpan;
            uniform int uBeamCount;
            uniform vec4 uBeamApex[8];
            uniform vec4 uBeamAxis[8];
            uniform int uPointCount;
            uniform vec4 uPointPos[16];

            void main() {
                vCenter = aCenter;
                vColor = aColor;
                vRadius = aRadius;
                vAgeNorm = aAgeNorm;
                vSeed = aSeed;
                vSpin = aSpin;
                vIsDust = aMeta.x;
                vBlockLight = aMeta.y;
                // Reject lights outside the entire puff before the fragment integration.
                vLightMask = 0;
                vSpan = aSpan;
                float extent = 1.15 * max(aRadius, 0.05) + length(aSpan);
                vBeamMask = 0;
                for (int j = 0; j < uBeamCount; ++j) {
                    vec3 rel = aCenter - uBeamApex[j].xyz;
                    float axial = dot(rel, uBeamAxis[j].xyz);
                    if (axial < -extent || axial > uBeamAxis[j].w + extent) continue;
                    float reach = extent + 1.15 * max(0.16, (axial + extent) * uBeamApex[j].w);
                    vec3 across = rel - uBeamAxis[j].xyz * axial;
                    if (dot(across, across) <= reach * reach) vBeamMask |= 1 << j;
                }
                for (int i = 0; i < uPointCount; ++i) {
                    vec3 delta = aCenter - uPointPos[i].xyz;
                    float reach = uPointPos[i].w + extent;
                    if (dot(delta, delta) < reach * reach) vLightMask |= 1 << i;
                }
                gl_Position = uViewProj * vec4(aPos, 1.0);
            }
            """;

    private static final String PUFF_FRAGMENT_SHADER = """
            #version 330 core

            in vec3 vCenter;
            in vec4 vColor;
            in float vRadius;
            in float vAgeNorm;
            in float vSeed;
            in float vSpin;
            in float vIsDust;
            in float vBlockLight;
            flat in int vLightMask;
            flat in int vBeamMask;
            flat in vec3 vSpan;
            layout(location = 0) out vec4 fragColor;

            uniform sampler2D uFullDepth;
            uniform mat4 uInvProj;
            uniform mat4 uInvView;
            uniform vec2 uResolution;
            uniform int uReverseZ;
            uniform float uAmbient;
            uniform vec3 uFogColor;
            // 实时联动：尾灯/刹车灯/转向灯/大灯/航行灯（最多 16 颗）+ 探照灯/车灯光束（最多 8 束）
            uniform int uPointCount;
            uniform vec4 uPointPos[16];   // xyz=camRel pos, w=range
            uniform vec4 uPointCol[16];   // rgb=color*intensity, w=directionalFlag
            uniform vec4 uPointAxis[16];  // xyz=unit axis
            uniform int uBeamCount;
            uniform vec4 uBeamApex[8];    // xyz=camRel apex, w=tanHalf
            uniform vec4 uBeamAxis[8];    // xyz=unit axis, w=coneLen
            uniform vec4 uBeamCol[8];     // rgb=color*brightness, w=axialStart

            float hash31(vec3 p) {
                p = fract(p * 0.1031);
                p += dot(p, p.yzx + 33.33);
                return fract((p.x + p.y) * p.z);
            }

            float noise3D(vec3 p) {
                vec3 i = floor(p);
                vec3 f = fract(p);
                vec3 u = f * f * (3.0 - 2.0 * f);
                float n000 = hash31(i + vec3(0.0, 0.0, 0.0));
                float n100 = hash31(i + vec3(1.0, 0.0, 0.0));
                float n010 = hash31(i + vec3(0.0, 1.0, 0.0));
                float n110 = hash31(i + vec3(1.0, 1.0, 0.0));
                float n001 = hash31(i + vec3(0.0, 0.0, 1.0));
                float n101 = hash31(i + vec3(1.0, 0.0, 1.0));
                float n011 = hash31(i + vec3(0.0, 1.0, 1.0));
                float n111 = hash31(i + vec3(1.0, 1.0, 1.0));
                float nx00 = mix(n000, n100, u.x);
                float nx10 = mix(n010, n110, u.x);
                float nx01 = mix(n001, n101, u.x);
                float nx11 = mix(n011, n111, u.x);
                float nxy0 = mix(nx00, nx10, u.y);
                float nxy1 = mix(nx01, nx11, u.y);
                return mix(nxy0, nxy1, u.z);
            }

            // 轻量 2 阶烟团局部 3D FBM（半分辨率 FBO + 4 步步进，极速丝滑）
            float fbm3D(vec3 p) {
                float v = 0.62 * noise3D(p);
                v += 0.38 * noise3D(p * 2.13 + vec3(13.1, 7.7, 5.3));
                return v;
            }

            // 1. 点光源（尾灯/刹车灯/转向灯/跑道灯）与发光 Block Display 光晕在烟尘中产生的体积散射
            vec3 evalPointScatter(vec3 pCamRel, vec3 rayDir) {
                vec3 scatter = vec3(0.0);
                for (int i = 0; i < 16; i++) {
                    if (i >= uPointCount) break;
                    if ((vLightMask & (1 << i)) == 0) continue;
                    vec3 toP = pCamRel - uPointPos[i].xyz;
                    float d2 = dot(toP, toP);
                    float maxR = uPointPos[i].w;
                    if (d2 > maxR * maxR) continue;
                    float d = sqrt(max(d2, 1.0e-5));
                    vec3 dirFromLight = toP / d;
                    // Vehicle lenses only illuminate the outward hemisphere.
                    bool lens = uPointCol[i].w > 1.5;
                    float mu = dot(uPointAxis[i].xyz, dirFromLight);
                    float dirWeight = lens ? smoothstep(0.0, 0.73, mu)
                            : (uPointCol[i].w > 0.5 ? smoothstep(-0.24, 0.55, mu) : 1.0);
                    float rangeFade = 1.0 - smoothstep(maxR * 0.30, maxR, d);
                    float atten = 1.0 / (1.0 + (lens ? 2.8 : 0.55) * d2);
                    // Scattered light travels toward the eye, opposite the camera ray.
                    float g = mix(0.33, 0.46, vIsDust);
                    float q = 1.0 + g*g - 2.0*g*dot(dirFromLight, -rayDir);
                    float phase = (1.0 - g*g) * inversesqrt(q) / q;
                    scatter += uPointCol[i].rgb * (atten * rangeFade * dirWeight * phase * 0.78);
                }
                // 保色软肩压缩：绝不把红尾灯冲白成“核弹白球”！
                float maxP = max(scatter.r, max(scatter.g, scatter.b));
                if (maxP > 1.0e-4) {
                    scatter *= (0.72 * (maxP / (0.75 + maxP))) / maxP;
                }
                return scatter;
            }

            // 2. 探照灯 / 汽车大灯 / 飞机着陆灯体积光锥在烟雾 3D 步进采样点上的真实丁达尔切割散射！
            vec3 evalBeamScatter(vec3 pCamRel, vec3 rayDir) {
                vec3 scatter = vec3(0.0);
                for (int j = 0; j < 8; j++) {
                    if (j >= uBeamCount) break;
                    if ((vBeamMask & (1 << j)) == 0) continue;
                    vec3 rel = pCamRel - uBeamApex[j].xyz;
                    vec3 axis = uBeamAxis[j].xyz;
                    float axial = dot(rel, axis);
                    float axialStart = uBeamCol[j].w;
                    float coneLen = uBeamAxis[j].w;
                    if (axial < axialStart || axial > coneLen) continue;
                    vec3 perp = rel - axis * axial;
                    float coneR = max(uBeamApex[j].w * axial, 0.16);
                    float rNorm = length(perp) / coneR;
                    if (rNorm >= 1.15) continue;
                    float radial = 1.0 - smoothstep(0.35, 1.15, rNorm);
                    float u = clamp((axial - axialStart) / max(coneLen - axialStart, 1.0), 0.0, 1.0);
                    float falloff = pow(1.0 - u, 1.35) / (1.0 + 0.004 * axial * axial);
                    // 前向丁达尔散射相函数（柔和照亮光柱穿过烟雾的区域，绝不过曝冲白）
                    float cosT = dot(axis, -rayDir);
                    float hg = 0.55 + 0.65 * pow(max(0.0, cosT * 0.5 + 0.5), 2.4);
                    scatter += uBeamCol[j].rgb * (radial * falloff * hg * 0.42);
                }
                float maxB = max(scatter.r, max(scatter.g, scatter.b));
                if (maxB > 1.0e-4) {
                    scatter *= (0.58 * (maxB / (0.70 + maxB))) / maxB;
                }
                return scatter;
            }

            void main() {
                vec2 screenUv = gl_FragCoord.xy / uResolution;
                vec2 ndcXY = screenUv * 2.0 - 1.0;

                vec3 camOrigin = (uInvView * vec4(0.0, 0.0, 0.0, 1.0)).xyz;
                vec4 farView = uInvProj * vec4(ndcXY, 1.0, 1.0);
                vec3 rayViewDir = farView.xyz / max(farView.w, 1.0e-8);
                vec3 rayDir = normalize((uInvView * vec4(rayViewDir, 0.0)).xyz);

                float dFull = texture(uFullDepth, screenUv).r;
                float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
                float tScene = 1.0e6;
                if (abs(dFull - farValue) > 1.0e-7) {
                    float ndcZ = (uReverseZ != 0) ? (1.0 - dFull) * 2.0 - 1.0 : dFull * 2.0 - 1.0;
                    vec4 viewPos = uInvProj * vec4(ndcXY, ndcZ, 1.0);
                    if (viewPos.w > 1.0e-6) {
                        tScene = length(viewPos.xyz / viewPos.w);
                    }
                }

                // The wake rolls upward as the plume detaches from the tire.
                float rise = smoothstep(0.0, 0.32, vAgeNorm);
                float yScale = mix(0.78 + 0.36 * rise, 0.61 + 0.34 * rise, vIsDust);
                vec3 eScale = vec3(1.10, yScale, 1.10) * max(vRadius, 0.05);
                vec3 invScale = 1.0 / eScale;
                vec3 ocS = (camOrigin - vCenter) * invScale;
                vec3 rdS = rayDir * invScale;
                // Stretch only along this wheel's path. The same transform is applied
                // to the view ray and density samples, including end-on views.
                vec3 span = vSpan * invScale;
                float halfLength = length(span);
                vec3 along = span / max(halfLength, 1e-5);
                vec3 shrink = along * (halfLength / (1.0 + halfLength));
                ocS -= shrink * dot(ocS, along);
                rdS -= shrink * dot(rdS, along);
                float a = dot(rdS, rdS);
                float b = dot(ocS, rdS);
                float c = dot(ocS, ocS) - 1.0;
                float disc = b * b - a * c;
                if (disc <= 0.0) {
                    discard;
                }
                float sq = sqrt(disc);
                float tEnter = max((-b - sq) / a, 0.05);
                float tExit = min((-b + sq) / a, tScene);
                if (tExit <= tEnter + 1.0e-4) {
                    discard;
                }

                float ign = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
                int steps = (length(vCenter) > 55.0 || vAgeNorm > 0.68) ? 2 : 4;
                float dt = (tExit - tEnter) / float(steps);
                // 抬高侵蚀阈值，让每一团烟都有清晰的卷曲絮状空隙与纹理层次，绝不糊成实心蛋！
                float erosion = 0.32 + 0.45 * smoothstep(0.04, 1.0, vAgeNorm);

                float baseLight = mix(0.43, 1.04, uAmbient) + vBlockLight * (0.28 * (1.0 - 0.75 * uAmbient));
                vec3 baseTop = vColor.rgb * (1.04 * baseLight);
                vec3 baseBot = vColor.rgb * (0.58 * baseLight);
                baseTop = mix(baseTop, max(baseTop, uFogColor * 0.65), 0.10 * (1.0 - uAmbient));
                baseBot = mix(baseBot, max(baseBot, uFogColor * 0.45), 0.14 * (1.0 - uAmbient));

                float transmittance = 1.0;
                vec3 scattered = vec3(0.0);
                // Advect noise with each puff. Scaling absolute world coordinates caused crawling.
                vec3 drift = vec3(vSpin, -1.65, -vSpin) * vAgeNorm;
                vec3 seedOff = vec3(vSeed * 1.13, vSeed * 0.71, vSeed * 1.49);
                float freq = 1.66 / max(0.55, pow(vRadius, 0.34));

                for (int i = 0; i < 4; i++) {
                    if (i >= steps) break;
                    float t = tEnter + (float(i) + ign) * dt;
                    vec3 p = camOrigin + rayDir * t;
                    vec3 local = ocS + rdS * t;
                    float r2 = dot(local, local);
                    if (r2 >= 1.0) {
                        continue;
                    }
                    float radial = pow(1.0 - r2, 1.35);
                    vec3 pNoise = (p - vCenter) * freq + drift + seedOff;
                    pNoise.xz += local.y * vec2(vSpin, -vSpin) * rise * 0.65;
                    float w = noise3D(pNoise * 0.65) - 0.5;
                    float n = fbm3D(pNoise + vec3(w * 1.5, -w * 1.1, w * 1.3));

                    float cloud = smoothstep(erosion, min(0.98, erosion + 0.32), n + radial * 0.14);
                    cloud = max(cloud, 0.45 * (1.0 - smoothstep(0.03, 0.24, vAgeNorm)));
                    float softWall = smoothstep(0.0, 0.24, tScene - t);
                    float sigma = cloud * radial * softWall * vColor.a * (1.42 / max(0.46, vRadius));
                    if (sigma <= 1.0e-4) {
                        continue;
                    }

                    // 内部体积自阴影：浓核略暗、迎光边缘略亮，彻底凸显翻滚云团的 3D 凹凸纹理！
                    float heightFactor = clamp(local.y * 0.52 + 0.48 + (n - 0.5) * 0.55, 0.0, 1.0);
                    float internalShade = mix(1.09, 0.82, cloud * 0.62);
                    vec3 sampleCol = mix(baseBot, baseTop, heightFactor) * internalShade;
                    if (vBeamMask != 0) {
                        sampleCol += vColor.rgb * evalBeamScatter(p, rayDir);
                    }
                    // Bound ambient radiance first. Local in-scatter adds light without
                    // multiplying the material color or changing the extinction coefficient.
                    sampleCol = sampleCol / (1.0 + 0.34 * sampleCol);
                    if (vLightMask != 0) {
                        sampleCol += evalPointScatter(p, rayDir);
                    }
                    float stepTrans = exp(-sigma * dt);
                    scattered += transmittance * sampleCol * (1.0 - stepTrans);
                    transmittance *= stepTrans;
                    if (transmittance < 0.08) {
                        break;
                    }
                }

                float rawAlpha = 1.0 - transmittance;
                float outAlpha = clamp(rawAlpha, 0.0, 0.52);
                if (outAlpha < 0.004) {
                    discard;
                }
                // 严格保持预乘 Alpha 合法（RGB <= outAlpha * 0.90），多层叠加绝不会越叠越亮发光！
                if (rawAlpha > 1.0e-4) {
                    scattered *= (outAlpha / rawAlpha);
                }
                scattered = min(scattered, vec3(outAlpha * 0.90));
                fragColor = vec4(scattered, outAlpha);
            }
            """;

    private static final String PUFF_COMP_VERTEX_SHADER = """
            #version 330 core
            out vec2 vUv;
            void main() {
                vec2 p = (gl_VertexID == 0) ? vec2(-1.0, -1.0)
                       : (gl_VertexID == 1) ? vec2(3.0, -1.0)
                                            : vec2(-1.0, 3.0);
                vUv = p * 0.5 + 0.5;
                gl_Position = vec4(p, 0.0, 1.0);
            }
            """;

    private static final String PUFF_COMP_FRAGMENT_SHADER = """
            #version 330 core
            in vec2 vUv;
            layout(location = 0) out vec4 fragColor;
            uniform sampler2D uPuffTex;
            void main() {
                vec4 c = texture(uPuffTex, vUv);
                if (c.a < 0.003) {
                    discard;
                }
                // 还原真实烟雾色并强制物理上限 + 柔和最大不透明度封顶（保留半透层次，绝不变成不透明实心白块！）
                vec3 rgb = c.rgb / max(c.a, 1.0e-4);
                float maxR = max(rgb.r, max(rgb.g, rgb.b));
                if (maxR > 0.88) {
                    rgb *= 0.88 / maxR;
                }
                float finalA = 0.82 * (1.0 - exp(-c.a * 1.55));
                fragColor = vec4(rgb * finalA, finalA);
            }
            """;

    // Pass C: High-speed (>= 27 m/s) taillight long-exposure neon light-ribbon (depthtex0 occluded, HDR Screen Blend)
    private static final String TAIL_VERTEX_SHADER = """
            #version 330 core
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aColor;
            layout(location = 2) in vec4 aMeta; // x=side(-1..+1), y=ageNorm(0..1), z=intensity, w=arcLen

            uniform mat4 uViewProj;

            out vec3 vCamRelPos;
            out vec3 vColor;
            out vec4 vMeta;

            void main() {
                vCamRelPos = aPos;
                vColor = aColor;
                vMeta = aMeta;
                gl_Position = uViewProj * vec4(aPos, 1.0);
            }
            """;

    private static final String TAIL_FRAGMENT_SHADER = """
            #version 330 core
            in vec3 vCamRelPos;
            in vec3 vColor;
            in vec4 vMeta;
            layout(location = 0) out vec4 fragColor;

            uniform sampler2D uFullDepth;
            uniform mat4 uInvProj;
            uniform vec2 uResolution;
            uniform int uReverseZ;
            uniform float uTime;
            uniform float uAmbient;

            float linearSceneDist(vec2 uv) {
                float d = texture(uFullDepth, uv).r;
                float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
                if (abs(d - farValue) <= 1.0e-7) {
                    return 1.0e6;
                }
                vec2 ndcXY = uv * 2.0 - 1.0;
                float ndcZ = (uReverseZ != 0) ? (1.0 - d) * 2.0 - 1.0 : d * 2.0 - 1.0;
                vec4 viewPos = uInvProj * vec4(ndcXY, ndcZ, 1.0);
                if (viewPos.w <= 1.0e-6) {
                    return 1.0e6;
                }
                return length(viewPos.xyz / viewPos.w);
            }

            void main() {
                vec2 uv = gl_FragCoord.xy / uResolution;
                float tScene = linearSceneDist(uv);
                float tFrag = length(vCamRelPos);
                // 严格被车体/墙壁遮挡，同时在紧贴尾灯罩处留自然过渡（绝不在灯后削出断隙）
                float depthSoft = smoothstep(-0.12, 0.08, tScene - tFrag);
                if (depthSoft <= 0.002) {
                    discard;
                }

                float side = vMeta.x;
                float age = clamp(vMeta.y, 0.0, 1.0);
                float intensity = vMeta.z;
                float arcLen = vMeta.w;

                // 长曝光流光截面：纯白炽热纤芯 + 鲜亮原色霓虹外晕（兼容红尾灯与任意航天器离子色温）
                float s2 = side * side;
                float core = exp(-14.0 * s2);
                float aura = exp(-3.2 * s2) * smoothstep(1.0, 0.18, abs(side));
                float tailFade = pow(max(0.0, 1.0 - age), 1.45);
                float flow = 0.91 + 0.09 * sin(arcLen * 2.2 - uTime * 24.0);
                float nightBoost = mix(1.32, 0.80, uAmbient);

                vec3 hotCore = mix(vColor, vec3(1.0), 0.62);
                vec3 energy = (vColor * aura * 1.20 + hotCore * core * 1.12)
                        * (intensity * tailFade * flow * nightBoost * depthSoft);
                vec3 outRgb = 1.0 - exp(-energy);
                if (max(outRgb.r, max(outRgb.g, outRgb.b)) < 0.003) {
                    discard;
                }
                fragColor = vec4(outRgb, 0.0);
            }
            """;

    private int skidProgram = -1;
    private int skidVao = -1;
    private int skidVbo = -1;
    private int uSkidViewProj = -1;
    private int uSkidFullDepth = -1;
    private int uSkidOpaqueDepth = -1;
    private int uSkidInvProj = -1;
    private int uSkidResolution = -1;
    private int uSkidReverseZ = -1;
    private int uSkidAmbient = -1;

    private int puffProgram = -1;
    private int puffVao = -1;
    private int puffVbo = -1;
    private int uPuffViewProj = -1;
    private int uPuffFullDepth = -1;
    private int uPuffInvProj = -1;
    private int uPuffInvView = -1;
    private int uPuffResolution = -1;
    private int uPuffReverseZ = -1;
    private int uPuffAmbient = -1;
    private int uPuffFogColor = -1;
    private int uPuffPointCount = -1;
    private int uPuffPointPos = -1;
    private int uPuffPointCol = -1;
    private int uPuffPointAxis = -1;
    private int uPuffBeamCount = -1;
    private int uPuffBeamApex = -1;
    private int uPuffBeamAxis = -1;
    private int uPuffBeamCol = -1;

    // 每帧在 BEAM.render 清空候选之前快照的实时点光源、Block Display 光晕 & 体积光束（按距烟雾团质心优先挑选）
    private int scatterPointCount;
    private final float[] scatterPointPos = new float[MAX_SCATTER_POINTS * 4];
    private final float[] scatterPointCol = new float[MAX_SCATTER_POINTS * 4];
    private final float[] scatterPointAxis = new float[MAX_SCATTER_POINTS * 4];
    private final float[] scatterPointScore = new float[MAX_SCATTER_POINTS];
    private int scatterBeamCount;
    private final float[] scatterBeamApex = new float[MAX_SCATTER_BEAMS * 4];
    private final float[] scatterBeamAxis = new float[MAX_SCATTER_BEAMS * 4];
    private final float[] scatterBeamCol = new float[MAX_SCATTER_BEAMS * 4];
    private final float[] scatterBeamScore = new float[MAX_SCATTER_BEAMS];
    private final float[] bloomSampleTmp = new float[7];

    /** 在 BEAM.render() 之前快照本帧全部体积光束、载具点光源与 Block Display 光晕，供烟尘散射实时联动！ */
    public void captureLights(List<VolumetricBeam> beams,
                              List<IrisPointLightCollector.PointLight> pointLights,
                              List<IrisBloomCollector.BloomCandidate> bloomCandidates,
                              Vec3 eye) {
        scatterPointCount = 0;
        scatterBeamCount = 0;
        if (!IrisAddonConfig.flymeEnabled() || !IrisAddonConfig.flymeGroundEffectsEnabled()
                || IrisGroundEffectsCollector.alivePuffCount() <= 0 || eye == null) {
            return;
        }
        // 计算当前活跃烟尘云团的相机相对质心，优先挑出离烟雾最近、最亮的 16 颗灯与 8 道光束！
        double sumX = 0.0, sumY = 0.0, sumZ = 0.0;
        int nPuff = 0;
        for (IrisGroundEffectsCollector.VolumetricPuff p : IrisGroundEffectsCollector.puffs()) {
            if (p.alive) {
                sumX += p.x - eye.x;
                sumY += p.y - eye.y;
                sumZ += p.z - eye.z;
                nPuff++;
            }
        }
        if (nPuff <= 0) {
            return;
        }
        float smokeCX = (float) (sumX / nPuff);
        float smokeCY = (float) (sumY / nPuff);
        float smokeCZ = (float) (sumZ / nPuff);

        // 1. 载具点光源（尾灯 / 刹车灯 / 转向灯 / 大灯 / 航行灯 / 跑道灯）
        if (pointLights != null && !pointLights.isEmpty()) {
            float flareGainMul = Math.max(0.25F, IrisAddonConfig.flymeFlareIntensity());
            for (IrisPointLightCollector.PointLight pl : pointLights) {
                if (pl == null || pl.starburstOnly() || pl.intensity() < 0.04F) {
                    continue;
                }
                float dx = pl.x() - smokeCX;
                float dy = pl.y() - smokeCY;
                float dz = pl.z() - smokeCZ;
                float distToSmokeSq = dx * dx + dy * dy + dz * dz;
                if (distToSmokeSq > 64.0F * 64.0F) {
                    continue;
                }
                float range = pl.areaLamp() ? 3.6F : Math.max(6.5F, Math.min(20.0F, Math.max(pl.halfWidth(), pl.halfHeight()) * 24.0F));
                float gain = Math.min(2.4F, pl.intensity() * (pl.areaLamp() ? 1.55F : 1.05F) * Math.min(1.5F, flareGainMul));
                float score = (gain * (pl.areaLamp() ? 2.2F : 1.0F)) / (2.0F + distToSmokeSq);
                float axLenSq = pl.axisX() * pl.axisX() + pl.axisY() * pl.axisY() + pl.axisZ() * pl.axisZ();
                insertScatterPoint(score, pl.x(), pl.y(), pl.z(), range,
                        pl.r() * gain, pl.g() * gain, pl.b() * gain,
                        axLenSq > 0.25F ? (pl.areaLamp() ? 2.0F : 1.0F) : 0.0F, pl.axisX(), pl.axisY(), pl.axisZ());
            }
        }
        // 2. 发光 Block Display 光晕（霓虹灯牌 / 发光路灯 / 场景发光体）与烟雾联动！
        if (IrisAddonConfig.bloomEnabled() && bloomCandidates != null && !bloomCandidates.isEmpty()) {
            float bloomGainMul = Math.max(0.2F, Math.min(2.0F, IrisAddonConfig.bloomStrength()));
            for (IrisBloomCollector.BloomCandidate bc : bloomCandidates) {
                if (bc == null || bc.intensity() < 0.08F) {
                    continue;
                }
                if (!IrisBloomCollector.sampleCandidateLight(bc, bloomSampleTmp)) {
                    continue;
                }
                float lx = bloomSampleTmp[0];
                float ly = bloomSampleTmp[1];
                float lz = bloomSampleTmp[2];
                float rad = Math.max(.25f, bloomSampleTmp[3]);
                float dx = lx - smokeCX;
                float dy = ly - smokeCY;
                float dz = lz - smokeCZ;
                float distToSmokeSq = dx * dx + dy * dy + dz * dz;
                if (distToSmokeSq > 48.0F * 48.0F) {
                    continue;
                }
                float range = Math.max(7.0F, Math.min(22.0F, 6.5F + rad * 5.0F));
                float gain = Math.min(2.0F, bc.intensity() * 0.95F * bloomGainMul);
                float score = gain / (3.0F + distToSmokeSq);
                insertScatterPoint(score, lx, ly, lz, range,
                        bloomSampleTmp[4] * gain, bloomSampleTmp[5] * gain, bloomSampleTmp[6] * gain,
                        0.0F, 0.0F, 0.0F, 0.0F);
            }
        }
        // 3. 体积光束（汽车大灯 / 探照灯 / 飞机着陆灯）与烟雾做 3D 丁达尔光柱穿透联动！
        if (IrisAddonConfig.beamEnabled() && beams != null && !beams.isEmpty()) {
            float beamGainMul = Math.max(0.2F, IrisAddonConfig.beamIntensity());
            for (VolumetricBeam b : beams) {
                if (b == null || b.brightness() <= 0.02F) {
                    continue;
                }
                Vector3f axis = new Vector3f(b.axis()).normalize();
                float tanHalf = b.tanHalf();
                if (!(tanHalf > 0.0F) || !Float.isFinite(tanHalf)) {
                    continue;
                }
                float apexX = (float) (b.originX() - eye.x) + b.startOffset() * axis.x;
                float apexY = (float) (b.originY() - eye.y) + b.startOffset() * axis.y;
                float apexZ = (float) (b.originZ() - eye.z) + b.startOffset() * axis.z;
                // 计算烟雾质心到该光锥中心轴的最近距离，挑出真正照到烟雾上的 8 道光束！
                float rx = smokeCX - apexX;
                float ry = smokeCY - apexY;
                float rz = smokeCZ - apexZ;
                float axial = Math.max(0.0F, Math.min(b.coneLength(), rx * axis.x + ry * axis.y + rz * axis.z));
                float px = rx - axis.x * axial;
                float py = ry - axis.y * axial;
                float pz = rz - axis.z * axial;
                float perpDistSq = px * px + py * py + pz * pz;
                float coneR = Math.max(1.5F, tanHalf * axial + 4.0F);
                if (perpDistSq > (coneR + 18.0F) * (coneR + 18.0F)) {
                    continue;
                }
                float gain = Math.min(2.6F, b.brightness() * beamGainMul);
                float score = gain / (4.0F + perpDistSq);
                insertScatterBeam(score, apexX, apexY, apexZ, tanHalf,
                        axis.x, axis.y, axis.z, b.coneLength(),
                        b.baseR() * gain, b.baseG() * gain, b.baseB() * gain,
                        Math.max(0.0F, -b.startOffset()));
            }
        }
    }

    private void insertScatterPoint(float score, float x, float y, float z, float range,
                                    float r, float g, float b, float dirFlag,
                                    float ax, float ay, float az) {
        int slot;
        if (scatterPointCount < MAX_SCATTER_POINTS) {
            slot = scatterPointCount++;
        } else {
            int worst = 0;
            float minScore = scatterPointScore[0];
            for (int i = 1; i < MAX_SCATTER_POINTS; i++) {
                if (scatterPointScore[i] < minScore) {
                    minScore = scatterPointScore[i];
                    worst = i;
                }
            }
            if (score <= minScore) {
                return;
            }
            slot = worst;
        }
        scatterPointScore[slot] = score;
        int o = slot * 4;
        scatterPointPos[o] = x;
        scatterPointPos[o + 1] = y;
        scatterPointPos[o + 2] = z;
        scatterPointPos[o + 3] = range;
        scatterPointCol[o] = r;
        scatterPointCol[o + 1] = g;
        scatterPointCol[o + 2] = b;
        scatterPointCol[o + 3] = dirFlag;
        scatterPointAxis[o] = ax;
        scatterPointAxis[o + 1] = ay;
        scatterPointAxis[o + 2] = az;
        scatterPointAxis[o + 3] = 0.0F;
    }

    private void insertScatterBeam(float score, float apexX, float apexY, float apexZ, float tanHalf,
                                   float ax, float ay, float az, float coneLen,
                                   float r, float g, float b, float axialStart) {
        int slot;
        if (scatterBeamCount < MAX_SCATTER_BEAMS) {
            slot = scatterBeamCount++;
        } else {
            int worst = 0;
            float minScore = scatterBeamScore[0];
            for (int i = 1; i < MAX_SCATTER_BEAMS; i++) {
                if (scatterBeamScore[i] < minScore) {
                    minScore = scatterBeamScore[i];
                    worst = i;
                }
            }
            if (score <= minScore) {
                return;
            }
            slot = worst;
        }
        scatterBeamScore[slot] = score;
        int o = slot * 4;
        scatterBeamApex[o] = apexX;
        scatterBeamApex[o + 1] = apexY;
        scatterBeamApex[o + 2] = apexZ;
        scatterBeamApex[o + 3] = tanHalf;
        scatterBeamAxis[o] = ax;
        scatterBeamAxis[o + 1] = ay;
        scatterBeamAxis[o + 2] = az;
        scatterBeamAxis[o + 3] = coneLen;
        scatterBeamCol[o] = r;
        scatterBeamCol[o + 1] = g;
        scatterBeamCol[o + 2] = b;
        scatterBeamCol[o + 3] = axialStart;
    }

    private int puffCompProgram = -1;
    private int uPuffCompTex = -1;
    private int tailProgram = -1;
    private int tailVao = -1;
    private int tailVbo = -1;
    private int uTailViewProj = -1;
    private int uTailFullDepth = -1;
    private int uTailInvProj = -1;
    private int uTailResolution = -1;
    private int uTailReverseZ = -1;
    private int uTailTime = -1;
    private int uTailAmbient = -1;
    private int emptyVao = -1;
    private int puffFbo = -1;
    private int puffTex = -1;
    private int puffTargetW = -1;
    private int puffTargetH = -1;

    private boolean initialized;
    private boolean failed;

    private float[] skidVerts = new float[0];
    private FloatBuffer skidBuf = BufferUtils.createFloatBuffer(0);
    private float[] puffVerts = new float[0];
    private FloatBuffer puffBuf = BufferUtils.createFloatBuffer(0);
    private float[] tailVerts = new float[4096];
    private FloatBuffer tailBuf = BufferUtils.createFloatBuffer(4096);
    private static final int TAIL_SUBSTEPS = 3;
    private static final int MAX_TAIL_SMOOTH_PTS = IrisGroundEffectsCollector.MAX_TAILLIGHT_NODES * TAIL_SUBSTEPS + 2;
    private final IrisGroundEffectsCollector.TaillightNode[] tailNodesScratch =
            new IrisGroundEffectsCollector.TaillightNode[IrisGroundEffectsCollector.MAX_TAILLIGHT_NODES];
    private final float[] tailPx = new float[MAX_TAIL_SMOOTH_PTS];
    private final float[] tailPy = new float[MAX_TAIL_SMOOTH_PTS];
    private final float[] tailPz = new float[MAX_TAIL_SMOOTH_PTS];
    private final float[] tailR = new float[MAX_TAIL_SMOOTH_PTS];
    private final float[] tailG = new float[MAX_TAIL_SMOOTH_PTS];
    private final float[] tailB = new float[MAX_TAIL_SMOOTH_PTS];
    private final float[] tailW = new float[MAX_TAIL_SMOOTH_PTS];
    private final float[] tailAge = new float[MAX_TAIL_SMOOTH_PTS];
    private final float[] tailInt = new float[MAX_TAIL_SMOOTH_PTS];
    private final float[] tailArc = new float[MAX_TAIL_SMOOTH_PTS];
    private final float[] tailNx = new float[MAX_TAIL_SMOOTH_PTS];
    private final float[] tailNy = new float[MAX_TAIL_SMOOTH_PTS];
    private final float[] tailNz = new float[MAX_TAIL_SMOOTH_PTS];
    private final int[] puffOrder = new int[IrisGroundEffectsCollector.MAX_PUFFS];
    private final float[] puffDistSq = new float[IrisGroundEffectsCollector.MAX_PUFFS];
    private final FloatBuffer matrixBuffer = BufferUtils.createFloatBuffer(16);

    public boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            int sv = GlShaders.compile(GL20.GL_VERTEX_SHADER, "mcoo_skid.vsh", SKID_VERTEX_SHADER);
            int sf = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "mcoo_skid.fsh", SKID_FRAGMENT_SHADER);
            skidProgram = GlShaders.link("mcoo_skid", sv, sf);
            uSkidViewProj = GlStateManager._glGetUniformLocation(skidProgram, "uViewProj");
            uSkidFullDepth = GlStateManager._glGetUniformLocation(skidProgram, "uFullDepth");
            uSkidOpaqueDepth = GlStateManager._glGetUniformLocation(skidProgram, "uOpaqueDepth");
            uSkidInvProj = GlStateManager._glGetUniformLocation(skidProgram, "uInvProj");
            uSkidResolution = GlStateManager._glGetUniformLocation(skidProgram, "uResolution");
            uSkidReverseZ = GlStateManager._glGetUniformLocation(skidProgram, "uReverseZ");
            uSkidAmbient = GlStateManager._glGetUniformLocation(skidProgram, "uAmbient");

            int pv = GlShaders.compile(GL20.GL_VERTEX_SHADER, "mcoo_ground_puff.vsh", PUFF_VERTEX_SHADER);
            int pf = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "mcoo_ground_puff.fsh", PUFF_FRAGMENT_SHADER);
            puffProgram = GlShaders.link("mcoo_ground_puff", pv, pf);
            uPuffViewProj = GlStateManager._glGetUniformLocation(puffProgram, "uViewProj");
            uPuffFullDepth = GlStateManager._glGetUniformLocation(puffProgram, "uFullDepth");
            uPuffInvProj = GlStateManager._glGetUniformLocation(puffProgram, "uInvProj");
            uPuffInvView = GlStateManager._glGetUniformLocation(puffProgram, "uInvView");
            uPuffResolution = GlStateManager._glGetUniformLocation(puffProgram, "uResolution");
            uPuffReverseZ = GlStateManager._glGetUniformLocation(puffProgram, "uReverseZ");
            uPuffAmbient = GlStateManager._glGetUniformLocation(puffProgram, "uAmbient");
            uPuffFogColor = GlStateManager._glGetUniformLocation(puffProgram, "uFogColor");
            uPuffPointCount = GlStateManager._glGetUniformLocation(puffProgram, "uPointCount");
            uPuffPointPos = GlStateManager._glGetUniformLocation(puffProgram, "uPointPos[0]");
            uPuffPointCol = GlStateManager._glGetUniformLocation(puffProgram, "uPointCol[0]");
            uPuffPointAxis = GlStateManager._glGetUniformLocation(puffProgram, "uPointAxis[0]");
            uPuffBeamCount = GlStateManager._glGetUniformLocation(puffProgram, "uBeamCount");
            uPuffBeamApex = GlStateManager._glGetUniformLocation(puffProgram, "uBeamApex[0]");
            uPuffBeamAxis = GlStateManager._glGetUniformLocation(puffProgram, "uBeamAxis[0]");
            uPuffBeamCol = GlStateManager._glGetUniformLocation(puffProgram, "uBeamCol[0]");

            int cv = GlShaders.compile(GL20.GL_VERTEX_SHADER, "mcoo_ground_puff_comp.vsh", PUFF_COMP_VERTEX_SHADER);
            int cf = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "mcoo_ground_puff_comp.fsh", PUFF_COMP_FRAGMENT_SHADER);
            puffCompProgram = GlShaders.link("mcoo_ground_puff_comp", cv, cf);
            uPuffCompTex = GlStateManager._glGetUniformLocation(puffCompProgram, "uPuffTex");

            int tv = GlShaders.compile(GL20.GL_VERTEX_SHADER, "mcoo_ground_tail.vsh", TAIL_VERTEX_SHADER);
            int tf = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "mcoo_ground_tail.fsh", TAIL_FRAGMENT_SHADER);
            tailProgram = GlShaders.link("mcoo_ground_tail", tv, tf);
            uTailViewProj = GlStateManager._glGetUniformLocation(tailProgram, "uViewProj");
            uTailFullDepth = GlStateManager._glGetUniformLocation(tailProgram, "uFullDepth");
            uTailInvProj = GlStateManager._glGetUniformLocation(tailProgram, "uInvProj");
            uTailResolution = GlStateManager._glGetUniformLocation(tailProgram, "uResolution");
            uTailReverseZ = GlStateManager._glGetUniformLocation(tailProgram, "uReverseZ");
            uTailTime = GlStateManager._glGetUniformLocation(tailProgram, "uTime");
            uTailAmbient = GlStateManager._glGetUniformLocation(tailProgram, "uAmbient");

            if (skidProgram <= 0 || puffProgram <= 0 || puffCompProgram <= 0 || tailProgram <= 0
                    || uSkidViewProj < 0 || uSkidFullDepth < 0 || uSkidOpaqueDepth < 0
                    || uSkidInvProj < 0 || uSkidResolution < 0 || uSkidReverseZ < 0 || uSkidAmbient < 0
                    || uPuffViewProj < 0 || uPuffFullDepth < 0 || uPuffInvProj < 0 || uPuffInvView < 0
                    || uPuffResolution < 0 || uPuffReverseZ < 0
                    || uPuffAmbient < 0 || uPuffFogColor < 0
                    || uPuffPointCount < 0 || uPuffBeamCount < 0
                    || uPuffCompTex < 0
                    || uTailViewProj < 0 || uTailFullDepth < 0 || uTailInvProj < 0
                    || uTailResolution < 0 || uTailReverseZ < 0 || uTailTime < 0 || uTailAmbient < 0) {
                throw new IllegalStateException("IrisGroundEffectsRenderer uniform missing");
            }
            emptyVao = GlStateManager._glGenVertexArrays();

            skidVao = GlStateManager._glGenVertexArrays();
            skidVbo = GlStateManager._glGenBuffers();
            int skidStride = SKID_FLOATS_PER_VERTEX * Float.BYTES;
            GlStateManager._glBindVertexArray(skidVao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, skidVbo);
            GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false, skidStride, 0L);
            GlStateManager._vertexAttribPointer(1, 3, GL11.GL_FLOAT, false, skidStride, 3L * Float.BYTES);
            GlStateManager._vertexAttribPointer(2, 4, GL11.GL_FLOAT, false, skidStride, 6L * Float.BYTES);
            for (int i = 0; i <= 2; i++) {
                GlStateManager._enableVertexAttribArray(i);
            }

            puffVao = GlStateManager._glGenVertexArrays();
            puffVbo = GlStateManager._glGenBuffers();
            int puffStride = PUFF_FLOATS_PER_VERTEX * Float.BYTES;
            GlStateManager._glBindVertexArray(puffVao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, puffVbo);
            GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false, puffStride, 0L);
            GlStateManager._vertexAttribPointer(1, 3, GL11.GL_FLOAT, false, puffStride, 3L * Float.BYTES);
            GlStateManager._vertexAttribPointer(2, 4, GL11.GL_FLOAT, false, puffStride, 6L * Float.BYTES);
            GlStateManager._vertexAttribPointer(3, 1, GL11.GL_FLOAT, false, puffStride, 10L * Float.BYTES);
            GlStateManager._vertexAttribPointer(4, 1, GL11.GL_FLOAT, false, puffStride, 11L * Float.BYTES);
            GlStateManager._vertexAttribPointer(5, 1, GL11.GL_FLOAT, false, puffStride, 12L * Float.BYTES);
            GlStateManager._vertexAttribPointer(6, 1, GL11.GL_FLOAT, false, puffStride, 13L * Float.BYTES);
            GlStateManager._vertexAttribPointer(7, 2, GL11.GL_FLOAT, false, puffStride, 14L * Float.BYTES);
            GlStateManager._vertexAttribPointer(8, 3, GL11.GL_FLOAT, false, puffStride, 16L * Float.BYTES);
            for (int i = 0; i <= 8; i++) {
                GlStateManager._enableVertexAttribArray(i);
            }

            tailVao = GlStateManager._glGenVertexArrays();
            tailVbo = GlStateManager._glGenBuffers();
            int tailStride = TAIL_FLOATS_PER_VERTEX * Float.BYTES;
            GlStateManager._glBindVertexArray(tailVao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, tailVbo);
            GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false, tailStride, 0L);
            GlStateManager._vertexAttribPointer(1, 3, GL11.GL_FLOAT, false, tailStride, 3L * Float.BYTES);
            GlStateManager._vertexAttribPointer(2, 4, GL11.GL_FLOAT, false, tailStride, 6L * Float.BYTES);
            for (int i = 0; i <= 2; i++) {
                GlStateManager._enableVertexAttribArray(i);
            }

            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            initialized = true;
            LOGGER.info("IrisGroundEffectsRenderer 已就绪：刹车印/漂移印 + 3D 体积烧胎烟/扬尘 + 高速尾灯流光");
            return true;
        } catch (Throwable throwable) {
            failed = true;
            LOGGER.error("IrisGroundEffectsRenderer 初始化失败", throwable);
            destroy();
            return false;
        }
    }

    /** Pass A（在 BEAM 之前绘制）：地面刹车印先贴到路面，后续车灯体积光束与地面光斑自然照在刹车印上！ */
    public void renderSkids(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets) {
        if (!IrisAddonConfig.flymeEnabled()
                || (!IrisAddonConfig.flymeGroundEffectsEnabled()
                && !IrisAddonConfig.flymeTaillightTrailEnabled()
                && !IrisAddonConfig.flymeJetFlameEnabled())) {
            return;
        }
        IrisGroundEffectsCollector.stepSimulation();
        if (!IrisAddonConfig.flymeGroundEffectsEnabled()
                || IrisGroundEffectsCollector.aliveSkidCount() <= 0
                || pipeline == null || renderTargets == null) {
            return;
        }
        renderInternal(pipeline, renderTargets, true, false, false);
    }

    /** Pass B+C（在 BEAM 之后、LAMP/POINT_LIGHT 之前绘制）：3D 体积烧胎浓烟/路面扬尘 + 高速尾灯/航天器离子流光。 */
    public void renderPuffs(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets) {
        if (!IrisAddonConfig.flymeEnabled() || pipeline == null || renderTargets == null) {
            return;
        }
        boolean wantPuffs = IrisAddonConfig.flymeGroundEffectsEnabled()
                && IrisGroundEffectsCollector.alivePuffCount() > 0;
        boolean wantTails = (IrisAddonConfig.flymeTaillightTrailEnabled()
                || IrisAddonConfig.flymeJetFlameEnabled())
                && IrisGroundEffectsCollector.aliveTaillightRibbonCount() > 0;
        if (!wantPuffs && !wantTails) {
            return;
        }
        renderInternal(pipeline, renderTargets, false, wantPuffs, wantTails);
    }

    private void renderInternal(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets,
                                boolean drawSkids, boolean drawPuffs, boolean drawTails) {
        if (!ensureInitialized()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gameRenderer == null || mc.level == null) {
            return;
        }
        RenderTarget mainTarget = mc.gameRenderer.mainRenderTarget();
        Camera camera = mc.gameRenderer.mainCamera();
        if (mainTarget == null || camera == null || mainTarget.width <= 0 || mainTarget.height <= 0) {
            return;
        }
        int width = mainTarget.width;
        int height = mainTarget.height;
        RenderTargets targets = IrisPipelineAccess.renderTargets(pipeline);
        if (targets == null) {
            return;
        }
        GpuTexture fullDepthTex = targets.getDepthTexture();
        GpuTexture opaqueDepthTex = targets.getDepthTextureNoTranslucents();
        if (!(fullDepthTex instanceof GlTexture glFull) || glFull.glId() <= 0 || fullDepthTex.isClosed()) {
            return;
        }
        int fullDepthId = glFull.glId();
        int opaqueDepthId = (opaqueDepthTex instanceof GlTexture glOp && glOp.glId() > 0 && !opaqueDepthTex.isClosed())
                ? glOp.glId() : fullDepthId;
        GlFramebuffer screenTarget = renderTargets.screenFramebuffer();
        if (screenTarget == null) {
            return;
        }

        Matrix4fc proj = IrisPipelineAccess.projection();
        boolean reverseZ = IrisPipelineAccess.reverseZ(pipeline);
        if (proj == null) {
            return;
        }
        Matrix4f invProj;
        try {
            invProj = new Matrix4f(proj).invert();
        } catch (Throwable ignored) {
            return;
        }
        Matrix4f view = IrisPipelineAccess.viewMatrix(camera);
        Matrix4f invView;
        try {
            invView = new Matrix4f(view).invert();
        } catch (Throwable ignored) {
            return;
        }
        Matrix4f viewProj = new Matrix4f(proj).mul(view);
        Vec3 eye = camera.position();
        float now = IrisGroundEffectsCollector.nowSec();
        int skyDarken = mc.level.getSkyDarken();
        float ambient = 1.0F - Math.max(0.0F, Math.min(1.0F, skyDarken / 11.0F));
        float fogR = 0.07F + 0.55F * ambient;
        float fogG = 0.09F + 0.63F * ambient;
        float fogB = 0.14F + 0.72F * ambient;

        int skidVertCount = drawSkids ? buildSkidVertices(eye, now) : 0;
        int puffVertCount = drawPuffs ? buildPuffVertices(eye, view, viewProj) : 0;
        int tailVertCount = drawTails ? buildTailVertices(eye, now) : 0;
        if (skidVertCount <= 0 && puffVertCount <= 0 && tailVertCount <= 0) {
            return;
        }

        int prevFbo = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            IrisPipelineAccess.forceBindFramebuffer(screenTarget);
            GlStateManager._viewport(0, 0, width, height);
            GlStateManager._disableScissorTest();
            GlStateManager._disableDepthTest();
            GlStateManager._depthMask(false);
            GlStateManager._disableCull();
            GlStateManager._colorMask(0, 0x7);
            GlStateManager._enableBlend(0);
            GlStateManager._blendFuncSeparate(
                    GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA,
                    GL11.GL_ZERO, GL11.GL_ONE);

            bindDepthTex(GL13.GL_TEXTURE0, fullDepthId);
            bindDepthTex(GL13.GL_TEXTURE1, opaqueDepthId);

            // ---- Pass A: Ground Skid Marks ----
            if (skidVertCount > 0) {
                int floats = skidVertCount * SKID_FLOATS_PER_VERTEX;
                if (skidBuf.capacity() < floats) {
                    skidBuf = BufferUtils.createFloatBuffer(Math.max(floats, 1024));
                }
                skidBuf.clear();
                skidBuf.put(skidVerts, 0, floats);
                skidBuf.flip();

                GlStateManager._glUseProgram(skidProgram);
                GlStateManager._glBindVertexArray(skidVao);
                GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, skidVbo);
                GL15.glBufferData(GL15.GL_ARRAY_BUFFER, skidBuf, GL15.GL_STREAM_DRAW);

                matrixBuffer.clear();
                viewProj.get(matrixBuffer);
                GL20.glUniformMatrix4fv(uSkidViewProj, false, matrixBuffer);
                matrixBuffer.clear();
                invProj.get(matrixBuffer);
                GL20.glUniformMatrix4fv(uSkidInvProj, false, matrixBuffer);
                GL20.glUniform1i(uSkidFullDepth, 0);
                GL20.glUniform1i(uSkidOpaqueDepth, 1);
                GL20.glUniform2f(uSkidResolution, (float) width, (float) height);
                GL20.glUniform1i(uSkidReverseZ, reverseZ ? 1 : 0);
                GL20.glUniform1f(uSkidAmbient, ambient);
                GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, skidVertCount);
            }

            // ---- Pass B: Half-res 3D Volumetric Burnout Smoke & Road Dust + Smooth Composite ----
            if (puffVertCount > 0) {
                int halfW = Math.max(1, (width + 1) / 2);
                int halfH = Math.max(1, (height + 1) / 2);
                if (ensurePuffTarget(halfW, halfH)) {
                    int floats = puffVertCount * PUFF_FLOATS_PER_VERTEX;
                    if (puffBuf.capacity() < floats) {
                        puffBuf = BufferUtils.createFloatBuffer(Math.max(floats, 1024));
                    }
                    puffBuf.clear();
                    puffBuf.put(puffVerts, 0, floats);
                    puffBuf.flip();

                    // B1: Render 3D ray-marched clouds into half-res RGBA16F (4x faster GPU fillrate!)
                    GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, puffFbo);
                    GlStateManager._viewport(0, 0, halfW, halfH);
                    GlStateManager._colorMask(0, 0xF);
                    GL11.glClearColor(0.0F, 0.0F, 0.0F, 0.0F);
                    GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);
                    GlStateManager._enableBlend(0);
                    GlStateManager._blendFuncSeparate(
                            GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA,
                            GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);

                    GlStateManager._glUseProgram(puffProgram);
                    GlStateManager._glBindVertexArray(puffVao);
                    GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, puffVbo);
                    GL15.glBufferData(GL15.GL_ARRAY_BUFFER, puffBuf, GL15.GL_STREAM_DRAW);

                    matrixBuffer.clear();
                    viewProj.get(matrixBuffer);
                    GL20.glUniformMatrix4fv(uPuffViewProj, false, matrixBuffer);
                    matrixBuffer.clear();
                    invProj.get(matrixBuffer);
                    GL20.glUniformMatrix4fv(uPuffInvProj, false, matrixBuffer);
                    matrixBuffer.clear();
                    invView.get(matrixBuffer);
                    GL20.glUniformMatrix4fv(uPuffInvView, false, matrixBuffer);
                    GL20.glUniform1i(uPuffFullDepth, 0);
                    GL20.glUniform2f(uPuffResolution, (float) halfW, (float) halfH);
                    GL20.glUniform1i(uPuffReverseZ, reverseZ ? 1 : 0);
                    GL20.glUniform1f(uPuffAmbient, ambient);
                    GL20.glUniform3f(uPuffFogColor, fogR, fogG, fogB);
                    GL20.glUniform1i(uPuffPointCount, scatterPointCount);
                    if (scatterPointCount > 0) {
                        if (uPuffPointPos >= 0) GL20.glUniform4fv(uPuffPointPos, scatterPointPos);
                        if (uPuffPointCol >= 0) GL20.glUniform4fv(uPuffPointCol, scatterPointCol);
                        if (uPuffPointAxis >= 0) GL20.glUniform4fv(uPuffPointAxis, scatterPointAxis);
                    }
                    GL20.glUniform1i(uPuffBeamCount, scatterBeamCount);
                    if (scatterBeamCount > 0) {
                        if (uPuffBeamApex >= 0) GL20.glUniform4fv(uPuffBeamApex, scatterBeamApex);
                        if (uPuffBeamAxis >= 0) GL20.glUniform4fv(uPuffBeamAxis, scatterBeamAxis);
                        if (uPuffBeamCol >= 0) GL20.glUniform4fv(uPuffBeamCol, scatterBeamCol);
                    }
                    GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, puffVertCount);

                    // B2: Smooth bilinear premultiplied composite back onto mainRenderTarget
                    IrisPipelineAccess.forceBindFramebuffer(screenTarget);
                    GlStateManager._viewport(0, 0, width, height);
                    GlStateManager._colorMask(0, 0x7);
                    GlStateManager._enableBlend(0);
                    GlStateManager._blendFuncSeparate(
                            GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA,
                            GL11.GL_ZERO, GL11.GL_ONE);
                    GlStateManager._activeTexture(GL13.GL_TEXTURE2);
                    GlStateManager._bindTexture(0);
                    GlStateManager._bindTexture(puffTex);
                    GlStateManager._glUseProgram(puffCompProgram);
                    GL20.glUniform1i(uPuffCompTex, 2);
                    GlStateManager._glBindVertexArray(emptyVao);
                    GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);
                    GlStateManager._activeTexture(GL13.GL_TEXTURE2);
                    GlStateManager._bindTexture(0);
                    GlStateManager._activeTexture(GL13.GL_TEXTURE0);
                }
            }

            // ---- Pass C: High-Speed (>= 27 m/s) Taillight Light-Stream Ribbons ----
            if (tailVertCount > 0) {
                int floats = tailVertCount * TAIL_FLOATS_PER_VERTEX;
                if (tailBuf.capacity() < floats) {
                    tailBuf = BufferUtils.createFloatBuffer(Math.max(floats, 1024));
                }
                tailBuf.clear();
                tailBuf.put(tailVerts, 0, floats);
                tailBuf.flip();

                IrisPipelineAccess.forceBindFramebuffer(screenTarget);
                GlStateManager._viewport(0, 0, width, height);
                GlStateManager._colorMask(0, 0x7);
                GlStateManager._enableBlend(0);
                // HDR-safe Screen Blend：发光艳丽且多条流光交叉时不发白糊屏！
                GlStateManager._blendFuncSeparate(
                        GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR,
                        GL11.GL_ZERO, GL11.GL_ONE);

                GlStateManager._glUseProgram(tailProgram);
                GlStateManager._glBindVertexArray(tailVao);
                GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, tailVbo);
                GL15.glBufferData(GL15.GL_ARRAY_BUFFER, tailBuf, GL15.GL_STREAM_DRAW);

                matrixBuffer.clear();
                viewProj.get(matrixBuffer);
                GL20.glUniformMatrix4fv(uTailViewProj, false, matrixBuffer);
                matrixBuffer.clear();
                invProj.get(matrixBuffer);
                GL20.glUniformMatrix4fv(uTailInvProj, false, matrixBuffer);
                GL20.glUniform1i(uTailFullDepth, 0);
                GL20.glUniform2f(uTailResolution, (float) width, (float) height);
                GL20.glUniform1i(uTailReverseZ, reverseZ ? 1 : 0);
                GL20.glUniform1f(uTailTime, now);
                GL20.glUniform1f(uTailAmbient, ambient);
                GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, tailVertCount);
            }
        } catch (Throwable throwable) {
            LOGGER.error("IrisGroundEffectsRenderer 渲染失败", throwable);
        } finally {
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            GlStateManager._glUseProgram(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE1);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._colorMask(0, 0xF);
            GlStateManager._depthMask(true);
            GlStateManager._enableDepthTest();
            GlStateManager._enableCull();
            GlStateManager._disableBlend(0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, prevFbo);
        }
    }

    private static void bindDepthTex(int unit, int texId) {
        GlStateManager._activeTexture(unit);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texId);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL30.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);
    }

    private int buildSkidVertices(Vec3 eye, float now) {
        int alive = IrisGroundEffectsCollector.aliveSkidCount();
        if (alive <= 0) {
            return 0;
        }
        int needed = alive * SKID_VERTICES_PER_SEG * SKID_FLOATS_PER_VERTEX;
        if (skidVerts.length < needed) {
            skidVerts = new float[Math.max(needed, 2048)];
        }
        int idx = 0;
        int vertCount = 0;
        IrisGroundEffectsCollector.SkidSegment[] skids = IrisGroundEffectsCollector.skids();
        for (IrisGroundEffectsCollector.SkidSegment s : skids) {
            if (!s.alive) {
                continue;
            }
            float age = now - s.birthSec;
            if (age >= s.lifetimeSec) {
                continue;
            }
            double rx0 = s.x0 - eye.x;
            double ry0 = s.y0 + 0.018D - eye.y;
            double rz0 = s.z0 - eye.z;
            if (rx0 * rx0 + rz0 * rz0 > 128.0D * 128.0D) {
                continue;
            }
            double rx1 = s.x1 - eye.x;
            double ry1 = s.y1 + 0.018D - eye.y;
            double rz1 = s.z1 - eye.z;
            float fade = 1.0F;
            float remaining = s.lifetimeSec - age;
            if (remaining < IrisGroundEffectsCollector.SKID_FADE_SEC) {
                fade = Math.max(0.0F, remaining / IrisGroundEffectsCollector.SKID_FADE_SEC);
            }
            float alpha = s.alpha * fade;
            if (alpha <= 0.006F) {
                continue;
            }
            float ox0 = s.right0X * s.halfWidth0;
            float oz0 = s.right0Z * s.halfWidth0;
            float ox1 = s.right1X * s.halfWidth1;
            float oz1 = s.right1Z * s.halfWidth1;
            float x0L = (float) rx0 - ox0, y0 = (float) ry0, z0L = (float) rz0 - oz0;
            float x0R = (float) rx0 + ox0, z0R = (float) rz0 + oz0;
            float x1L = (float) rx1 - ox1, y1 = (float) ry1, z1L = (float) rz1 - oz1;
            float x1R = (float) rx1 + ox1, z1R = (float) rz1 + oz1;
            float v0 = s.arcStart;
            float v1 = s.arcEnd;

            idx = putSkidVert(idx, x0L, y0, z0L, -1.0F, v0, s, alpha);
            idx = putSkidVert(idx, x0R, y0, z0R, 1.0F, v0, s, alpha);
            idx = putSkidVert(idx, x1R, y1, z1R, 1.0F, v1, s, alpha);
            idx = putSkidVert(idx, x0L, y0, z0L, -1.0F, v0, s, alpha);
            idx = putSkidVert(idx, x1R, y1, z1R, 1.0F, v1, s, alpha);
            idx = putSkidVert(idx, x1L, y1, z1L, -1.0F, v1, s, alpha);
            vertCount += SKID_VERTICES_PER_SEG;
        }
        return vertCount;
    }

    private int putSkidVert(int i, float x, float y, float z, float u, float v,
                            IrisGroundEffectsCollector.SkidSegment s, float a) {
        skidVerts[i] = x;
        skidVerts[i + 1] = y;
        skidVerts[i + 2] = z;
        skidVerts[i + 3] = u;
        skidVerts[i + 4] = v;
        skidVerts[i + 5] = s.slip;
        skidVerts[i + 6] = s.r;
        skidVerts[i + 7] = s.g;
        skidVerts[i + 8] = s.b;
        skidVerts[i + 9] = a;
        return i + SKID_FLOATS_PER_VERTEX;
    }

    private final org.joml.FrustumIntersection puffFrustum = new org.joml.FrustumIntersection();

    private int buildPuffVertices(Vec3 eye, Matrix4f view, Matrix4f viewProj) {
        puffFrustum.set(viewProj);
        IrisGroundEffectsCollector.VolumetricPuff[] puffs = IrisGroundEffectsCollector.puffs();
        int count = 0;
        for (int i = 0; i < puffs.length; i++) {
            IrisGroundEffectsCollector.VolumetricPuff p = puffs[i];
            if (!p.alive) {
                continue;
            }
            float dx = (float) (p.x - eye.x);
            float dy = (float) (p.y - eye.y);
            float dz = (float) (p.z - eye.z);
            float d2 = dx * dx + dy * dy + dz * dz;
            if (d2 > 144.0F * 144.0F || !puffFrustum.testSphere(dx, dy, dz, 1.16f * p.radius + 5f)) {
                continue;
            }
            puffOrder[count] = i;
            puffDistSq[count] = d2;
            count++;
        }
        if (count <= 0) {
            return 0;
        }
        // 由远到近插入排序（count <= 640，耗时 < 0.02 ms，保证透明体积烟尘层次正确）
        for (int i = 1; i < count; i++) {
            int keyIdx = puffOrder[i];
            float keyD2 = puffDistSq[i];
            int j = i - 1;
            while (j >= 0 && puffDistSq[j] < keyD2) {
                puffOrder[j + 1] = puffOrder[j];
                puffDistSq[j + 1] = puffDistSq[j];
                j--;
            }
            puffOrder[j + 1] = keyIdx;
            puffDistSq[j + 1] = keyD2;
        }

        int needed = count * PUFF_VERTICES_PER_PUFF * PUFF_FLOATS_PER_VERTEX;
        if (puffVerts.length < needed) {
            puffVerts = new float[Math.max(needed, 4096)];
        }
        // 从 view 矩阵提取世界空间相机右向量 & 上向量（标准正交相机面片）
        float rightX = view.m00();
        float rightY = view.m10();
        float rightZ = view.m20();
        float upX = view.m01();
        float upY = view.m11();
        float upZ = view.m21();

        int idx = 0;
        int vertCount = 0;
        for (int k = 0; k < count; k++) {
            IrisGroundEffectsCollector.VolumetricPuff p = puffs[puffOrder[k]];
            float cx = (float) (p.x - eye.x);
            float cy = (float) (p.y - eye.y);
            float cz = (float) (p.z - eye.z);
            float ageNorm = Math.max(0.0F, Math.min(1.0F, p.age / Math.max(0.05F, p.lifetime)));
            // 按秒淡入，避免不同寿命的烟团在轮后留下空隙
            float fadeIn = p.atWheel || p.connected ? 1f : Math.min(1.0F, p.age / 0.055F);
            // 平滑高次方渐消尾，配合着色器 3D 丝缕侵蚀，绝不突然弹出消失！
            float fadeOut = (float) Math.pow(1.0F - ageNorm, 1.7D);
            float alpha = p.peakAlpha * fadeIn * fadeOut;
            if (alpha <= 0.004F) {
                continue;
            }
            // 包围面片覆盖最长半轴及近景余量
            float r = p.radius;
            float sx = p.atWheel ? (float) (p.wheelX - eye.x) : cx;
            float sy = p.atWheel ? (float) (p.wheelY - eye.y) : cy;
            float sz = p.atWheel ? (float) (p.wheelZ - eye.z) : cz;
            float ex = p.connected ? (float) (p.tailX - eye.x) : cx;
            float ey = p.connected ? (float) (p.tailY - eye.y) : cy;
            float ez = p.connected ? (float) (p.tailZ - eye.z) : cz;
            float spanX = (ex-sx)*.5f, spanY = (ey-sy)*.5f, spanZ = (ez-sz)*.5f;
            float stretch = (float) Math.sqrt(spanX*spanX + spanY*spanY + spanZ*spanZ);
            if (stretch > 2.5f) {
                spanX = spanY = spanZ = stretch = 0;
            } else {
                cx = sx + spanX; cy = sy + spanY; cz = sz + spanZ;
            }
            float dist = (float) Math.sqrt(cx*cx + cy*cy + cz*cz);
            float quadX = r * 1.24F + Math.abs(rightX*spanX + rightY*spanY + rightZ*spanZ);
            float quadY = r * 1.24F + Math.abs(upX*spanX + upY*spanY + upZ*spanZ);
            float rx = rightX * quadX, ry = rightY * quadX, rz = rightZ * quadX;
            float ux = upX * quadY, uy = upY * quadY, uz = upZ * quadY;
            float pull = Math.min(r * 1.15F + stretch, Math.max(0.0F, dist - 0.15F));
            float invD = dist > 1.0E-4F ? (pull / dist) : 0.0F;
            float qx = cx - cx * invD;
            float qy = cy - cy * invD;
            float qz = cz - cz * invD;
            float isDustF = p.isDust ? 1.0F : 0.0F;
            float blkL = p.blockLight;

            idx = putPuffVert(idx, qx - rx - ux, qy - ry - uy, qz - rz - uz, cx, cy, cz,
                    p.r, p.g, p.b, alpha, r, ageNorm, p.seed, p.spinRate, isDustF, blkL);
            idx = putPuffVert(idx, qx + rx - ux, qy + ry - uy, qz + rz - uz, cx, cy, cz,
                    p.r, p.g, p.b, alpha, r, ageNorm, p.seed, p.spinRate, isDustF, blkL);
            idx = putPuffVert(idx, qx + rx + ux, qy + ry + uy, qz + rz + uz, cx, cy, cz,
                    p.r, p.g, p.b, alpha, r, ageNorm, p.seed, p.spinRate, isDustF, blkL);
            idx = putPuffVert(idx, qx - rx - ux, qy - ry - uy, qz - rz - uz, cx, cy, cz,
                    p.r, p.g, p.b, alpha, r, ageNorm, p.seed, p.spinRate, isDustF, blkL);
            idx = putPuffVert(idx, qx + rx + ux, qy + ry + uy, qz + rz + uz, cx, cy, cz,
                    p.r, p.g, p.b, alpha, r, ageNorm, p.seed, p.spinRate, isDustF, blkL);
            idx = putPuffVert(idx, qx - rx + ux, qy - ry + uy, qz - rz + uz, cx, cy, cz,
                    p.r, p.g, p.b, alpha, r, ageNorm, p.seed, p.spinRate, isDustF, blkL);
            for (int j = idx - PUFF_VERTICES_PER_PUFF * PUFF_FLOATS_PER_VERTEX; j < idx; j += PUFF_FLOATS_PER_VERTEX) {
                puffVerts[j+16] = spanX; puffVerts[j+17] = spanY; puffVerts[j+18] = spanZ;
            }
            vertCount += PUFF_VERTICES_PER_PUFF;
        }
        return vertCount;
    }

    private int putPuffVert(int i, float x, float y, float z, float cx, float cy, float cz,
                            float r, float g, float b, float a,
                            float radius, float ageNorm, float seed, float spin,
                            float isDust, float blockLight) {
        puffVerts[i] = x;
        puffVerts[i + 1] = y;
        puffVerts[i + 2] = z;
        puffVerts[i + 3] = cx;
        puffVerts[i + 4] = cy;
        puffVerts[i + 5] = cz;
        puffVerts[i + 6] = r;
        puffVerts[i + 7] = g;
        puffVerts[i + 8] = b;
        puffVerts[i + 9] = a;
        puffVerts[i + 10] = radius;
        puffVerts[i + 11] = ageNorm;
        puffVerts[i + 12] = seed;
        puffVerts[i + 13] = spin;
        puffVerts[i + 14] = isDust;
        puffVerts[i + 15] = blockLight;
        return i + PUFF_FLOATS_PER_VERTEX;
    }

    /** Catmull-Rom 样条插值辅助（零分配，让 30 FPS 高速急弯流光丝带如丝般圆润无折角）。 */
    private static float catmullRom(float p0, float p1, float p2, float p3, float t) {
        float t2 = t * t;
        float t3 = t2 * t;
        return 0.5F * ((2.0F * p1)
                + (-p0 + p2) * t
                + (2.0F * p0 - 5.0F * p1 + 4.0F * p2 - p3) * t2
                + (-p0 + 3.0F * p1 - 3.0F * p2 + p3) * t3);
    }

    /** 构造全部高速尾灯流光丝带的 Catmull-Rom 平滑面向相机三角形带（零拐角裂纹、零折线）。 */
    private int buildTailVertices(Vec3 eye, float now) {
        int idx = 0;
        int vertCount = 0;
        for (IrisGroundEffectsCollector.TaillightRibbon ribbon : IrisGroundEffectsCollector.taillightRibbons()) {
            int n = ribbon.nodes.size();
            if (n < 2) {
                continue;
            }
            int rawCount = 0;
            for (IrisGroundEffectsCollector.TaillightNode node : ribbon.nodes) {
                if (rawCount >= tailNodesScratch.length) {
                    break;
                }
                tailNodesScratch[rawCount++] = node;
            }
            if (rawCount < 2) {
                continue;
            }
            // 按 segmentId 逐段独立做 Catmull-Rom 3 细分，刹车灯间歇亮灭不跨段拉直线
            int runStart = 0;
            while (runStart < rawCount) {
                int segId = tailNodesScratch[runStart].segmentId;
                int runEnd = runStart + 1;
                while (runEnd < rawCount && tailNodesScratch[runEnd].segmentId == segId) {
                    runEnd++;
                }
                int runLen = runEnd - runStart;
                if (runLen < 2) {
                    runStart = runEnd;
                    continue;
                }
                int count = 0;
                for (int seg = runStart; seg < runEnd - 1; seg++) {
                    IrisGroundEffectsCollector.TaillightNode n0 = tailNodesScratch[Math.max(runStart, seg - 1)];
                    IrisGroundEffectsCollector.TaillightNode n1 = tailNodesScratch[seg];
                    IrisGroundEffectsCollector.TaillightNode n2 = tailNodesScratch[seg + 1];
                    IrisGroundEffectsCollector.TaillightNode n3 = tailNodesScratch[Math.min(runEnd - 1, seg + 2)];
                    float x0 = (float) (n0.x - eye.x), y0 = (float) (n0.y - eye.y), z0 = (float) (n0.z - eye.z);
                    float x1 = (float) (n1.x - eye.x), y1 = (float) (n1.y - eye.y), z1 = (float) (n1.z - eye.z);
                    float x2 = (float) (n2.x - eye.x), y2 = (float) (n2.y - eye.y), z2 = (float) (n2.z - eye.z);
                    float x3 = (float) (n3.x - eye.x), y3 = (float) (n3.y - eye.y), z3 = (float) (n3.z - eye.z);
                    float age1 = Math.max(0.0F, Math.min(1.0F, (now - n1.birthSec) / Math.max(0.05F, n1.lifetimeSec)));
                    float age2 = Math.max(0.0F, Math.min(1.0F, (now - n2.birthSec) / Math.max(0.05F, n2.lifetimeSec)));
                    int steps = (seg == runEnd - 2) ? TAIL_SUBSTEPS : (TAIL_SUBSTEPS - 1);
                    for (int s = 0; s <= steps; s++) {
                        if (count >= MAX_TAIL_SMOOTH_PTS) {
                            break;
                        }
                        float t = (float) s / (float) TAIL_SUBSTEPS;
                        tailPx[count] = catmullRom(x0, x1, x2, x3, t);
                        tailPy[count] = catmullRom(y0, y1, y2, y3, t);
                        tailPz[count] = catmullRom(z0, z1, z2, z3, t);
                        tailR[count] = n1.r + (n2.r - n1.r) * t;
                        tailG[count] = n1.g + (n2.g - n1.g) * t;
                        tailB[count] = n1.b + (n2.b - n1.b) * t;
                        float age = age1 + (age2 - age1) * t;
                        float hw = n1.halfWidth + (n2.halfWidth - n1.halfWidth) * t;
                        tailAge[count] = age;
                        tailW[count] = hw * (1.0F - 0.72F * age);
                        tailInt[count] = n1.intensity + (n2.intensity - n1.intensity) * t;
                        tailArc[count] = n1.arcLen + (n2.arcLen - n1.arcLen) * t;
                        count++;
                    }
                }
                runStart = runEnd;
                if (count < 2) {
                    continue;
                }
                // 逐细分点计算平滑切线并叉乘视线向量得到相机平面展开法向
                for (int i = 0; i < count; i++) {
                    int iPrev = Math.max(0, i - 1);
                    int iNext = Math.min(count - 1, i + 1);
                    float tx = tailPx[iNext] - tailPx[iPrev];
                    float ty = tailPy[iNext] - tailPy[iPrev];
                    float tz = tailPz[iNext] - tailPz[iPrev];
                    float tLen = (float) Math.sqrt(tx * tx + ty * ty + tz * tz);
                    if (tLen > 1.0E-5F) {
                        tx /= tLen;
                        ty /= tLen;
                        tz /= tLen;
                    } else {
                        tx = 0.0F;
                        ty = 0.0F;
                        tz = 1.0F;
                    }
                    float vx = -tailPx[i];
                    float vy = -tailPy[i];
                    float vz = -tailPz[i];
                    float vLen = (float) Math.sqrt(vx * vx + vy * vy + vz * vz);
                    if (vLen > 1.0E-5F) {
                        vx /= vLen;
                        vy /= vLen;
                        vz /= vLen;
                    } else {
                        vx = 0.0F;
                        vy = 1.0F;
                        vz = 0.0F;
                    }
                    float nx = ty * vz - tz * vy;
                    float ny = tz * vx - tx * vz;
                    float nz = tx * vy - ty * vx;
                    float nLen = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
                    if (nLen > 1.0E-5F) {
                        nx /= nLen;
                        ny /= nLen;
                        nz /= nLen;
                    } else {
                        nx = 0.0F;
                        ny = 1.0F;
                        nz = 0.0F;
                    }
                    if (i > 0 && (nx * tailNx[i - 1] + ny * tailNy[i - 1] + nz * tailNz[i - 1]) < 0.0F) {
                        nx = -nx;
                        ny = -ny;
                        nz = -nz;
                    }
                    tailNx[i] = nx;
                    tailNy[i] = ny;
                    tailNz[i] = nz;
                }

                int needed = idx + (count - 1) * 6 * TAIL_FLOATS_PER_VERTEX;
                if (tailVerts.length < needed) {
                    int newLen = tailVerts.length;
                    while (newLen < needed) {
                        newLen *= 2;
                    }
                    tailVerts = java.util.Arrays.copyOf(tailVerts, newLen);
                }

                for (int i = 0; i < count - 1; i++) {
                    float wA = tailW[i], wB = tailW[i + 1];
                    float ax = tailPx[i], ay = tailPy[i], az = tailPz[i];
                    float bx = tailPx[i + 1], by = tailPy[i + 1], bz = tailPz[i + 1];
                    float oxA = tailNx[i] * wA, oyA = tailNy[i] * wA, ozA = tailNz[i] * wA;
                    float oxB = tailNx[i + 1] * wB, oyB = tailNy[i + 1] * wB, ozB = tailNz[i + 1] * wB;

                    idx = putTailVert(idx, ax - oxA, ay - oyA, az - ozA, tailR[i], tailG[i], tailB[i], -1.0F, tailAge[i], tailInt[i], tailArc[i]);
                    idx = putTailVert(idx, ax + oxA, ay + oyA, az + ozA, tailR[i], tailG[i], tailB[i], 1.0F, tailAge[i], tailInt[i], tailArc[i]);
                    idx = putTailVert(idx, bx + oxB, by + oyB, bz + ozB, tailR[i + 1], tailG[i + 1], tailB[i + 1], 1.0F, tailAge[i + 1], tailInt[i + 1], tailArc[i + 1]);
                    idx = putTailVert(idx, ax - oxA, ay - oyA, az - ozA, tailR[i], tailG[i], tailB[i], -1.0F, tailAge[i], tailInt[i], tailArc[i]);
                    idx = putTailVert(idx, bx + oxB, by + oyB, bz + ozB, tailR[i + 1], tailG[i + 1], tailB[i + 1], 1.0F, tailAge[i + 1], tailInt[i + 1], tailArc[i + 1]);
                    idx = putTailVert(idx, bx - oxB, by - oyB, bz - ozB, tailR[i + 1], tailG[i + 1], tailB[i + 1], -1.0F, tailAge[i + 1], tailInt[i + 1], tailArc[i + 1]);
                    vertCount += 6;
                }
            }
        }
        return vertCount;
    }

    private int putTailVert(int i, float x, float y, float z,
                            float r, float g, float b,
                            float side, float ageNorm, float intensity, float arcLen) {
        tailVerts[i] = x;
        tailVerts[i + 1] = y;
        tailVerts[i + 2] = z;
        tailVerts[i + 3] = r;
        tailVerts[i + 4] = g;
        tailVerts[i + 5] = b;
        tailVerts[i + 6] = side;
        tailVerts[i + 7] = ageNorm;
        tailVerts[i + 8] = intensity;
        tailVerts[i + 9] = arcLen;
        return i + TAIL_FLOATS_PER_VERTEX;
    }

    private boolean ensurePuffTarget(int w, int h) {
        if (puffFbo > 0 && puffTex > 0 && puffTargetW == w && puffTargetH == h) {
            return true;
        }
        destroyPuffTarget();
        int prevFbo = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            int tex = GlStateManager._genTexture();
            GlStateManager._activeTexture(GL13.GL_TEXTURE2);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(tex);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA16F, w, h, 0,
                    GL11.GL_RGBA, GL30.GL_HALF_FLOAT, (java.nio.ByteBuffer) null);
            int fbo = GlStateManager.glGenFramebuffers();
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, tex, 0);
            GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
            int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
            if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                GlStateManager._glDeleteFramebuffers(fbo);
                GlStateManager._deleteTexture(tex);
                return false;
            }
            puffFbo = fbo;
            puffTex = tex;
            puffTargetW = w;
            puffTargetH = h;
            return true;
        } catch (Throwable ignored) {
            destroyPuffTarget();
            return false;
        } finally {
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, prevFbo);
        }
    }

    private void destroyPuffTarget() {
        if (puffFbo > 0) {
            try { GlStateManager._glDeleteFramebuffers(puffFbo); } catch (Throwable ignored) { }
            puffFbo = -1;
        }
        if (puffTex > 0) {
            try { GlStateManager._deleteTexture(puffTex); } catch (Throwable ignored) { }
            puffTex = -1;
        }
        puffTargetW = -1;
        puffTargetH = -1;
    }

    public void destroy() {
        destroyPuffTarget();
        if (emptyVao > 0) {
            try { GL30.glDeleteVertexArrays(emptyVao); } catch (Throwable ignored) { }
            emptyVao = -1;
        }
        if (puffCompProgram > 0) {
            try { GlStateManager.glDeleteProgram(puffCompProgram); } catch (Throwable ignored) { }
            puffCompProgram = -1;
        }
        if (skidVao > 0) {
            try { GL30.glDeleteVertexArrays(skidVao); } catch (Throwable ignored) { }
            skidVao = -1;
        }
        if (skidVbo > 0) {
            try { GlStateManager._glDeleteBuffers(skidVbo); } catch (Throwable ignored) { }
            skidVbo = -1;
        }
        if (skidProgram > 0) {
            try { GlStateManager.glDeleteProgram(skidProgram); } catch (Throwable ignored) { }
            skidProgram = -1;
        }
        if (puffVao > 0) {
            try { GL30.glDeleteVertexArrays(puffVao); } catch (Throwable ignored) { }
            puffVao = -1;
        }
        if (puffVbo > 0) {
            try { GlStateManager._glDeleteBuffers(puffVbo); } catch (Throwable ignored) { }
            puffVbo = -1;
        }
        if (puffProgram > 0) {
            try { GlStateManager.glDeleteProgram(puffProgram); } catch (Throwable ignored) { }
            puffProgram = -1;
        }
        if (tailVao > 0) {
            try { GL30.glDeleteVertexArrays(tailVao); } catch (Throwable ignored) { }
            tailVao = -1;
        }
        if (tailVbo > 0) {
            try { GlStateManager._glDeleteBuffers(tailVbo); } catch (Throwable ignored) { }
            tailVbo = -1;
        }
        if (tailProgram > 0) {
            try { GlStateManager.glDeleteProgram(tailProgram); } catch (Throwable ignored) { }
            tailProgram = -1;
        }
        initialized = false;
    }
}
