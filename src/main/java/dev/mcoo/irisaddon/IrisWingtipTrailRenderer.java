package dev.mcoo.irisaddon;

import java.nio.FloatBuffer;
import java.util.ArrayList;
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
import net.minecraft.client.multiplayer.ClientLevel;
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
 * 电影级 GPU 飞机翼尖扰流 + 真 3D 光线步进蓬松体积尾迹云渲染器（OpenGL 3.3 Core，零 shaderpack 依赖）。
 *
 * <ul>
 *   <li><b>第三人称玩家遮挡（v1.8.1）</b>：双 Pass 均引入与体积光束同款的
 *       {@code depthtex1 + depthtex0 + 3D VoxelGrid} 判别——玻璃/水体保持透视，
 *       第三人称玩家身体与半透明机身零件严格遮挡扰流与尾迹云；</li>
 *   <li><b>云团域扭曲（Domain-Warped 3D Billow）</b>：用宏/中/细三尺度 3D 云噪声直接雕刻云体轮廓，
 *       打破“光滑粗管子”感，贴近观看依然如光影自带体积云般蓬松柔和；</li>
 *   <li><b>无缝分段交棒</b>：高空下扰流丝带在 {@code age 0.025..0.085} 干净收束，
 *       真 3D 体积尾迹云从 {@code age 0.055..0.18} 顺滑绽放，彻底避免细丝插进云团内部。</li>
 * </ul>
 */
public final class IrisWingtipTrailRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcoo_light_iris_addon");

    private static final int RIBBON_FLOATS = 12;
    private static final int INITIAL_RIBBON_VERTICES = 8192;

    private static final int VOL_FLOATS = 26;
    private static final int INITIAL_VOL_VERTICES = 8192;
    private static final float VOL_MERGE_SPACING = 4.2F;
    private static final int PRISM_SIDES = 6;

    // =========================================================================
    // Pass 1 Shaders: 丝滑翼尖扰流（带 depthtex0 玩家遮挡 + 干净交棒给尾迹云）
    // =========================================================================

    private static final String RIBBON_VS = """
            #version 330 core
            layout(location = 0) in vec3 aCamRelPos;
            layout(location = 1) in vec4 aTrailA; // x=arcLen, y=side(-1..+1), z=ageNorm(0..1), w=intensity
            layout(location = 2) in vec4 aTrailB; // x=distFromTip, y=seed, z=halfWidthBlocks, w=contrailFactor
            layout(location = 3) in float aTailCap;

            uniform mat4 uViewProj;

            out vec3 vCamRelPos;
            out float vArcLen;
            out float vSide;
            out float vAge;
            out float vIntensity;
            out float vTipDist;
            out float vSeed;
            out float vHalfW;
            out float vContrail;
            out float vTailCap;

            void main() {
                vCamRelPos = aCamRelPos;
                vArcLen = aTrailA.x;
                vSide = aTrailA.y;
                vAge = aTrailA.z;
                vIntensity = aTrailA.w;
                vTipDist = aTrailB.x;
                vSeed = aTrailB.y;
                vHalfW = aTrailB.z;
                vContrail = aTrailB.w;
                vTailCap = aTailCap;
                gl_Position = uViewProj * vec4(aCamRelPos, 1.0);
            }
            """;

    private static final String RIBBON_FS = """
            #version 330 core
            in vec3 vCamRelPos;
            in float vArcLen;
            in float vSide;
            in float vAge;
            in float vIntensity;
            in float vTipDist;
            in float vSeed;
            in float vHalfW;
            in float vContrail;
            in float vTailCap;

            out vec4 fragColor;

            uniform sampler2D uSceneDepth;
            uniform sampler2D uFullDepth;
            uniform sampler2D uSceneColor;
            uniform sampler3D uVoxelTex;
            uniform int uHasVoxelGrid;
            uniform vec3 uCamMinusVoxelMin;
            uniform ivec3 uVoxelSize;
            uniform ivec3 uTexelBase;
            uniform mat4 uInvProj;
            uniform mat4 uInvView;
            uniform vec2 uResolution;
            uniform int uReverseZ;
            uniform float uTime;
            uniform float uIntensityScale;
            uniform float uCloudBottomRelY;
            uniform float uCloudTopRelY;
            uniform vec2 uSkyPhase; // x = sunset, y = night
            uniform int uHasSceneColor;
            uniform vec3 uVaporColor;
            uniform vec3 uCoreTint;

            const ivec3 VOXEL_MASK = ivec3(255, 255, 255);

            int sampleWorldVoxel(vec3 camRelPos) {
                if (uHasVoxelGrid == 0) {
                    return 0;
                }
                ivec3 local = ivec3(floor(camRelPos + uCamMinusVoxelMin));
                if (any(lessThan(local, ivec3(0))) || any(greaterThanEqual(local, uVoxelSize))) {
                    return 0;
                }
                ivec3 texel = (local + uTexelBase) & VOXEL_MASK;
                vec2 rg = texelFetch(uVoxelTex, texel, 0).rg;
                return int(floor(rg.r * 255.0 + 0.5)) + (int(floor(rg.g * 255.0 + 0.5)) << 8);
            }

            float effectiveSceneDist(vec2 screenUv, vec3 camOrigin) {
                vec2 ndcXY = screenUv * 2.0 - 1.0;
                float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
                float dOpaque = texture(uSceneDepth, screenUv).r;
                float opNdcZ = (uReverseZ != 0) ? (1.0 - dOpaque) * 2.0 - 1.0 : dOpaque * 2.0 - 1.0;
                vec4 opView = uInvProj * vec4(ndcXY, opNdcZ, 1.0);
                bool opSky = !(opView.w > 1.0e-6 && abs(dOpaque - farValue) > 1.0e-7);
                float tScene = opSky ? 1.0e9 : length(opView.xyz / opView.w);

                float dFull = texture(uFullDepth, screenUv).r;
                float fullNdcZ = (uReverseZ != 0) ? (1.0 - dFull) * 2.0 - 1.0 : dFull * 2.0 - 1.0;
                vec4 fullView = uInvProj * vec4(ndcXY, fullNdcZ, 1.0);
                bool fullSky = !(fullView.w > 1.0e-6 && abs(dFull - farValue) > 1.0e-7);
                if (!fullSky) {
                    vec3 fullViewPos = fullView.xyz / fullView.w;
                    float tFull = length(fullViewPos);
                    if (tFull + 0.04 < tScene) {
                        vec3 pFull = (uInvView * vec4(fullViewPos, 1.0)).xyz;
                        int vCode = sampleWorldVoxel(pFull + normalize(pFull - camOrigin) * 0.04);
                        // 玻璃/水（code 2..18）透视，第三人称玩家/实体（code < 2 || >= 20）严格遮挡！
                        if (vCode < 2 || vCode >= 20) {
                            tScene = tFull;
                        }
                    }
                }
                return tScene;
            }

            /**
             * 光影体积云层遮挡透射率（0 = 被云层完全遮挡，1 = 穿过晴空/云缝完全可见）：
             * 仅当视线从相机到目标点在三维空间中真正穿过光影云层 [uCloudBottomRelY, uCloudTopRelY] 时才介入，
             * 并结合场景画面 uSceneColor 判别该像素是否为云朵（蓝天/森林空隙保持 100% 透出）。
             */
            float shaderCloudOcclusion(vec3 ro, vec3 rd, float tPoint, vec2 screenUv) {
                if (uHasSceneColor == 0) {
                    return 1.0;
                }
                float slabLen = 0.0;
                if (abs(rd.y) < 1.0e-4) {
                    if (ro.y >= uCloudBottomRelY && ro.y <= uCloudTopRelY) {
                        slabLen = tPoint;
                    }
                } else {
                    float t0 = (uCloudBottomRelY - ro.y) / rd.y;
                    float t1 = (uCloudTopRelY - ro.y) / rd.y;
                    float tEnter = max(0.0, min(t0, t1));
                    float tExit = min(tPoint, max(t0, t1));
                    slabLen = max(0.0, tExit - tEnter);
                }
                if (slabLen <= 0.05) {
                    return 1.0;
                }
                vec3 sc = texture(uSceneColor, screenUv).rgb;
                float luma = dot(sc, vec3(0.2126, 0.7152, 0.0722));
                float maxC = max(max(sc.r, sc.g), sc.b);
                float minC = min(min(sc.r, sc.g), sc.b);
                float sat = (maxC - minC) / max(maxC, 1.0e-4);
                float sunset = uSkyPhase.x;
                float night = uSkyPhase.y;

                float cloudCover;
                if (rd.y >= 0.0) {
                    // 从云下仰望高空尾迹云：蓝天高蓝差（b - r > 0.12），云朵呈明亮中性/暖白
                    float blueSky = smoothstep(0.04, 0.16, sc.b - sc.r);
                    float brightEnough = smoothstep(mix(0.24, 0.08, night), mix(0.52, 0.22, night), luma);
                    // 黄昏地平线附近天空本身偏暖金，仅仰角 > 8° 时保留强遮挡，避免误挡地平线霞光中的尾迹
                    float horizonGuard = mix(1.0, smoothstep(0.04, 0.24, rd.y), sunset * 0.65);
                    cloudCover = (1.0 - blueSky) * brightEnough * horizonGuard;
                } else {
                    // 从云上俯看沉入云海的尾迹：云海呈明亮低饱和白/黄昏金云，地面森林偏绿偏暗
                    float greenGround = smoothstep(0.02, 0.10, sc.g - max(sc.r, sc.b));
                    float brightCloud = smoothstep(mix(0.40, 0.14, night), mix(0.68, 0.30, night), luma);
                    float lowSat = mix(smoothstep(0.32, 0.12, sat), 1.0, sunset * 0.75);
                    cloudCover = brightCloud * lowSat * (1.0 - greenGround);
                }
                return exp(-slabLen * 0.125 * clamp(cloudCover, 0.0, 1.0));
            }

            float hash21(vec2 p) {
                p = fract(p * vec2(123.34, 456.21));
                p += dot(p, p + 45.32);
                return fract(p.x * p.y);
            }

            float vnoise(vec2 p) {
                vec2 i = floor(p);
                vec2 f = fract(p);
                vec2 u = f * f * (3.0 - 2.0 * f);
                float a = hash21(i);
                float b = hash21(i + vec2(1.0, 0.0));
                float c = hash21(i + vec2(0.0, 1.0));
                float d = hash21(i + vec2(1.0, 1.0));
                return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
            }

            float fbm3(vec2 p) {
                float v = 0.0;
                float amp = 0.54;
                for (int i = 0; i < 3; i++) {
                    v += amp * vnoise(p);
                    p = p * 2.05 + vec2(13.7, 7.3);
                    amp *= 0.5;
                }
                return v;
            }

            float quintic(float x) {
                float t = clamp(x, 0.0, 1.0);
                return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
            }

            void main() {
                float age = clamp(vAge, 0.0, 1.0);
                float absSide = abs(vSide);
                if (absSide >= 1.0 || vTailCap <= 0.001) {
                    discard;
                }

                // 高空有尾迹云时：扰流细丝在 age 0.04..0.16 柔滑消散，自然融入刚起雾的冰晶薄纱，零穿丝零断档！
                float handoff = (vContrail > 0.01) ? (1.0 - smoothstep(0.04, 0.16, age)) : 1.0;
                if (handoff <= 0.002) {
                    discard;
                }

                vec2 screenUv = gl_FragCoord.xy / uResolution;
                vec3 camOrigin = (uInvView * vec4(0.0, 0.0, 0.0, 1.0)).xyz;
                float tScene = effectiveSceneDist(screenUv, camOrigin);
                float tFrag = length(vCamRelPos - camOrigin);
                if (tFrag > tScene + 0.01) {
                    discard;
                }
                float depthSoft = smoothstep(0.0, 0.30 + vHalfW * 0.50, tScene - tFrag);
                vec3 rayDir = (vCamRelPos - camOrigin) / max(tFrag, 1.0e-4);
                float cloudVis = shaderCloudOcclusion(camOrigin, rayDir, tFrag, screenUv);
                if (cloudVis < 0.005) {
                    discard;
                }

                float spiralOffset = sin(vArcLen * 1.50 - uTime * 3.2 + vSeed) * (0.08 + 0.14 * age);
                float coreDist = abs(vSide - spiralOffset);
                float stream = fbm3(vec2(vArcLen * 0.20 - uTime * 0.26 + vSeed, vSide * 4.4 + vSeed * 0.37));
                float fine = vnoise(vec2(vArcLen * 0.62 - uTime * 0.16 + vSeed * 1.9, vSide * 7.8));
                float wispField = stream * 0.72 + fine * 0.28;

                float rem = 1.0 - age;
                float fadeCurve = quintic(rem) * (0.35 + 0.65 * rem);
                float evapRadius = mix(1.0, 0.38, smoothstep(0.30, 1.0, age));
                float rNorm = absSide / max(evapRadius, 0.1);

                float coreSharp = mix(14.0, 4.0, pow(age, 0.62));
                float core = exp(-coreDist * coreDist * coreSharp)
                        * mix(1.0, 0.25 + 0.75 * stream, smoothstep(0.20, 0.85, age));
                float sheath = smoothstep(1.0, 0.04, rNorm)
                        * smoothstep(0.14 + 0.62 * pow(age, 1.10), 0.88, wispField + 0.34 * rem);

                float headFade = smoothstep(0.0, 0.42, vTipDist);
                float tailSafe = quintic(vTailCap);
                float density = (core * 0.86 + sheath * 0.64) * fadeCurve * handoff * headFade * tailSafe
                        * vIntensity * uIntensityScale;

                float alpha = clamp(density * 0.78, 0.0, 0.88) * depthSoft * cloudVis;
                if (alpha < 0.002) {
                    discard;
                }
                vec3 col = mix(uVaporColor, uCoreTint, clamp(core * 0.85 + 0.12, 0.0, 1.0));
                col *= (0.93 + 0.12 * stream);
                fragColor = vec4(col, alpha);
            }
            """;

    // =========================================================================
    // Pass 2 Shaders: 真 3D 光线步进蓬松体积尾迹云（Complementary 风格柔雾积云）
    // =========================================================================

    private static final String VOL_VS = """
            #version 330 core
            layout(location = 0) in vec3 aVertexPos;
            layout(location = 1) in vec4 aP0R0;
            layout(location = 2) in vec4 aP1R1;
            layout(location = 3) in vec4 aN0Age0;
            layout(location = 4) in vec4 aN1Age1;
            layout(location = 5) in vec4 aMeta;  // x=arc0, y=arc1, z=contrailFactor, w=tailCap
            layout(location = 6) in vec3 aExtra; // x=seed, y=intensity0, z=intensity1

            uniform mat4 uViewProj;

            out vec3 vCamRelPos;
            flat out vec4 vP0R0;
            flat out vec4 vP1R1;
            flat out vec4 vN0Age0;
            flat out vec4 vN1Age1;
            flat out vec4 vMeta;
            flat out vec3 vExtra;

            void main() {
                vCamRelPos = aVertexPos;
                vP0R0 = aP0R0;
                vP1R1 = aP1R1;
                vN0Age0 = aN0Age0;
                vN1Age1 = aN1Age1;
                vMeta = aMeta;
                vExtra = aExtra;
                gl_Position = uViewProj * vec4(aVertexPos, 1.0);
            }
            """;

    private static final String VOL_FS = """
            #version 330 core
            in vec3 vCamRelPos;
            flat in vec4 vP0R0;
            flat in vec4 vP1R1;
            flat in vec4 vN0Age0;
            flat in vec4 vN1Age1;
            flat in vec4 vMeta;
            flat in vec3 vExtra;

            out vec4 fragColor;

            uniform sampler2D uSceneDepth;
            uniform sampler2D uFullDepth;
            uniform sampler2D uSceneColor;
            uniform sampler3D uVoxelTex;
            uniform int uHasVoxelGrid;
            uniform vec3 uCamMinusVoxelMin;
            uniform ivec3 uVoxelSize;
            uniform ivec3 uTexelBase;
            uniform mat4 uInvProj;
            uniform mat4 uInvView;
            uniform vec2 uResolution;
            uniform int uReverseZ;
            uniform float uTime;
            uniform float uIntensityScale;
            uniform float uCloudBottomRelY;
            uniform float uCloudTopRelY;
            uniform vec2 uSkyPhase;
            uniform int uHasSceneColor;
            uniform vec3 uCamWorldPos;
            uniform vec3 uSunDir;
            uniform vec3 uSunColor;
            uniform vec3 uShadowColor;

            const ivec3 VOXEL_MASK = ivec3(255, 255, 255);

            int sampleWorldVoxel(vec3 camRelPos) {
                if (uHasVoxelGrid == 0) {
                    return 0;
                }
                ivec3 local = ivec3(floor(camRelPos + uCamMinusVoxelMin));
                if (any(lessThan(local, ivec3(0))) || any(greaterThanEqual(local, uVoxelSize))) {
                    return 0;
                }
                ivec3 texel = (local + uTexelBase) & VOXEL_MASK;
                vec2 rg = texelFetch(uVoxelTex, texel, 0).rg;
                return int(floor(rg.r * 255.0 + 0.5)) + (int(floor(rg.g * 255.0 + 0.5)) << 8);
            }

            float effectiveSceneDist(vec2 screenUv, vec3 camOrigin) {
                vec2 ndcXY = screenUv * 2.0 - 1.0;
                float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
                float dOpaque = texture(uSceneDepth, screenUv).r;
                float opNdcZ = (uReverseZ != 0) ? (1.0 - dOpaque) * 2.0 - 1.0 : dOpaque * 2.0 - 1.0;
                vec4 opView = uInvProj * vec4(ndcXY, opNdcZ, 1.0);
                bool opSky = !(opView.w > 1.0e-6 && abs(dOpaque - farValue) > 1.0e-7);
                float tScene = opSky ? 1.0e9 : length(opView.xyz / opView.w);

                float dFull = texture(uFullDepth, screenUv).r;
                float fullNdcZ = (uReverseZ != 0) ? (1.0 - dFull) * 2.0 - 1.0 : dFull * 2.0 - 1.0;
                vec4 fullView = uInvProj * vec4(ndcXY, fullNdcZ, 1.0);
                bool fullSky = !(fullView.w > 1.0e-6 && abs(dFull - farValue) > 1.0e-7);
                if (!fullSky) {
                    vec3 fullViewPos = fullView.xyz / fullView.w;
                    float tFull = length(fullViewPos);
                    if (tFull + 0.04 < tScene) {
                        vec3 pFull = (uInvView * vec4(fullViewPos, 1.0)).xyz;
                        int vCode = sampleWorldVoxel(pFull + normalize(pFull - camOrigin) * 0.04);
                        if (vCode < 2 || vCode >= 20) {
                            tScene = tFull;
                        }
                    }
                }
                return tScene;
            }

            /** 与 Pass 1 同口径的光影体积云层遮挡估算：云层挡住尾迹，云缝蓝天完整透出。 */
            float estimateCloudCover(vec3 rd, vec2 screenUv) {
                if (uHasSceneColor == 0) {
                    return 0.0;
                }
                vec3 sc = texture(uSceneColor, screenUv).rgb;
                float luma = dot(sc, vec3(0.2126, 0.7152, 0.0722));
                float maxC = max(max(sc.r, sc.g), sc.b);
                float minC = min(min(sc.r, sc.g), sc.b);
                float sat = (maxC - minC) / max(maxC, 1.0e-4);
                float sunset = uSkyPhase.x;
                float night = uSkyPhase.y;
                if (rd.y >= 0.0) {
                    float blueSky = smoothstep(0.04, 0.16, sc.b - sc.r);
                    float brightEnough = smoothstep(mix(0.24, 0.08, night), mix(0.52, 0.22, night), luma);
                    float horizonGuard = mix(1.0, smoothstep(0.04, 0.24, rd.y), sunset * 0.65);
                    return clamp((1.0 - blueSky) * brightEnough * horizonGuard, 0.0, 1.0);
                } else {
                    float greenGround = smoothstep(0.02, 0.10, sc.g - max(sc.r, sc.b));
                    float brightCloud = smoothstep(mix(0.40, 0.14, night), mix(0.68, 0.30, night), luma);
                    float lowSat = mix(smoothstep(0.32, 0.12, sat), 1.0, sunset * 0.75);
                    return clamp(brightCloud * lowSat * (1.0 - greenGround), 0.0, 1.0);
                }
            }

            float cloudSlabLength(vec3 ro, vec3 rd, float tPoint) {
                if (abs(rd.y) < 1.0e-4) {
                    return (ro.y >= uCloudBottomRelY && ro.y <= uCloudTopRelY) ? tPoint : 0.0;
                }
                float t0 = (uCloudBottomRelY - ro.y) / rd.y;
                float t1 = (uCloudTopRelY - ro.y) / rd.y;
                float tEnter = max(0.0, min(t0, t1));
                float tExit = min(tPoint, max(t0, t1));
                return max(0.0, tExit - tEnter);
            }

            float quintic(float x) {
                float t = clamp(x, 0.0, 1.0);
                return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
            }

            float hash31(vec3 p) {
                p = fract(p * vec3(0.1031, 0.1030, 0.0973));
                p += dot(p, p.yxz + 33.33);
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

            /** 3 阶平滑 3D 积云 FBM（柔软自然蓬松，绝不出现生硬块面）。 */
            float cloudFbm3D(vec3 p) {
                float v = 0.0;
                float amp = 0.56;
                float norm = 0.0;
                for (int i = 0; i < 3; i++) {
                    float n = noise3D(p);
                    // 柔化 Billow：既有圆润蓬松云包，又保留光影体积云的绵软边缘
                    float puff = mix(n, 1.0 - abs(n * 2.0 - 1.0), 0.55);
                    v += amp * puff;
                    norm += amp;
                    p = p * 2.08 + vec3(17.1, -11.3, 9.7);
                    amp *= 0.48;
                }
                return v / norm;
            }

            float cloudShadowSample(vec3 p) {
                float n0 = noise3D(p);
                float n1 = noise3D(p * 2.08 + vec3(17.1, -11.3, 9.7));
                return n0 * 0.65 + n1 * 0.35;
            }

            float hgPhase(float cosTheta, float g) {
                float g2 = g * g;
                float denom = max(1.0 + g2 - 2.0 * g * cosTheta, 0.08);
                return (1.0 - g2) / (4.0 * 3.1415926 * pow(denom, 1.5));
            }

            void main() {
                vec3 P0 = vP0R0.xyz;
                float R0 = vP0R0.w;
                vec3 P1 = vP1R1.xyz;
                float R1 = vP1R1.w;
                vec3 N0 = vN0Age0.xyz;
                float age0 = vN0Age0.w;
                vec3 N1 = vN1Age1.xyz;
                float age1 = vN1Age1.w;
                float contrailAmt = vMeta.z;
                float tailCap = vMeta.w;
                if (max(age0,age1)<0.05 || contrailAmt <= 0.005 || tailCap <= 0.001) {
                    discard;
                }

                vec2 screenUv = gl_FragCoord.xy / uResolution;
                vec3 camOrigin = (uInvView * vec4(0.0, 0.0, 0.0, 1.0)).xyz;
                float tScene = effectiveSceneDist(screenUv, camOrigin);

                vec3 rd = normalize(vCamRelPos - camOrigin);
                vec3 ro = camOrigin;

                // ---- 1) 零重叠角平分端面裁剪 ----
                float tEnter = 0.0;
                float tExit = tScene;

                float d0 = dot(ro - P0, N0);
                float v0 = dot(rd, N0);
                if (abs(v0) < 1.0e-6) {
                    if (d0 < 0.0) {
                        discard;
                    }
                } else {
                    float tPlane0 = -d0 / v0;
                    if (v0 > 0.0) {
                        tEnter = max(tEnter, tPlane0);
                    } else {
                        tExit = min(tExit, tPlane0);
                    }
                }

                float d1 = dot(ro - P1, N1);
                float v1 = dot(rd, N1);
                if (abs(v1) < 1.0e-6) {
                    if (d1 > 0.0) {
                        discard;
                    }
                } else {
                    float tPlane1 = -d1 / v1;
                    if (v1 > 0.0) {
                        tExit = min(tExit, tPlane1);
                    } else {
                        tEnter = max(tEnter, tPlane1);
                    }
                }
                if (tExit <= tEnter + 1.0e-3) {
                    discard;
                }

                // ---- 2) 宽松外接圆柱求交（留足 1.50 倍空间让云团自由鼓包，彻底告别直管边界！）----
                vec3 segVec = P1 - P0;
                float segLen = max(length(segVec), 1.0e-4);
                vec3 axis = segVec / segLen;
                float rBound = max(R0, R1) * 1.50;

                vec3 oc = ro - P0;
                vec3 rdPerp = rd - axis * dot(rd, axis);
                vec3 ocPerp = oc - axis * dot(oc, axis);
                float a = dot(rdPerp, rdPerp);
                float b = dot(ocPerp, rdPerp);
                float c = dot(ocPerp, ocPerp) - rBound * rBound;

                if (a > 1.0e-7) {
                    float disc = b * b - a * c;
                    if (disc <= 0.0) {
                        discard;
                    }
                    float sq = sqrt(disc);
                    float tCyl0 = (-b - sq) / a;
                    float tCyl1 = (-b + sq) / a;
                    tEnter = max(tEnter, tCyl0);
                    tExit = min(tExit, tCyl1);
                } else if (c > 0.0) {
                    discard;
                }
                if (tExit <= tEnter + 1.0e-3) {
                    discard;
                }

                // ---- 3) 4~14 步 IGN 抖动 Complementary 风格蓬松 3D 体积云光线步进 ----
                float ign = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
                int STEPS = int(clamp(ceil((tExit-tEnter)*1.25), 4.0, 14.0));
                float dt = (tExit - tEnter) / float(STEPS);

                float cosSun = dot(rd, uSunDir);
                float phaseBoost = 0.90 + 0.30 * clamp(hgPhase(cosSun, 0.45) * 1.8, 0.0, 1.0);
                vec3 windDrift = vec3(uTime * 0.18, uTime * 0.02, uTime * 0.12);
                vec3 seedOffset = vec3(vExtra.x * 1.7, vExtra.x * 0.9, vExtra.x * 2.3);
                float pixelCloudCover = estimateCloudCover(rd, screenUv);

                vec3 accumLight = vec3(0.0);
                float transmittance = 1.0;

                for (int k = 0; k < STEPS; k++) {
                    float t = mix(tEnter, tExit, (float(k) + ign) / float(STEPS));
                    vec3 pCam = ro + rd * t;
                    vec3 rel = pCam - P0;
                    float s = clamp(dot(rel, axis) / segLen, 0.0, 1.0);
                    float localR = mix(R0, R1, s);
                    vec3 radialVec = rel - axis * (s * segLen);
                    float rDist = length(radialVec);
                    float rNorm = rDist / max(localR, 0.05);
                    if (rNorm >= 1.48) {
                        continue;
                    }

                    float age = mix(age0, age1, s);
                    // 真实高空凝结尾迹云三阶段物理：
                    // ① 延迟成核起雾（age 0.05..0.36）：先以极淡半透冰晶薄纱在机尾后方逐渐析出，绝不瞬间变浓成实心白管！
                    float rawGrow = smoothstep(0.05, 0.36, age);
                    float growIn = rawGrow * rawGrow * (1.45 - 0.45 * rawGrow);
                    if (growIn <= 0.001) {
                        continue;
                    }

                    float localIntensity = mix(vExtra.y, vExtra.z, s);
                    vec3 pWorld = pCam + uCamWorldPos;

                    // ★ 三尺度 3D 体积云雕塑：
                    // 1) 宏尺度云团（~7~9 格大鼓包）直接扭曲 rNorm，把直管彻底变成起伏蓬松的 3D 积云团！
                    vec3 macroCoord = pWorld * vec3(0.11, 0.14, 0.11) - windDrift * 0.55 + seedOffset;
                    float macroPuff = cloudFbm3D(macroCoord);
                    // 2) 中尺度翻涌云涡（~2.8 格）+ 3) 细尺度绵软雾丝（~1.1 格）
                    vec3 detailCoord = pWorld * vec3(0.24, 0.30, 0.24) + vec3(macroPuff * 1.35) - windDrift + seedOffset * 1.3;
                    float midCloud = tEnter<12.0 ? cloudShadowSample(detailCoord) : cloudFbm3D(detailCoord);
                    float fineMist = noise3D(pWorld * 0.58 - windDrift * 1.3 + seedOffset * 0.7);

                    // 域扭曲半径：鼓包处向外膨胀 +48%，凹谷处向内雕琢 -42%，彻底消灭“一根香肠”感！
                    float puffWarp = (macroPuff - 0.46) * 0.82 + (midCloud - 0.50) * 0.36;
                    float rWarped = rNorm - puffWarp;
                    if (rWarped >= 1.0) {
                        continue;
                    }

                    // 绵软如真实云雾的二次方柔边衰减（贴脸看是蓬松薄雾，不是硬壳管子！）
                    float softProfile = smoothstep(1.0, 0.0, rWarped);
                    softProfile = softProfile * softProfile * (1.35 - 0.35 * softProfile);

                    float rem = clamp(1.0 - age, 0.0, 1.0);
                    float tailFade = quintic(rem) * quintic(tailCap);
                    float cloudMatter = macroPuff * 0.45 + midCloud * 0.40 + fineMist * 0.15;
                    float erodeLow = 0.22 + 0.42 * pow(age, 1.05);
                    float carved = smoothstep(erodeLow, 0.92, cloudMatter + 0.26 * softProfile * rem);

                    float density = softProfile * carved * growIn * tailFade * contrailAmt * localIntensity * uIntensityScale;
                    if (density < 0.003) {
                        continue;
                    }

                    // 与玩家 / 机身 / 山体的柔和深度羽化 + 光影体积云层遮挡透射（穿入云海时平滑隐没！）
                    float depthSoft = smoothstep(0.0, 0.35 + localR * 0.35, tScene - t);
                    float cloudVis = (pixelCloudCover > 0.005)
                            ? exp(-cloudSlabLength(ro, rd, t) * 0.125 * pixelCloudCover)
                            : 1.0;
                    // 真实高空冰晶卷云光学密度：轻盈透光、柔和蓬松，彻底告别牙膏/实心棉条感！
                    float sigma = density * 0.48 * depthSoft * cloudVis;

                    // ---- 真 3D 太阳方向自阴影 + 柔和顶部天空散射 ----
                    float shadowStep = max(1.1, localR * 0.65);
                    vec3 pSunCam = pCam + uSunDir * shadowStep;
                    vec3 sunRel = pSunCam - P0;
                    float sunS = clamp(dot(sunRel, axis) / segLen, 0.0, 1.0);
                    float sunRNorm = length(sunRel - axis * (sunS * segLen)) / max(mix(R0, R1, sunS), 0.05);
                    float sunMacro = tEnter<12.0 ? macroPuff :
                            cloudShadowSample(macroCoord + uSunDir * (shadowStep * 0.12));
                    float sunBase = smoothstep(1.15, 0.05, sunRNorm - (sunMacro - 0.46) * 0.65);
                    float shadowOcc = sunBase * smoothstep(erodeLow, 0.90, sunMacro + 0.22 * rem) * contrailAmt;

                    float sunTrans = exp(-shadowOcc * 1.25);
                    float upLift = clamp(0.5 + 0.5 * (radialVec.y / max(localR, 0.1)), 0.0, 1.0);
                    // 云团外缘薄雾轻微透光（Powder / Silver-Lining 绵软质感）
                    float edgeAiry = 0.18 * (1.0 - softProfile);
                    float lightAmt = clamp(sunTrans * 0.58 + upLift * 0.36 + edgeAiry, 0.0, 1.0);

                    vec3 litCol = mix(uShadowColor, uSunColor * phaseBoost, lightAmt);
                    litCol = min(litCol, vec3(1.02));

                    float stepAlpha = 1.0 - exp(-sigma * dt);
                    accumLight += transmittance * stepAlpha * litCol;
                    transmittance *= (1.0 - stepAlpha);
                    if (transmittance < 0.02) {
                        break;
                    }
                }

                float finalAlpha = 1.0 - transmittance;
                if (finalAlpha < 0.002) {
                    discard;
                }
                // 高空冰晶卷云天然带空气通透感（最高 ~0.78 柔透上限，让天光霞色自然渗透云絮）
                fragColor = vec4(accumLight * min(1.0,0.78/finalAlpha), min(finalAlpha,0.78));
            }
            """;

    private final ContrailTarget cloudTarget = new ContrailTarget();
    private boolean nearCloud;
    private float proximity;
    private int ribbonProgram = -1;
    private int ribbonVao = -1;
    private int ribbonVbo = -1;
    private int rUniformViewProj = -1;
    private int rUniformSceneDepth = -1;
    private int rUniformFullDepth = -1;
    private int rUniformSceneColor = -1;
    private int rUniformVoxelTex = -1;
    private int rUniformHasVoxelGrid = -1;
    private int rUniformCamMinusVoxelMin = -1;
    private int rUniformVoxelSize = -1;
    private int rUniformTexelBase = -1;
    private int rUniformInvProj = -1;
    private int rUniformInvView = -1;
    private int rUniformResolution = -1;
    private int rUniformReverseZ = -1;
    private int rUniformTime = -1;
    private int rUniformIntensityScale = -1;
    private int rUniformCloudBottomRelY = -1;
    private int rUniformCloudTopRelY = -1;
    private int rUniformSkyPhase = -1;
    private int rUniformHasSceneColor = -1;
    private int rUniformVaporColor = -1;
    private int rUniformCoreTint = -1;

    private int volProgram = -1;
    private int volVao = -1;
    private int volVbo = -1;
    private int vUniformViewProj = -1;
    private int vUniformSceneDepth = -1;
    private int vUniformFullDepth = -1;
    private int vUniformSceneColor = -1;
    private int vUniformVoxelTex = -1;
    private int vUniformHasVoxelGrid = -1;
    private int vUniformCamMinusVoxelMin = -1;
    private int vUniformVoxelSize = -1;
    private int vUniformTexelBase = -1;
    private int vUniformInvProj = -1;
    private int vUniformInvView = -1;
    private int vUniformResolution = -1;
    private int vUniformReverseZ = -1;
    private int vUniformTime = -1;
    private int vUniformIntensityScale = -1;
    private int vUniformCloudBottomRelY = -1;
    private int vUniformCloudTopRelY = -1;
    private int vUniformSkyPhase = -1;
    private int vUniformHasSceneColor = -1;
    private int vUniformCamWorldPos = -1;
    private int vUniformSunDir = -1;
    private int vUniformSunColor = -1;
    private int vUniformShadowColor = -1;

    private FloatBuffer ribbonBuffer = BufferUtils.createFloatBuffer(INITIAL_RIBBON_VERTICES * RIBBON_FLOATS);
    private FloatBuffer volBuffer = BufferUtils.createFloatBuffer(INITIAL_VOL_VERTICES * VOL_FLOATS);
    private final List<IrisWingtipTrailCollector.TrailSample> scratchSamples = new ArrayList<>(1024);
    private final List<VolNode> scratchVolNodes = new ArrayList<>(256);
    private final Matrix4f matrixScratch = new Matrix4f();
    private final FloatBuffer matrixBuffer = BufferUtils.createFloatBuffer(16);

    private boolean initialized;
    private boolean failed;
    private boolean loggedFirstRibbon;
    private boolean loggedFirstVol;

    private static final float[] COS_HEX = new float[PRISM_SIDES];
    private static final float[] SIN_HEX = new float[PRISM_SIDES];

    static {
        for (int i = 0; i < PRISM_SIDES; i++) {
            double ang = (Math.PI * 2.0D * i) / PRISM_SIDES;
            COS_HEX[i] = (float) Math.cos(ang);
            SIN_HEX[i] = (float) Math.sin(ang);
        }
    }

    private boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            int rVs = GlShaders.compile(GL20.GL_VERTEX_SHADER, "mcoo_wingtip_trail.vsh", RIBBON_VS);
            int rFs = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "mcoo_wingtip_trail.fsh", RIBBON_FS);
            ribbonProgram = GlShaders.link("mcoo_wingtip_trail", rVs, rFs);
            rUniformViewProj = GlStateManager._glGetUniformLocation(ribbonProgram, "uViewProj");
            rUniformSceneDepth = GlStateManager._glGetUniformLocation(ribbonProgram, "uSceneDepth");
            rUniformFullDepth = GlStateManager._glGetUniformLocation(ribbonProgram, "uFullDepth");
            rUniformSceneColor = GlStateManager._glGetUniformLocation(ribbonProgram, "uSceneColor");
            rUniformVoxelTex = GlStateManager._glGetUniformLocation(ribbonProgram, "uVoxelTex");
            rUniformHasVoxelGrid = GlStateManager._glGetUniformLocation(ribbonProgram, "uHasVoxelGrid");
            rUniformCamMinusVoxelMin = GlStateManager._glGetUniformLocation(ribbonProgram, "uCamMinusVoxelMin");
            rUniformVoxelSize = GlStateManager._glGetUniformLocation(ribbonProgram, "uVoxelSize");
            rUniformTexelBase = GlStateManager._glGetUniformLocation(ribbonProgram, "uTexelBase");
            rUniformInvProj = GlStateManager._glGetUniformLocation(ribbonProgram, "uInvProj");
            rUniformInvView = GlStateManager._glGetUniformLocation(ribbonProgram, "uInvView");
            rUniformResolution = GlStateManager._glGetUniformLocation(ribbonProgram, "uResolution");
            rUniformReverseZ = GlStateManager._glGetUniformLocation(ribbonProgram, "uReverseZ");
            rUniformTime = GlStateManager._glGetUniformLocation(ribbonProgram, "uTime");
            rUniformIntensityScale = GlStateManager._glGetUniformLocation(ribbonProgram, "uIntensityScale");
            rUniformCloudBottomRelY = GlStateManager._glGetUniformLocation(ribbonProgram, "uCloudBottomRelY");
            rUniformCloudTopRelY = GlStateManager._glGetUniformLocation(ribbonProgram, "uCloudTopRelY");
            rUniformSkyPhase = GlStateManager._glGetUniformLocation(ribbonProgram, "uSkyPhase");
            rUniformHasSceneColor = GlStateManager._glGetUniformLocation(ribbonProgram, "uHasSceneColor");
            rUniformVaporColor = GlStateManager._glGetUniformLocation(ribbonProgram, "uVaporColor");
            rUniformCoreTint = GlStateManager._glGetUniformLocation(ribbonProgram, "uCoreTint");

            ribbonVao = GlStateManager._glGenVertexArrays();
            ribbonVbo = GlStateManager._glGenBuffers();
            int rStride = RIBBON_FLOATS * Float.BYTES;
            GlStateManager._glBindVertexArray(ribbonVao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, ribbonVbo);
            GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false, rStride, 0L);
            GlStateManager._enableVertexAttribArray(0);
            GlStateManager._vertexAttribPointer(1, 4, GL11.GL_FLOAT, false, rStride, 3L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(1);
            GlStateManager._vertexAttribPointer(2, 4, GL11.GL_FLOAT, false, rStride, 7L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(2);
            GlStateManager._vertexAttribPointer(3, 1, GL11.GL_FLOAT, false, rStride, 11L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(3);

            int vVs = GlShaders.compile(GL20.GL_VERTEX_SHADER, "mcoo_volumetric_contrail.vsh", VOL_VS);
            int vFs = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "mcoo_volumetric_contrail.fsh", VOL_FS);
            volProgram = GlShaders.link("mcoo_volumetric_contrail", vVs, vFs);
            vUniformViewProj = GlStateManager._glGetUniformLocation(volProgram, "uViewProj");
            vUniformSceneDepth = GlStateManager._glGetUniformLocation(volProgram, "uSceneDepth");
            vUniformFullDepth = GlStateManager._glGetUniformLocation(volProgram, "uFullDepth");
            vUniformSceneColor = GlStateManager._glGetUniformLocation(volProgram, "uSceneColor");
            vUniformVoxelTex = GlStateManager._glGetUniformLocation(volProgram, "uVoxelTex");
            vUniformHasVoxelGrid = GlStateManager._glGetUniformLocation(volProgram, "uHasVoxelGrid");
            vUniformCamMinusVoxelMin = GlStateManager._glGetUniformLocation(volProgram, "uCamMinusVoxelMin");
            vUniformVoxelSize = GlStateManager._glGetUniformLocation(volProgram, "uVoxelSize");
            vUniformTexelBase = GlStateManager._glGetUniformLocation(volProgram, "uTexelBase");
            vUniformInvProj = GlStateManager._glGetUniformLocation(volProgram, "uInvProj");
            vUniformInvView = GlStateManager._glGetUniformLocation(volProgram, "uInvView");
            vUniformResolution = GlStateManager._glGetUniformLocation(volProgram, "uResolution");
            vUniformReverseZ = GlStateManager._glGetUniformLocation(volProgram, "uReverseZ");
            vUniformTime = GlStateManager._glGetUniformLocation(volProgram, "uTime");
            vUniformIntensityScale = GlStateManager._glGetUniformLocation(volProgram, "uIntensityScale");
            vUniformCloudBottomRelY = GlStateManager._glGetUniformLocation(volProgram, "uCloudBottomRelY");
            vUniformCloudTopRelY = GlStateManager._glGetUniformLocation(volProgram, "uCloudTopRelY");
            vUniformSkyPhase = GlStateManager._glGetUniformLocation(volProgram, "uSkyPhase");
            vUniformHasSceneColor = GlStateManager._glGetUniformLocation(volProgram, "uHasSceneColor");
            vUniformCamWorldPos = GlStateManager._glGetUniformLocation(volProgram, "uCamWorldPos");
            vUniformSunDir = GlStateManager._glGetUniformLocation(volProgram, "uSunDir");
            vUniformSunColor = GlStateManager._glGetUniformLocation(volProgram, "uSunColor");
            vUniformShadowColor = GlStateManager._glGetUniformLocation(volProgram, "uShadowColor");

            volVao = GlStateManager._glGenVertexArrays();
            volVbo = GlStateManager._glGenBuffers();
            int vStride = VOL_FLOATS * Float.BYTES;
            GlStateManager._glBindVertexArray(volVao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, volVbo);
            GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false, vStride, 0L);
            GlStateManager._enableVertexAttribArray(0);
            GlStateManager._vertexAttribPointer(1, 4, GL11.GL_FLOAT, false, vStride, 3L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(1);
            GlStateManager._vertexAttribPointer(2, 4, GL11.GL_FLOAT, false, vStride, 7L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(2);
            GlStateManager._vertexAttribPointer(3, 4, GL11.GL_FLOAT, false, vStride, 11L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(3);
            GlStateManager._vertexAttribPointer(4, 4, GL11.GL_FLOAT, false, vStride, 15L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(4);
            GlStateManager._vertexAttribPointer(5, 4, GL11.GL_FLOAT, false, vStride, 19L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(5);
            GlStateManager._vertexAttribPointer(6, 3, GL11.GL_FLOAT, false, vStride, 23L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(6);

            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);

            if (ribbonProgram <= 0 || volProgram <= 0 || ribbonVao <= 0 || volVao <= 0) {
                throw new IllegalStateException("翼尖扰流 / 体积尾迹云 GPU 资源创建失败");
            }
            initialized = true;
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("[mcoo_light_iris_addon] 翼尖扰流 / 体积尾迹云渲染器初始化失败", throwable);
            destroy();
            failed = true;
            return false;
        }
    }

    public void render(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets, GpuVoxelGrid voxelGrid) {
        if (!IrisAddonConfig.flymeEnabled() || !IrisAddonConfig.flymeTrailEnabled()) {
            IrisWingtipTrailCollector.clear();
            return;
        }
        double nowSec = IrisWingtipTrailCollector.nowSeconds();
        IrisWingtipTrailCollector.prune(nowSec);
        if (IrisWingtipTrailCollector.isEmpty()) {
            return;
        }
        if (pipeline == null || renderTargets == null || !ensureInitialized()) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.gameRenderer == null || minecraft.level == null) {
            return;
        }
        RenderTarget mainTarget = minecraft.gameRenderer.mainRenderTarget();
        Camera camera = minecraft.gameRenderer.mainCamera();
        if (mainTarget == null || camera == null || mainTarget.width <= 0 || mainTarget.height <= 0) {
            return;
        }
        RenderTargets irisTargets = IrisPipelineAccess.renderTargets(pipeline);
        if (irisTargets == null) {
            return;
        }
        GpuTexture depthTex = irisTargets.getDepthTextureNoTranslucents();
        if (depthTex == null || depthTex.isClosed()) {
            depthTex = irisTargets.getDepthTexture();
        }
        if (!(depthTex instanceof GlTexture glDepth) || glDepth.glId() <= 0) {
            return;
        }
        int depthId = glDepth.glId();
        GpuTexture fullDepthTex = irisTargets.getDepthTexture();
        int fullDepthId = (fullDepthTex instanceof GlTexture glFull && !fullDepthTex.isClosed() && glFull.glId() > 0)
                ? glFull.glId() : depthId;
        GlFramebuffer screenTarget = renderTargets.screenFramebuffer();
        if (screenTarget == null) {
            return;
        }

        Vec3 eye = camera.position();
        int ribbonVerts = buildRibbonMesh(eye, nowSec);
        proximity=0;
        int volVerts = buildVolumetricContrailMesh(eye, nowSec);
        nearCloud=proximity>(nearCloud ? .08f : .12f);
        if (ribbonVerts < 3 && volVerts < 3) {
            return;
        }

        int width = mainTarget.width;
        int height = mainTarget.height;
        Matrix4fc projection = IrisPipelineAccess.projection();
        boolean reverseZ = IrisPipelineAccess.reverseZ(pipeline);
        if (projection == null) {
            float fov = camera.getFov();
            if (!Float.isFinite(fov) || fov <= 1.0F) {
                fov = 70.0F;
            }
            projection = new Matrix4f().perspective((float) Math.toRadians(fov),
                    (float) width / (float) height, 0.05F, 1024.0F, false);
            reverseZ = false;
        }
        Matrix4f invProj;
        try {
            invProj = new Matrix4f(projection).invert();
        } catch (Throwable throwable) {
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
        matrixScratch.set(projection).mul(viewMatrix);

        Vector3f vaporColor = new Vector3f();
        Vector3f sunColor = new Vector3f();
        Vector3f shadowColor = new Vector3f();
        Vector3f sunDir = new Vector3f();
        float[] skyPhase = new float[2]; // [0]=sunset, [1]=night
        computeAtmosphericLighting(minecraft.level, vaporColor, sunColor, shadowColor, sunDir, skyPhase);

        float cloudY = IrisPipelineAccess.shaderCloudHeight();
        float cloudBottomRelY = (float) (cloudY - 4.0D - eye.y);
        float cloudTopRelY = (float) (cloudY + 28.0D - eye.y);

        boolean voxelReady = voxelGrid != null && voxelGrid.isReady();
        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            IrisPipelineAccess.forceBindFramebuffer(screenTarget);
            GlStateManager._viewport(0, 0, width, height);
            GlStateManager._disableScissorTest();

            // 拷贝当前光影已画好的最终画面（含光影体积云）到 unit 4，用于云层遮挡判别
            boolean sceneColorReady = renderTargets.ensureSceneColorCopy(width, height)
                    && renderTargets.copySceneColor(width, height);

            // depthtex1 -> unit 0
            bindDepthUnit(GL13.GL_TEXTURE0, depthId);
            // depthtex0 (contains players / translucent aircraft parts!) -> unit 6
            bindDepthUnit(GL13.GL_TEXTURE6, fullDepthId);
            // 3D voxel grid -> unit 5 (distinguishes glass/water vs players in air)
            if (voxelReady) {
                GlStateManager._activeTexture(GL13.GL_TEXTURE5);
                GL11.glBindTexture(GL12.GL_TEXTURE_3D, voxelGrid.textureId());
            }
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);

            GlStateManager._colorMask(0, 0x7);
            GlStateManager._disableDepthTest();
            GlStateManager._depthMask(false);
            GlStateManager._enableBlend(0);

            // ---- Pass 1: 丝滑翼尖扰流丝带 ----
            if (ribbonVerts >= 3) {
                GlStateManager._disableCull();
                GlStateManager._blendFuncSeparate(
                        GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA,
                        GL11.GL_ZERO, GL11.GL_ONE);
                GlStateManager._glUseProgram(ribbonProgram);
                uploadMat4(rUniformViewProj, matrixScratch);
                uploadMat4(rUniformInvProj, invProj);
                uploadMat4(rUniformInvView, invView);
                GL20.glUniform1i(rUniformSceneDepth, 0);
                GL20.glUniform1i(rUniformFullDepth, 6);
                GL20.glUniform1i(rUniformSceneColor, 4);
                GL20.glUniform1i(rUniformHasSceneColor, sceneColorReady ? 1 : 0);
                GL20.glUniform1f(rUniformCloudBottomRelY, cloudBottomRelY);
                GL20.glUniform1f(rUniformCloudTopRelY, cloudTopRelY);
                GL20.glUniform2f(rUniformSkyPhase, skyPhase[0], skyPhase[1]);
                uploadVoxelUniforms(rUniformVoxelTex, rUniformHasVoxelGrid,
                        rUniformCamMinusVoxelMin, rUniformVoxelSize, rUniformTexelBase,
                        voxelReady, voxelGrid, eye);
                GL20.glUniform2f(rUniformResolution, (float) width, (float) height);
                GL20.glUniform1i(rUniformReverseZ, reverseZ ? 1 : 0);
                GL20.glUniform1f(rUniformTime, (float) (nowSec % 3600.0D));
                GL20.glUniform1f(rUniformIntensityScale, IrisAddonConfig.flymeTrailIntensity());
                GL20.glUniform3f(rUniformVaporColor, vaporColor.x, vaporColor.y, vaporColor.z);
                GL20.glUniform3f(rUniformCoreTint, sunColor.x, sunColor.y, sunColor.z);

                GlStateManager._glBindVertexArray(ribbonVao);
                GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, ribbonVbo);
                GL15.glBufferData(GL15.GL_ARRAY_BUFFER, ribbonBuffer, GL15.GL_STREAM_DRAW);
                GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, ribbonVerts);

                if (!loggedFirstRibbon) {
                    loggedFirstRibbon = true;
                    LOGGER.info("[mcoo_light_iris_addon] 翼尖扰流丝带 Pass 已激活：ribbons={} verts={} cloudY={} playerOcc={} cloudOcc={}",
                            IrisWingtipTrailCollector.ribbons().size(), ribbonVerts,
                            cloudY, voxelReady, sceneColorReady);
                }
            }

            // ---- Pass 2: 真 3D 光线步进蓬松体积尾迹云 ----
            if (volVerts >= 3) {
                int halfW=(width+1)/2, halfH=(height+1)/2;
                boolean reduced=nearCloud && cloudTarget.begin(halfW,halfH);
                GlStateManager._enableCull();
                GL11.glCullFace(GL11.GL_FRONT);
                GlStateManager._blendFuncSeparate(
                        GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA,
                        GL11.GL_ZERO, GL11.GL_ONE);

                if (reduced) GlStateManager._blendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA,
                        GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
                GlStateManager._glUseProgram(volProgram);
                uploadMat4(vUniformViewProj, matrixScratch);
                uploadMat4(vUniformInvProj, invProj);
                uploadMat4(vUniformInvView, invView);
                GL20.glUniform1i(vUniformSceneDepth, 0);
                GL20.glUniform1i(vUniformFullDepth, 6);
                GL20.glUniform1i(vUniformSceneColor, 4);
                GL20.glUniform1i(vUniformHasSceneColor, sceneColorReady ? 1 : 0);
                GL20.glUniform1f(vUniformCloudBottomRelY, cloudBottomRelY);
                GL20.glUniform1f(vUniformCloudTopRelY, cloudTopRelY);
                GL20.glUniform2f(vUniformSkyPhase, skyPhase[0], skyPhase[1]);
                uploadVoxelUniforms(vUniformVoxelTex, vUniformHasVoxelGrid,
                        vUniformCamMinusVoxelMin, vUniformVoxelSize, vUniformTexelBase,
                        voxelReady, voxelGrid, eye);
                GL20.glUniform2f(vUniformResolution, reduced?halfW:width, reduced?halfH:height);
                GL20.glUniform1i(vUniformReverseZ, reverseZ ? 1 : 0);
                GL20.glUniform1f(vUniformTime, (float) (nowSec % 3600.0D));
                GL20.glUniform1f(vUniformIntensityScale, IrisAddonConfig.flymeTrailIntensity());
                GL20.glUniform3f(vUniformCamWorldPos,
                        (float) (eye.x - Math.floor(eye.x / 4096.0D) * 4096.0D),
                        (float) (eye.y - Math.floor(eye.y / 4096.0D) * 4096.0D),
                        (float) (eye.z - Math.floor(eye.z / 4096.0D) * 4096.0D));
                GL20.glUniform3f(vUniformSunDir, sunDir.x, sunDir.y, sunDir.z);
                GL20.glUniform3f(vUniformSunColor, sunColor.x, sunColor.y, sunColor.z);
                GL20.glUniform3f(vUniformShadowColor, shadowColor.x, shadowColor.y, shadowColor.z);

                GlStateManager._glBindVertexArray(volVao);
                GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, volVbo);
                GL15.glBufferData(GL15.GL_ARRAY_BUFFER, volBuffer, GL15.GL_STREAM_DRAW);
                GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, volVerts);
                if (reduced) cloudTarget.composite(screenTarget,width,height,reverseZ);

                if (!loggedFirstVol) {
                    loggedFirstVol = true;
                    LOGGER.info("[mcoo_light_iris_addon] 真 3D 蓬松体积尾迹云 Pass 已激活：verts={} cloudY={} "
                                    + "playerOcc={} contrail={} width={} length={}",
                            volVerts, IrisPipelineAccess.shaderCloudHeight(), voxelReady,
                            IrisAddonConfig.flymeContrailAmount(),
                            IrisAddonConfig.flymeTrailWidth(),
                            IrisAddonConfig.flymeTrailLength());
                }
            }
        } catch (Throwable throwable) {
            LOGGER.error("[mcoo_light_iris_addon] 翼尖扰流 / 体积尾迹云绘制失败（已捕获）", throwable);
        } finally {
            GlStateManager._viewport(0,0,width,height);
            GL11.glCullFace(GL11.GL_BACK);
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            GlStateManager._glUseProgram(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE6);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE5);
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE4);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._colorMask(0, 0xF);
            GlStateManager._depthMask(true);
            GlStateManager._enableDepthTest();
            GlStateManager._disableBlend(0);
            GlStateManager._enableCull();
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
        }
    }

    private static void bindDepthUnit(int unit, int texId) {
        GlStateManager._activeTexture(unit);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(texId);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL30.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);
    }

    private static void uploadVoxelUniforms(int uTex, int uHas, int uCamMinusMin, int uSize, int uBase,
                                            boolean ready, GpuVoxelGrid grid, Vec3 eye) {
        GL20.glUniform1i(uTex, 5);
        GL20.glUniform1i(uHas, ready ? 1 : 0);
        if (ready) {
            GL20.glUniform3f(uCamMinusMin,
                    (float) (eye.x - grid.minBlockX()),
                    (float) (eye.y - grid.minBlockY()),
                    (float) (eye.z - grid.minBlockZ()));
            GL20.glUniform3i(uSize,
                    grid.maxBlockX() - grid.minBlockX() + 1,
                    grid.maxBlockY() - grid.minBlockY() + 1,
                    grid.maxBlockZ() - grid.minBlockZ() + 1);
            GL20.glUniform3i(uBase,
                    grid.texelBaseX(), grid.texelBaseY(), grid.texelBaseZ());
        }
    }

    private void uploadMat4(int location, Matrix4f mat) {
        if (location < 0) {
            return;
        }
        matrixBuffer.clear();
        mat.get(matrixBuffer);
        GL20.glUniformMatrix4fv(location, false, matrixBuffer);
    }

    // =========================================================================
    // Geometry Builders
    // =========================================================================

    private static void deformedCamRelPos(IrisWingtipTrailCollector.TrailSample s, float seed,
                                          Vec3 eye, double nowSec, Vector3f out) {
        float ageSec = (float) Math.max(0.0D, nowSec - s.birthTimeSec);
        float ageNorm = Math.min(1.0F, ageSec / Math.max(0.05F, s.lifetimeSec));
        double downwash = -0.26D * ageSec / (1.0D + 0.14D * ageSec);
        float crowScale = 0.08F + Math.min(s.contrailFactor, 1.5F) * 0.78F;
        float crowAmp = crowScale * (float) Math.pow(ageNorm, 1.25D);
        double crowX = Math.sin(s.arcLength * 0.060D + seed) * crowAmp;
        double crowY = Math.cos(s.arcLength * 0.048D + seed * 1.7D) * crowAmp * 0.65D;
        double crowZ = Math.sin(s.arcLength * 0.055D + seed * 2.3D) * crowAmp;
        out.set(
                (float) (s.x + crowX - eye.x),
                (float) (s.y + downwash + crowY - eye.y),
                (float) (s.z + crowZ - eye.z));
    }

    private int buildRibbonMesh(Vec3 eye, double nowSec) {
        ribbonBuffer.clear();
        int vertices = 0;
        float widthScale = IrisAddonConfig.flymeTrailWidth();

        Vector3f tangent = new Vector3f();
        Vector3f viewDir = new Vector3f();
        Vector3f sidePrev = new Vector3f();
        Vector3f sideCurr = new Vector3f();
        Vector3f pPrev = new Vector3f();
        Vector3f pCurr = new Vector3f();
        Vector3f tA = new Vector3f();
        Vector3f tB = new Vector3f();

        for (IrisWingtipTrailCollector.TrailRibbon ribbon : IrisWingtipTrailCollector.ribbons()) {
            if (ribbon.samples.size() < 2 || ribbon.samples.getFirst().contrailFactor > .008f) {
                continue;
            }
            scratchSamples.clear();
            scratchSamples.addAll(ribbon.samples);
            int n = scratchSamples.size();

            int segStart = 0;
            while (segStart < n) {
                int segId = scratchSamples.get(segStart).segmentId;
                int segEnd = segStart + 1;
                while (segEnd < n && scratchSamples.get(segEnd).segmentId == segId) {
                    segEnd++;
                }
                int segLen = segEnd - segStart;
                if (segLen >= 2) {
                    float headArc = scratchSamples.get(segEnd - 1).arcLength;
                    for (int i = segStart; i < segEnd - 1; i++) {
                        IrisWingtipTrailCollector.TrailSample s0 = scratchSamples.get(i);
                        IrisWingtipTrailCollector.TrailSample s1 = scratchSamples.get(i + 1);
                        float age0 = Math.min(1.0F, (float) Math.max(0.0D, nowSec - s0.birthTimeSec) / Math.max(0.05F, s0.lifetimeSec));
                        float age1 = Math.min(1.0F, (float) Math.max(0.0D, nowSec - s1.birthTimeSec) / Math.max(0.05F, s1.lifetimeSec));
                        if (age0 >= 1.0F && age1 >= 1.0F) {
                            continue;
                        }
                        if (s0.contrailFactor > 0.01F && s1.contrailFactor > 0.01F && age0 > 0.17F && age1 > 0.17F) {
                            continue;
                        }

                        deformedCamRelPos(s0, ribbon.seed, eye, nowSec, pPrev);
                        deformedCamRelPos(s1, ribbon.seed, eye, nowSec, pCurr);

                        computeTangent(scratchSamples, i, ribbon.seed, eye, nowSec, tA, tB, tangent);
                        computeSide(pPrev, tangent, viewDir, sidePrev);
                        computeTangent(scratchSamples, i + 1, ribbon.seed, eye, nowSec, tA, tB, tangent);
                        computeSide(pCurr, tangent, viewDir, sideCurr);
                        if (sidePrev.dot(sideCurr) < 0.0F) {
                            sideCurr.negate();
                        }

                        float rawHalfW0 = computeVortexHalfWidth(s0, age0, widthScale);
                        float rawHalfW1 = computeVortexHalfWidth(s1, age1, widthScale);
                        float minHalfW0 = Math.max(0.05F, pPrev.length() * 0.0026F);
                        float minHalfW1 = Math.max(0.05F, pCurr.length() * 0.0026F);
                        float halfW0 = Math.max(rawHalfW0, minHalfW0);
                        float halfW1 = Math.max(rawHalfW1, minHalfW1);
                        float cov0 = s0.intensity * Math.min(1.0F, (rawHalfW0 / halfW0) * 1.15F);
                        float cov1 = s1.intensity * Math.min(1.0F, (rawHalfW1 / halfW1) * 1.15F);
                        float distTip0 = Math.max(0.0F, headArc - s0.arcLength);
                        float distTip1 = Math.max(0.0F, headArc - s1.arcLength);
                        float tailCap0 = Math.min(1.0F, (float) (i - segStart) / Math.max(1.0F, (segLen - 1) * 0.16F));
                        float tailCap1 = Math.min(1.0F, (float) (i + 1 - segStart) / Math.max(1.0F, (segLen - 1) * 0.16F));

                        ensureRibbonCapacity(vertices + 6);
                        putRibbonVertex(pPrev.x - sidePrev.x * halfW0, pPrev.y - sidePrev.y * halfW0, pPrev.z - sidePrev.z * halfW0,
                                s0.arcLength, -1.0F, age0, cov0, distTip0, ribbon.seed, halfW0, s0.contrailFactor, tailCap0);
                        putRibbonVertex(pPrev.x + sidePrev.x * halfW0, pPrev.y + sidePrev.y * halfW0, pPrev.z + sidePrev.z * halfW0,
                                s0.arcLength, +1.0F, age0, cov0, distTip0, ribbon.seed, halfW0, s0.contrailFactor, tailCap0);
                        putRibbonVertex(pCurr.x + sideCurr.x * halfW1, pCurr.y + sideCurr.y * halfW1, pCurr.z + sideCurr.z * halfW1,
                                s1.arcLength, +1.0F, age1, cov1, distTip1, ribbon.seed, halfW1, s1.contrailFactor, tailCap1);

                        putRibbonVertex(pPrev.x - sidePrev.x * halfW0, pPrev.y - sidePrev.y * halfW0, pPrev.z - sidePrev.z * halfW0,
                                s0.arcLength, -1.0F, age0, cov0, distTip0, ribbon.seed, halfW0, s0.contrailFactor, tailCap0);
                        putRibbonVertex(pCurr.x + sideCurr.x * halfW1, pCurr.y + sideCurr.y * halfW1, pCurr.z + sideCurr.z * halfW1,
                                s1.arcLength, +1.0F, age1, cov1, distTip1, ribbon.seed, halfW1, s1.contrailFactor, tailCap1);
                        putRibbonVertex(pCurr.x - sideCurr.x * halfW1, pCurr.y - sideCurr.y * halfW1, pCurr.z - sideCurr.z * halfW1,
                                s1.arcLength, -1.0F, age1, cov1, distTip1, ribbon.seed, halfW1, s1.contrailFactor, tailCap1);
                        vertices += 6;
                    }
                }
                segStart = segEnd;
            }
        }
        ribbonBuffer.flip();
        return vertices;
    }

    private int buildVolumetricContrailMesh(Vec3 eye, double nowSec) {
        volBuffer.clear();
        int vertices = 0;
        float widthScale = IrisAddonConfig.flymeTrailWidth();

        Vector3f posScratch = new Vector3f();
        Vector3f u0 = new Vector3f();
        Vector3f v0 = new Vector3f();
        Vector3f u1 = new Vector3f();
        Vector3f v1 = new Vector3f();
        Vector3f[] ring0 = new Vector3f[PRISM_SIDES];
        Vector3f[] ring1 = new Vector3f[PRISM_SIDES];
        for (int s = 0; s < PRISM_SIDES; s++) {
            ring0[s] = new Vector3f();
            ring1[s] = new Vector3f();
        }

        for (IrisWingtipTrailCollector.TrailRibbon ribbon : IrisWingtipTrailCollector.ribbons()) {
            if (ribbon.samples.size() < 2 || ribbon.samples.getFirst().contrailFactor <= .008f) {
                continue;
            }
            scratchSamples.clear();
            scratchSamples.addAll(ribbon.samples);
            int n = scratchSamples.size();

            int segStart = 0;
            while (segStart < n) {
                int segId = scratchSamples.get(segStart).segmentId;
                int segEnd = segStart + 1;
                while (segEnd < n && scratchSamples.get(segEnd).segmentId == segId) {
                    segEnd++;
                }
                scratchVolNodes.clear();
                float lastAcceptedArc = -1.0E9F;
                int segLen = segEnd - segStart;
                for (int i = segStart; i < segEnd; i++) {
                    IrisWingtipTrailCollector.TrailSample s = scratchSamples.get(i);
                    boolean isLast = (i == segEnd - 1);
                    if (s.contrailFactor <= 0.008F) {
                        if (scratchVolNodes.size() >= 2) {
                            vertices = emitVolumetricChain(scratchVolNodes, ribbon.seed, vertices,
                                    u0, v0, u1, v1, ring0, ring1);
                        }
                        scratchVolNodes.clear();
                        lastAcceptedArc = -1.0E9F;
                        continue;
                    }
                    float age = Math.min(1.0F, (float) Math.max(0.0D, nowSec - s.birthTimeSec) / Math.max(0.05F, s.lifetimeSec));
                    if (age >= 1.0F && !isLast) {
                        continue;
                    }
                    float minSpacing = age < 0.14F ? 1.8F : VOL_MERGE_SPACING;
                    if (!scratchVolNodes.isEmpty() && !isLast && (s.arcLength - lastAcceptedArc) < minSpacing) {
                        continue;
                    }
                    deformedCamRelPos(s, ribbon.seed, eye, nowSec, posScratch);
                    float radius = computeContrailVolumeRadius(s, age, widthScale);
                    proximity=Math.max(proximity,radius/Math.max(1f,posScratch.length()));
                    float tailCap = Math.min(1.0F, (float) (i - segStart) / Math.max(1.0F, (segLen - 1) * 0.16F));
                    scratchVolNodes.add(new VolNode(
                            posScratch.x, posScratch.y, posScratch.z,
                            radius, age, s.arcLength, s.contrailFactor, tailCap, s.intensity));
                    lastAcceptedArc = s.arcLength;
                }
                if (scratchVolNodes.size() >= 2) {
                    vertices = emitVolumetricChain(scratchVolNodes, ribbon.seed, vertices,
                            u0, v0, u1, v1, ring0, ring1);
                }
                segStart = segEnd;
            }
        }
        volBuffer.flip();
        return vertices;
    }

    private int emitVolumetricChain(List<VolNode> nodes, float seed, int vertices,
                                    Vector3f u0, Vector3f v0, Vector3f u1, Vector3f v1,
                                    Vector3f[] ring0, Vector3f[] ring1) {
        int count = nodes.size();
        Vector3f[] normals = new Vector3f[count];
        for (int i = 0; i < count; i++) {
            VolNode prev = nodes.get(Math.max(0, i - 1));
            VolNode next = nodes.get(Math.min(count - 1, i + 1));
            Vector3f dir = new Vector3f(next.x - prev.x, next.y - prev.y, next.z - prev.z);
            if (dir.lengthSquared() < 1.0E-8F) {
                dir.set(0.0F, 0.0F, 1.0F);
            } else {
                dir.normalize();
            }
            normals[i] = dir;
        }

        for (int i = 0; i < count - 1; i++) {
            VolNode a = nodes.get(i);
            VolNode b = nodes.get(i + 1);
            float dx = b.x - a.x;
            float dy = b.y - a.y;
            float dz = b.z - a.z;
            if (dx * dx + dy * dy + dz * dz < 1.0E-4F) {
                continue;
            }
            Vector3f n0 = normals[i];
            Vector3f n1 = normals[i + 1];
            if (n0.dot(dx, dy, dz) < 0.0F) {
                n0 = new Vector3f(dx, dy, dz).normalize();
            }
            if (n1.dot(dx, dy, dz) < 0.0F) {
                n1 = new Vector3f(dx, dy, dz).normalize();
            }

            // 六棱柱外接半径留足 1.75 倍（1.50 * 1/cos(30°)），包住全部域扭曲鼓包云团！
            float boundR0 = Math.max(0.35F, a.radius * 1.75F);
            float boundR1 = Math.max(0.35F, b.radius * 1.75F);
            buildOrthoBasis(n0, u0, v0);
            u1.set(u0).fma(-u0.dot(n1), n1);
            if (u1.lengthSquared() < 1.0E-6F) {
                buildOrthoBasis(n1, u1, v1);
            } else {
                u1.normalize();
                v1.set(n1).cross(u1).normalize();
            }

            for (int k = 0; k < PRISM_SIDES; k++) {
                float c = COS_HEX[k];
                float s = SIN_HEX[k];
                ring0[k].set(
                        a.x + (u0.x * c + v0.x * s) * boundR0,
                        a.y + (u0.y * c + v0.y * s) * boundR0,
                        a.z + (u0.z * c + v0.z * s) * boundR0);
                ring1[k].set(
                        b.x + (u1.x * c + v1.x * s) * boundR1,
                        b.y + (u1.y * c + v1.y * s) * boundR1,
                        b.z + (u1.z * c + v1.z * s) * boundR1);
            }

            float segContrail = 0.5F * (a.contrail + b.contrail);
            float segTailCap = Math.min(a.tailCap, b.tailCap);

            ensureVolCapacity(vertices + 60);
            for (int k = 0; k < PRISM_SIDES; k++) {
                int kn = (k + 1) % PRISM_SIDES;
                Vector3f r0a = ring0[k];
                Vector3f r0b = ring0[kn];
                Vector3f r1a = ring1[k];
                Vector3f r1b = ring1[kn];
                putVolTri(r0a, r0b, r1b, a, b, n0, n1, segContrail, segTailCap, seed);
                putVolTri(r0a, r1b, r1a, a, b, n0, n1, segContrail, segTailCap, seed);
                vertices += 6;
            }
            for (int k = 1; k < PRISM_SIDES - 1; k++) {
                putVolTri(ring0[0], ring0[k + 1], ring0[k], a, b, n0, n1, segContrail, segTailCap, seed);
                putVolTri(ring1[0], ring1[k], ring1[k + 1], a, b, n0, n1, segContrail, segTailCap, seed);
                vertices += 6;
            }
        }
        return vertices;
    }

    private void putVolTri(Vector3f pA, Vector3f pB, Vector3f pC,
                           VolNode a, VolNode b, Vector3f n0, Vector3f n1,
                           float contrail, float tailCap, float seed) {
        putVolVertex(pA, a, b, n0, n1, contrail, tailCap, seed);
        putVolVertex(pB, a, b, n0, n1, contrail, tailCap, seed);
        putVolVertex(pC, a, b, n0, n1, contrail, tailCap, seed);
    }

    private void putVolVertex(Vector3f v, VolNode a, VolNode b, Vector3f n0, Vector3f n1,
                              float contrail, float tailCap, float seed) {
        volBuffer.put(v.x).put(v.y).put(v.z)
                .put(a.x).put(a.y).put(a.z).put(a.radius)
                .put(b.x).put(b.y).put(b.z).put(b.radius)
                .put(n0.x).put(n0.y).put(n0.z).put(a.age)
                .put(n1.x).put(n1.y).put(n1.z).put(b.age)
                .put(a.arc).put(b.arc).put(contrail).put(tailCap)
                .put(seed).put(a.intensity).put(b.intensity);
    }

    private static float computeVortexHalfWidth(IrisWingtipTrailCollector.TrailSample s, float ageNorm, float widthScale) {
        float vortexTaper = 1.0F - 0.35F * smoothstep(0.48F, 1.0F, ageNorm);
        return s.baseRadius * (1.25F + 3.6F * (float) Math.pow(ageNorm, 0.72D)) * vortexTaper * widthScale;
    }

    private static float computeContrailVolumeRadius(IrisWingtipTrailCollector.TrailSample s, float ageNorm, float widthScale) {
        float targetRadius = Math.max(1.4F, s.wingSpan * 0.21F) * Math.min(s.contrailFactor, 1.25F);
        // 真实尾迹云三阶段膨胀：起雾段缓慢渐宽，涡旋卷吸段丰满蓬松，末端向卷云自然弥散铺开
        float expand = (float) Math.pow(smoothstep(0.04F, 0.58F, ageNorm), 0.92D);
        float lateSpread = 1.0F + 0.40F * smoothstep(0.45F, 1.0F, ageNorm);
        return (s.baseRadius * 1.3F + targetRadius * expand * lateSpread) * widthScale;
    }

    private static void buildOrthoBasis(Vector3f normal, Vector3f uOut, Vector3f vOut) {
        if (Math.abs(normal.y) < 0.9F) {
            uOut.set(0.0F, 1.0F, 0.0F).cross(normal).normalize();
        } else {
            uOut.set(1.0F, 0.0F, 0.0F).cross(normal).normalize();
        }
        vOut.set(normal).cross(uOut).normalize();
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        float denom = edge1 - edge0;
        if (Math.abs(denom) < 1.0E-5F) {
            return x >= edge1 ? 1.0F : 0.0F;
        }
        float t = Math.max(0.0F, Math.min(1.0F, (x - edge0) / denom));
        return t * t * (3.0F - 2.0F * t);
    }

    private static void computeTangent(List<IrisWingtipTrailCollector.TrailSample> list, int idx, float seed,
                                       Vec3 eye, double nowSec,
                                       Vector3f scratchA, Vector3f scratchB, Vector3f out) {
        IrisWingtipTrailCollector.TrailSample cur = list.get(idx);
        IrisWingtipTrailCollector.TrailSample prev = (idx > 0 && list.get(idx - 1).segmentId == cur.segmentId)
                ? list.get(idx - 1) : cur;
        IrisWingtipTrailCollector.TrailSample next = (idx + 1 < list.size() && list.get(idx + 1).segmentId == cur.segmentId)
                ? list.get(idx + 1) : cur;
        deformedCamRelPos(prev, seed, eye, nowSec, scratchA);
        deformedCamRelPos(next, seed, eye, nowSec, scratchB);
        out.set(scratchB).sub(scratchA);
        if (out.lengthSquared() < 1.0E-8F) {
            out.set(0.0F, 0.0F, 1.0F);
        } else {
            out.normalize();
        }
    }

    private static void computeSide(Vector3f camRelPos, Vector3f tangent, Vector3f viewScratch, Vector3f out) {
        viewScratch.set(-camRelPos.x, -camRelPos.y, -camRelPos.z);
        if (viewScratch.lengthSquared() < 1.0E-8F) {
            viewScratch.set(0.0F, 1.0F, 0.0F);
        } else {
            viewScratch.normalize();
        }
        out.set(tangent).cross(viewScratch);
        if (out.lengthSquared() < 1.0E-8F) {
            out.set(tangent).cross(0.0F, 1.0F, 0.0F);
            if (out.lengthSquared() < 1.0E-8F) {
                out.set(1.0F, 0.0F, 0.0F);
            }
        }
        out.normalize();
    }

    private void ensureRibbonCapacity(int requiredVertices) {
        int requiredFloats = requiredVertices * RIBBON_FLOATS;
        if (ribbonBuffer.capacity() >= requiredFloats) {
            return;
        }
        int newCapacity = Math.max(requiredFloats, ribbonBuffer.capacity() * 2);
        FloatBuffer grown = BufferUtils.createFloatBuffer(newCapacity);
        ribbonBuffer.flip();
        grown.put(ribbonBuffer);
        ribbonBuffer = grown;
    }

    private void ensureVolCapacity(int requiredVertices) {
        int requiredFloats = requiredVertices * VOL_FLOATS;
        if (volBuffer.capacity() >= requiredFloats) {
            return;
        }
        int newCapacity = Math.max(requiredFloats, volBuffer.capacity() * 2);
        FloatBuffer grown = BufferUtils.createFloatBuffer(newCapacity);
        volBuffer.flip();
        grown.put(volBuffer);
        volBuffer = grown;
    }

    private void putRibbonVertex(float x, float y, float z, float arcLen, float side,
                                 float ageNorm, float intensity, float tipDist, float seed,
                                 float halfW, float contrailFactor, float tailCap) {
        ribbonBuffer.put(x).put(y).put(z)
                .put(arcLen).put(side).put(ageNorm).put(intensity)
                .put(tipDist).put(seed).put(halfW).put(contrailFactor)
                .put(tailCap);
    }

    private static void computeAtmosphericLighting(ClientLevel level,
                                                   Vector3f vaporOut, Vector3f sunColOut,
                                                   Vector3f shadowOut, Vector3f sunDirOut,
                                                   float[] skyPhaseOut) {
        long ticks = level != null ? ((level.getOverworldClockTime() % 24000L) + 24000L) % 24000L : 6000L;
        double sunAngle = (ticks / 24000.0D) * Math.PI * 2.0D;
        float rawSunX = (float) Math.cos(sunAngle);
        float rawSunY = (float) Math.sin(sunAngle);
        float rawSunZ = 0.22F;

        float night = smoothstep(-0.08F, -0.32F, rawSunY);
        float sunset = smoothstep(0.36F, 0.00F, Math.abs(rawSunY + 0.03F)) * (1.0F - smoothstep(-0.14F, -0.32F, rawSunY));
        skyPhaseOut[0] = sunset;
        skyPhaseOut[1] = night;

        float sx = rawSunX;
        float sy = rawSunY;
        float sz = rawSunZ;
        if (sy < 0.08F) {
            sx = -sx;
            sy = Math.max(0.28F, -sy);
            sz = -sz;
        }
        sunDirOut.set(sx, sy, sz).normalize();

        float vr = 0.98F * (1.0F - night) + 0.58F * night;
        float vg = 0.98F * (1.0F - night) + 0.65F * night;
        float vb = 1.00F * (1.0F - night) + 0.80F * night;
        vr = Math.min(1.02F, vr * (1.0F - 0.02F * sunset) + 0.08F * sunset);
        vg = vg * (1.0F - 0.18F * sunset) + 0.04F * sunset;
        vb = vb * (1.0F - 0.36F * sunset);
        vaporOut.set(vr, vg, vb);

        float dayR = 1.00F, dayG = 0.99F, dayB = 0.98F;
        float setR = 1.00F, setG = 0.82F, setB = 0.64F;
        float nitR = 0.62F, nitG = 0.70F, nitB = 0.86F;
        float cr = (dayR * (1.0F - sunset) + setR * sunset) * (1.0F - night) + nitR * night;
        float cg = (dayG * (1.0F - sunset) + setG * sunset) * (1.0F - night) + nitG * night;
        float cb = (dayB * (1.0F - sunset) + setB * sunset) * (1.0F - night) + nitB * night;
        sunColOut.set(cr, cg, cb);

        float sDayR = 0.82F, sDayG = 0.85F, sDayB = 0.91F;
        float sSetR = 0.84F, sSetG = 0.66F, sSetB = 0.58F;
        float sNitR = 0.36F, sNitG = 0.42F, sNitB = 0.56F;
        float sr = (sDayR * (1.0F - sunset) + sSetR * sunset) * (1.0F - night) + sNitR * night;
        float sg = (sDayG * (1.0F - sunset) + sSetG * sunset) * (1.0F - night) + sNitG * night;
        float sb = (sDayB * (1.0F - sunset) + sSetB * sunset) * (1.0F - night) + sNitB * night;
        shadowOut.set(sr, sg, sb);
    }

    public void destroy() {
        cloudTarget.destroy();
        if (ribbonProgram > 0) {
            try {
                GlStateManager.glDeleteProgram(ribbonProgram);
            } catch (Throwable ignored) {
            }
            ribbonProgram = -1;
        }
        if (ribbonVbo > 0) {
            try {
                GlStateManager._glDeleteBuffers(ribbonVbo);
            } catch (Throwable ignored) {
            }
            ribbonVbo = -1;
        }
        if (ribbonVao > 0) {
            try {
                GL30.glDeleteVertexArrays(ribbonVao);
            } catch (Throwable ignored) {
            }
            ribbonVao = -1;
        }
        if (volProgram > 0) {
            try {
                GlStateManager.glDeleteProgram(volProgram);
            } catch (Throwable ignored) {
            }
            volProgram = -1;
        }
        if (volVbo > 0) {
            try {
                GlStateManager._glDeleteBuffers(volVbo);
            } catch (Throwable ignored) {
            }
            volVbo = -1;
        }
        if (volVao > 0) {
            try {
                GL30.glDeleteVertexArrays(volVao);
            } catch (Throwable ignored) {
            }
            volVao = -1;
        }
        initialized = false;
        failed = false;
        loggedFirstRibbon = false;
        loggedFirstVol = false;
        IrisWingtipTrailCollector.clear();
    }

    private record VolNode(float x, float y, float z, float radius, float age,
                           float arc, float contrail, float tailCap, float intensity) {
    }
}
