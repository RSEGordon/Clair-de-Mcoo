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
 * 电影级 GPU 飞机翼尖扰流 + 真 3D 光线步进体积尾迹云渲染器（OpenGL 3.3 Core，零 shaderpack 依赖）。
 *
 * <p>双 Pass 协同渲染：</p>
 * <ol>
 *   <li><b>Pass 1 — 丝滑翼尖扰流丝带（全高度）</b>：紧贴翼尖的高速旋转涡核细丝；在光影云高以下 20m 时
 *       表现为纯粹丝滑的羽状气动流线并在尾端五次平滑无痕消散；在云高以下 20m 以上时平滑过渡交棒给体积尾迹云；</li>
 *   <li><b>Pass 2 — 真 3D 光线步进体积尾迹云（仅云高 − 20m 及以上）</b>：沿尾迹轨迹构建零重叠角平分端面
 *       3D 六棱柱包围体（仅绘制背面，飞入云团内部依然无缝！），在片元着色器中以世界锁定的 3D Billow 体积云噪声
 *       做 8 步 IGN 抖动光线步进 + 太阳方向 3D 自阴影 + Henyey-Greenstein 银边前向散射 + Beer-Lambert 体积积分！
 *       单侧云体膨胀直径可达翼展 ~76%，双侧尾迹云间空隙小于自身粗细，任意视角（平视/仰视/穿云）皆具真实 3D 体积感！</li>
 * </ol>
 */
public final class IrisWingtipTrailRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcoo_light_iris_addon");

    /** Pass 1（翼尖扰流丝带）：pos(3) + A(arcLen,side,age,intensity)(4) + B(tipDist,seed,halfW,contrail)(4) + tailCap(1) = 12 floats。 */
    private static final int RIBBON_FLOATS = 12;
    private static final int INITIAL_RIBBON_VERTICES = 8192;

    /**
     * Pass 2（真 3D 体积尾迹云）：
     * pos(3) + p0r0(4) + p1r1(4) + n0age0(4) + n1age1(4) + meta(arc0,arc1,contrail,tailCap)(4) + extra(seed,int0,int1)(3) = 26 floats。
     */
    private static final int VOL_FLOATS = 26;
    private static final int INITIAL_VOL_VERTICES = 8192;
    /** 体积云 3D 包围体沿轨迹合并间距（格）：600 格天际线仅 ~140 段，GPU 开销极低且无缝连续。 */
    private static final float VOL_MERGE_SPACING = 4.2F;
    /** 六棱柱侧面数（6 个侧面 + 2 端盖 = 20 三角形/段，紧密贴合圆柱体积）。 */
    private static final int PRISM_SIDES = 6;

    // =========================================================================
    // Pass 1 Shaders: 丝滑翼尖扰流（低空独立渲染 + 高空翼尖段自然衔接体积云）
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
            uniform mat4 uInvProj;
            uniform mat4 uInvView;
            uniform vec2 uResolution;
            uniform int uReverseZ;
            uniform float uTime;
            uniform float uIntensityScale;
            uniform vec3 uVaporColor;
            uniform vec3 uCoreTint;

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

                // 高空有尾迹云时，扰流丝带在前 22% 平滑交棒给真 3D 体积尾迹云，不重叠发硬。
                float handoff = (vContrail > 0.01) ? (1.0 - smoothstep(0.06, 0.24, age)) : 1.0;
                if (handoff <= 0.002) {
                    discard;
                }

                vec2 screenUv = gl_FragCoord.xy / uResolution;
                float rawDepth = texture(uSceneDepth, screenUv).r;
                float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
                float ndcZ = (uReverseZ != 0) ? (1.0 - rawDepth) * 2.0 - 1.0 : rawDepth * 2.0 - 1.0;
                vec4 sceneView = uInvProj * vec4(screenUv * 2.0 - 1.0, ndcZ, 1.0);
                bool isSky = !(sceneView.w > 1.0e-6 && abs(rawDepth - farValue) > 1.0e-7);
                float tScene = isSky ? 1.0e9 : length(sceneView.xyz / sceneView.w);
                vec3 camOrigin = (uInvView * vec4(0.0, 0.0, 0.0, 1.0)).xyz;
                float tFrag = length(vCamRelPos - camOrigin);
                if (tFrag > tScene + 0.02) {
                    discard;
                }
                float depthSoft = smoothstep(0.0, 0.45 + vHalfW * 0.65, tScene - tFrag);

                // ---- 丝滑翼尖扰流（核心：顺滑羽状流线 + 极柔五次消散尾端）----
                float spiralOffset = sin(vArcLen * 1.50 - uTime * 3.2 + vSeed) * (0.08 + 0.14 * age);
                float coreDist = abs(vSide - spiralOffset);

                // 纵向细长流线水汽 + 细腻微雾
                float stream = fbm3(vec2(vArcLen * 0.20 - uTime * 0.26 + vSeed, vSide * 4.4 + vSeed * 0.37));
                float fine = vnoise(vec2(vArcLen * 0.62 - uTime * 0.16 + vSeed * 1.9, vSide * 7.8));
                float wispField = stream * 0.72 + fine * 0.28;

                // 尾端无痕消散：外缘先向内柔化蒸发 + 纵向细丝拉长渐隐 + 五次 C2 归零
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

                float alpha = clamp(density * 0.78, 0.0, 0.88) * depthSoft;
                if (alpha < 0.002) {
                    discard;
                }
                vec3 col = mix(uVaporColor, uCoreTint, clamp(core * 0.85 + 0.12, 0.0, 1.0));
                col *= (0.93 + 0.12 * stream);
                fragColor = vec4(col, alpha);
            }
            """;

    // =========================================================================
    // Pass 2 Shaders: 真 3D 光线步进体积尾迹云（Volumetric Ray-Marched Contrail）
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
            uniform mat4 uInvProj;
            uniform mat4 uInvView;
            uniform vec2 uResolution;
            uniform int uReverseZ;
            uniform float uTime;
            uniform float uIntensityScale;
            uniform vec3 uCamWorldPos;
            uniform vec3 uSunDir;
            uniform vec3 uSunColor;
            uniform vec3 uShadowColor;

            float quintic(float x) {
                float t = clamp(x, 0.0, 1.0);
                return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
            }

            // 快速无周期 3D 哈希与平滑 3D 值噪声（完全锁定 3D 世界坐标，任意视角零旋转穿帮！）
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

            /** 3 阶真 3D 积云 Billow 噪声：在 X/Y/Z 三维都形成蓬松饱满的云团鼓包！ */
            float cloudBillow3D(vec3 p) {
                float v = 0.0;
                float amp = 0.56;
                float norm = 0.0;
                for (int i = 0; i < 3; i++) {
                    float n = noise3D(p);
                    float puff = 1.0 - abs(n * 2.0 - 1.0);
                    puff = puff * puff * (1.35 - 0.35 * puff);
                    v += amp * puff;
                    norm += amp;
                    p = p * 2.09 + vec3(17.1, -11.3, 9.7);
                    amp *= 0.48;
                }
                return v / norm;
            }

            /** 廉价 1 阶 3D 云采样用于太阳方向阴影步进。 */
            float cloudShadowSample(vec3 p) {
                float n0 = noise3D(p);
                float p0 = 1.0 - abs(n0 * 2.0 - 1.0);
                float n1 = noise3D(p * 2.09 + vec3(17.1, -11.3, 9.7));
                float p1 = 1.0 - abs(n1 * 2.0 - 1.0);
                return p0 * 0.65 + p1 * 0.35;
            }

            /** Henyey-Greenstein 散射相位函数（太阳位于云后时呈现真实亮银边）。 */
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
                if (contrailAmt <= 0.005 || tailCap <= 0.001) {
                    discard;
                }

                // 精确场景深度（depthtex1），被山体/飞机/建筑遮挡的部分准确截断。
                vec2 screenUv = gl_FragCoord.xy / uResolution;
                float rawDepth = texture(uSceneDepth, screenUv).r;
                float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
                float ndcZ = (uReverseZ != 0) ? (1.0 - rawDepth) * 2.0 - 1.0 : rawDepth * 2.0 - 1.0;
                vec4 sceneView = uInvProj * vec4(screenUv * 2.0 - 1.0, ndcZ, 1.0);
                bool isSky = !(sceneView.w > 1.0e-6 && abs(rawDepth - farValue) > 1.0e-7);
                float tScene = isSky ? 1.0e9 : length(sceneView.xyz / sceneView.w);

                vec3 camOrigin = (uInvView * vec4(0.0, 0.0, 0.0, 1.0)).xyz;
                vec3 rd = normalize(vCamRelPos - camOrigin);
                vec3 ro = camOrigin;

                // ---- 1) 零重叠角平分端面裁剪：确保相邻两段体积云无缝拼接且绝不双重叠加！----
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

                // ---- 2) 解析射线-外接圆柱求交，把步进区间紧缩到真实云管内部 ----
                vec3 segVec = P1 - P0;
                float segLen = max(length(segVec), 1.0e-4);
                vec3 axis = segVec / segLen;
                float rMax = max(R0, R1) * 1.06;

                vec3 oc = ro - P0;
                vec3 rdPerp = rd - axis * dot(rd, axis);
                vec3 ocPerp = oc - axis * dot(oc, axis);
                float a = dot(rdPerp, rdPerp);
                float b = dot(ocPerp, rdPerp);
                float c = dot(ocPerp, ocPerp) - rMax * rMax;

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

                // ---- 3) 12 步 IGN 抖动真 3D 体积云光线步进（丝滑蓬松积云，无切片噪点）----
                float ign = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
                const int STEPS = 12;
                float dt = (tExit - tEnter) / float(STEPS);

                float cosSun = dot(rd, uSunDir);
                float phaseBoost = 0.88 + 0.36 * clamp(hgPhase(cosSun, 0.48) * 1.9, 0.0, 1.1);
                vec3 windDrift = vec3(uTime * 0.22, uTime * 0.03, uTime * 0.14);
                vec3 seedOffset = vec3(vExtra.x * 1.7, vExtra.x * 0.9, vExtra.x * 2.3);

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
                    if (rNorm >= 1.0) {
                        continue;
                    }

                    float age = mix(age0, age1, s);
                    float localIntensity = mix(vExtra.y, vExtra.z, s);
                    vec3 pWorld = pCam + uCamWorldPos;
                    // 略微沿水平方向舒展的 3D 蓬松积云频率（避免垂直条纹切片，更像真实高空卷云团）
                    float noiseFreq = 0.21 / max(0.75, pow(localR * 0.35, 0.36));
                    vec3 sampleCoord = pWorld * vec3(noiseFreq * 0.82, noiseFreq * 1.15, noiseFreq * 0.82) - windDrift + seedOffset;
                    float billow = cloudBillow3D(sampleCoord);

                    // 柔顺 3D 球状径向衰减 + 柔和羽化侵蚀（告别硬边镂空，尾端像真棉花糖卷云慢慢化进天空！）
                    float baseShape = smoothstep(1.0, 0.08, rNorm);
                    float rem = clamp(1.0 - age, 0.0, 1.0);
                    float tailFade = quintic(rem) * quintic(tailCap);
                    float growIn = smoothstep(0.02, 0.15, age);

                    float erodeLow = 0.06 + 0.44 * pow(age, 1.10);
                    float carved = smoothstep(erodeLow, 1.02, billow * 0.88 + 0.42 * baseShape * rem + 0.10);
                    float density = baseShape * carved * growIn * tailFade * contrailAmt * localIntensity * uIntensityScale;
                    if (density < 0.003) {
                        continue;
                    }

                    float depthSoft = smoothstep(0.0, 0.5 + localR * 0.45, tScene - t);
                    float sigma = density * 1.35 * depthSoft;

                    // ---- 真 3D 太阳方向自阴影 + 柔和多散射 ----
                    float shadowStep = max(0.95, localR * 0.62);
                    vec3 pSunCam = pCam + uSunDir * shadowStep;
                    vec3 sunRel = pSunCam - P0;
                    float sunS = clamp(dot(sunRel, axis) / segLen, 0.0, 1.0);
                    float sunR = length(sunRel - axis * (sunS * segLen)) / max(mix(R0, R1, sunS), 0.05);
                    float sunBase = smoothstep(1.0, 0.12, sunR);
                    float sunBillow = cloudShadowSample(sampleCoord + uSunDir * (shadowStep * noiseFreq));
                    float shadowOcc = sunBase * smoothstep(erodeLow, 0.96, sunBillow * 0.88 + 0.32 * rem + 0.08) * contrailAmt;

                    float sunTrans = exp(-shadowOcc * 1.55);
                    float upLift = clamp(0.5 + 0.5 * (radialVec.y / max(localR, 0.1)), 0.0, 1.0);
                    float lightAmt = clamp(sunTrans * 0.62 + upLift * 0.38, 0.0, 1.0);

                    vec3 litCol = mix(uShadowColor, uSunColor * phaseBoost, lightAmt);
                    litCol = min(litCol, vec3(1.03));

                    float stepAlpha = 1.0 - exp(-sigma * dt);
                    accumLight += transmittance * stepAlpha * litCol;
                    transmittance *= (1.0 - stepAlpha);
                    if (transmittance < 0.015) {
                        break;
                    }
                }

                float finalAlpha = 1.0 - transmittance;
                if (finalAlpha < 0.002) {
                    discard;
                }
                // Premultiplied alpha 输出（与 GL_ONE / GL_ONE_MINUS_SRC_ALPHA 严格匹配）
                fragColor = vec4(accumLight, clamp(finalAlpha, 0.0, 0.96));
            }
            """;

    private int ribbonProgram = -1;
    private int ribbonVao = -1;
    private int ribbonVbo = -1;
    private int rUniformViewProj = -1;
    private int rUniformSceneDepth = -1;
    private int rUniformInvProj = -1;
    private int rUniformInvView = -1;
    private int rUniformResolution = -1;
    private int rUniformReverseZ = -1;
    private int rUniformTime = -1;
    private int rUniformIntensityScale = -1;
    private int rUniformVaporColor = -1;
    private int rUniformCoreTint = -1;

    private int volProgram = -1;
    private int volVao = -1;
    private int volVbo = -1;
    private int vUniformViewProj = -1;
    private int vUniformSceneDepth = -1;
    private int vUniformInvProj = -1;
    private int vUniformInvView = -1;
    private int vUniformResolution = -1;
    private int vUniformReverseZ = -1;
    private int vUniformTime = -1;
    private int vUniformIntensityScale = -1;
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
            // Pass 1: 翼尖扰流丝带
            int rVs = GlShaders.compile(GL20.GL_VERTEX_SHADER, "mcoo_wingtip_trail.vsh", RIBBON_VS);
            int rFs = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "mcoo_wingtip_trail.fsh", RIBBON_FS);
            ribbonProgram = GlShaders.link("mcoo_wingtip_trail", rVs, rFs);
            rUniformViewProj = GlStateManager._glGetUniformLocation(ribbonProgram, "uViewProj");
            rUniformSceneDepth = GlStateManager._glGetUniformLocation(ribbonProgram, "uSceneDepth");
            rUniformInvProj = GlStateManager._glGetUniformLocation(ribbonProgram, "uInvProj");
            rUniformInvView = GlStateManager._glGetUniformLocation(ribbonProgram, "uInvView");
            rUniformResolution = GlStateManager._glGetUniformLocation(ribbonProgram, "uResolution");
            rUniformReverseZ = GlStateManager._glGetUniformLocation(ribbonProgram, "uReverseZ");
            rUniformTime = GlStateManager._glGetUniformLocation(ribbonProgram, "uTime");
            rUniformIntensityScale = GlStateManager._glGetUniformLocation(ribbonProgram, "uIntensityScale");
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

            // Pass 2: 真 3D 体积尾迹云
            int vVs = GlShaders.compile(GL20.GL_VERTEX_SHADER, "mcoo_volumetric_contrail.vsh", VOL_VS);
            int vFs = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "mcoo_volumetric_contrail.fsh", VOL_FS);
            volProgram = GlShaders.link("mcoo_volumetric_contrail", vVs, vFs);
            vUniformViewProj = GlStateManager._glGetUniformLocation(volProgram, "uViewProj");
            vUniformSceneDepth = GlStateManager._glGetUniformLocation(volProgram, "uSceneDepth");
            vUniformInvProj = GlStateManager._glGetUniformLocation(volProgram, "uInvProj");
            vUniformInvView = GlStateManager._glGetUniformLocation(volProgram, "uInvView");
            vUniformResolution = GlStateManager._glGetUniformLocation(volProgram, "uResolution");
            vUniformReverseZ = GlStateManager._glGetUniformLocation(volProgram, "uReverseZ");
            vUniformTime = GlStateManager._glGetUniformLocation(volProgram, "uTime");
            vUniformIntensityScale = GlStateManager._glGetUniformLocation(volProgram, "uIntensityScale");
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

    public void render(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets) {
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
        GlFramebuffer screenTarget = renderTargets.screenFramebuffer();
        if (screenTarget == null) {
            return;
        }

        Vec3 eye = camera.position();
        int ribbonVerts = buildRibbonMesh(eye, nowSec);
        int volVerts = buildVolumetricContrailMesh(eye, nowSec);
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
        computeAtmosphericLighting(minecraft.level, vaporColor, sunColor, shadowColor, sunDir);

        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            IrisPipelineAccess.forceBindFramebuffer(screenTarget);
            GlStateManager._viewport(0, 0, width, height);
            GlStateManager._disableScissorTest();

            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(glDepth.glId());
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL30.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);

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
                    LOGGER.info("[mcoo_light_iris_addon] 翼尖扰流丝带 Pass 已激活：ribbons={} verts={} cloudY={}",
                            IrisWingtipTrailCollector.ribbons().size(), ribbonVerts,
                            IrisPipelineAccess.shaderCloudHeight());
                }
            }

            // ---- Pass 2: 真 3D 光线步进体积尾迹云（仅云高 - 20m 以上存在）----
            if (volVerts >= 3) {
                // 仅绘制六棱柱背面：相机无论在云外还是穿入云团内部，每条视线都精确触发一次体积光线步进！
                GlStateManager._enableCull();
                GL11.glCullFace(GL11.GL_FRONT);
                // Premultiplied Beer-Lambert 体积云混合
                GlStateManager._blendFuncSeparate(
                        GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA,
                        GL11.GL_ZERO, GL11.GL_ONE);

                GlStateManager._glUseProgram(volProgram);
                uploadMat4(vUniformViewProj, matrixScratch);
                uploadMat4(vUniformInvProj, invProj);
                uploadMat4(vUniformInvView, invView);
                GL20.glUniform1i(vUniformSceneDepth, 0);
                GL20.glUniform2f(vUniformResolution, (float) width, (float) height);
                GL20.glUniform1i(vUniformReverseZ, reverseZ ? 1 : 0);
                GL20.glUniform1f(vUniformTime, (float) (nowSec % 3600.0D));
                GL20.glUniform1f(vUniformIntensityScale, IrisAddonConfig.flymeTrailIntensity());
                // 世界坐标取模 4096 防止超远坐标下 float32 噪声精度退化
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

                if (!loggedFirstVol) {
                    loggedFirstVol = true;
                    LOGGER.info("[mcoo_light_iris_addon] 真 3D 体积尾迹云光线步进 Pass 已激活：verts={} cloudY={} "
                                    + "contrail={} width={} length={}",
                            volVerts, IrisPipelineAccess.shaderCloudHeight(),
                            IrisAddonConfig.flymeContrailAmount(),
                            IrisAddonConfig.flymeTrailWidth(),
                            IrisAddonConfig.flymeTrailLength());
                }
            }
        } catch (Throwable throwable) {
            LOGGER.error("[mcoo_light_iris_addon] 翼尖扰流 / 体积尾迹云绘制失败（已捕获）", throwable);
        } finally {
            GL11.glCullFace(GL11.GL_BACK);
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            GlStateManager._glUseProgram(0);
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

    /** Pass 1：构建丝滑翼尖扰流丝带（低空独立绘制，高空仅翼尖前段衔接体积尾迹云）。 */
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
            if (ribbon.samples.size() < 2) {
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
                        // 高空尾迹云已接管的中后段跳过丝带绘制
                        if (s0.contrailFactor > 0.01F && s1.contrailFactor > 0.01F && age0 > 0.25F && age1 > 0.25F) {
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
                        // 远距子像素抗锯齿保底宽度：防止百米外细涡流裂成虚线，同时按比例衰减强度保持物理亮度一致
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

    /**
     * Pass 2：构建真 3D 体积尾迹云六棱柱包围体（仅 {@code contrailFactor > 0.01} 的高空段）。
     * 每段用相邻切线的角平分端面 {@code (N0, N1)} 裁剪，彻底做到零间隙、零双重叠加！
     */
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
            if (ribbon.samples.size() < 2) {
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
                // 把该连续段中 contrailFactor > 0.01 的采样点按 VOL_MERGE_SPACING 抽取成平滑 3D 体积节点
                scratchVolNodes.clear();
                float lastAcceptedArc = -1.0E9F;
                int segLen = segEnd - segStart;
                for (int i = segStart; i < segEnd; i++) {
                    IrisWingtipTrailCollector.TrailSample s = scratchSamples.get(i);
                    boolean isLast = (i == segEnd - 1);
                    if (s.contrailFactor <= 0.008F) {
                        // 若离开云层高度，把已积累的节点先发射掉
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
                    // 靠近翼尖前段更密（1.6 格），后段大云团 4.2 格一段，省面又平滑
                    float minSpacing = age < 0.14F ? 1.6F : VOL_MERGE_SPACING;
                    if (!scratchVolNodes.isEmpty() && !isLast && (s.arcLength - lastAcceptedArc) < minSpacing) {
                        continue;
                    }
                    deformedCamRelPos(s, ribbon.seed, eye, nowSec, posScratch);
                    float radius = computeContrailVolumeRadius(s, age, widthScale);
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
        // 计算每个节点的平滑角平分切线（作为相邻两段共享的端面法线 N0 / N1）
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
            // 防止极端急折时两平分面夹角反向
            if (n0.dot(dx, dy, dz) < 0.0F) {
                n0 = new Vector3f(dx, dy, dz).normalize();
            }
            if (n1.dot(dx, dy, dz) < 0.0F) {
                n1 = new Vector3f(dx, dy, dz).normalize();
            }

            // 六棱柱外接半径略大于实际云半径（1/cos(30°) = 1.155，留足 1.24 倍包住整根圆柱体积）
            float boundR0 = Math.max(0.25F, a.radius * 1.24F);
            float boundR1 = Math.max(0.25F, b.radius * 1.24F);
            buildOrthoBasis(n0, u0, v0);
            // 平行传输让 ring1 与 ring0 不扭转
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

            // 6 个侧面（12 三角形）+ 2 端盖（8 三角形）= 20 三角形 = 60 顶点
            // 统一按“从外部看为 CCW 逆时针”绕序，确保 GL_CULL_FACE(GL_FRONT) 精准只画背面！
            ensureVolCapacity(vertices + 60);
            for (int k = 0; k < PRISM_SIDES; k++) {
                int kn = (k + 1) % PRISM_SIDES;
                Vector3f r0a = ring0[k];
                Vector3f r0b = ring0[kn];
                Vector3f r1a = ring1[k];
                Vector3f r1b = ring1[kn];
                // 侧面外法线朝外（v0 × n0 = +u0）：r0a -> r0b -> r1b 和 r0a -> r1b -> r1a 为 CCW 外正面，
                // 配合 GL_CULL_FACE(GL_FRONT) 精准只绘制背面（穿云内部同样有效）！
                putVolTri(r0a, r0b, r1b, a, b, n0, n1, segContrail, segTailCap, seed);
                putVolTri(r0a, r1b, r1a, a, b, n0, n1, segContrail, segTailCap, seed);
                vertices += 6;
            }
            // 后端盖（朝 -n0 方向为外）与前端盖（朝 +n1 方向为外）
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

    /**
     * 真 3D 体积尾迹云半径演化：
     * 前 40% 生命周期就迅速膨胀至 {@code 0.45 × wingSpan}（单侧直径约 90% 翼展，例如 10.5 格翼展单侧粗达 9.5 格！），
     * 双侧巨幅尾迹云中间只保留极窄的翻涌云缝（远小于单侧尾迹云自身粗细！）。
     */
    private static float computeContrailVolumeRadius(IrisWingtipTrailCollector.TrailSample s, float ageNorm, float widthScale) {
        float targetRadius = Math.max(3.6F, s.wingSpan * 0.45F) * Math.min(s.contrailFactor, 1.6F);
        float expand = (float) Math.pow(smoothstep(0.015F, 0.44F, ageNorm), 0.62D);
        // 尾端再缓慢扩散 25% 变成松散高空卷云
        float lateSpread = 1.0F + 0.25F * smoothstep(0.45F, 1.0F, ageNorm);
        return (s.baseRadius * 1.5F + targetRadius * expand * lateSpread) * widthScale;
    }

    private static void buildOrthoBasis(Vector3f normal, Vector3f uOut, Vector3f vOut) {
        if (Math.abs(normal.y) < 0.9F) {
            uOut.set(0.0F, 1.0F, 0.0F).cross(normal).normalize();
        } else {
            uOut.set(1.0F, 0.0F, 0.0F).cross(normal).normalize();
        }
        vOut.set(normal).cross(uOut).normalize();
    }

    /** 支持递增与递减（edge0 > edge1）的标准 GLSL smoothstep！ */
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
                                                   Vector3f shadowOut, Vector3f sunDirOut) {
        long ticks = level != null ? ((level.getOverworldClockTime() % 24000L) + 24000L) % 24000L : 6000L;
        double sunAngle = (ticks / 24000.0D) * Math.PI * 2.0D;
        float rawSunX = (float) Math.cos(sunAngle);
        float rawSunY = (float) Math.sin(sunAngle);
        float rawSunZ = 0.22F;

        // 太阳高度角：白昼 (rawSunY > 0.12)、黄金日出/日落 (-0.18..0.28)、深夜 (rawSunY < -0.18)
        float night = smoothstep(-0.08F, -0.32F, rawSunY);
        float sunset = smoothstep(0.36F, 0.00F, Math.abs(rawSunY + 0.03F)) * (1.0F - smoothstep(-0.14F, -0.32F, rawSunY));

        float sx = rawSunX;
        float sy = rawSunY;
        float sz = rawSunZ;
        if (sy < 0.08F) {
            sx = -sx;
            sy = Math.max(0.28F, -sy);
            sz = -sz;
        }
        sunDirOut.set(sx, sy, sz).normalize();

        // 翼尖扰流基色：白天洁白、黄昏暖金杏、夜晚月光银蓝
        float vr = 0.98F * (1.0F - night) + 0.58F * night;
        float vg = 0.98F * (1.0F - night) + 0.65F * night;
        float vb = 1.00F * (1.0F - night) + 0.80F * night;
        vr = Math.min(1.02F, vr * (1.0F - 0.02F * sunset) + 0.08F * sunset);
        vg = vg * (1.0F - 0.18F * sunset) + 0.04F * sunset;
        vb = vb * (1.0F - 0.36F * sunset);
        vaporOut.set(vr, vg, vb);

        // 3D 尾迹云向阳顶面：正午乳白 / 黄昏金杏霞光（与 Complementary 日落云海无缝融合！）
        float dayR = 1.00F, dayG = 0.99F, dayB = 0.98F;
        float setR = 1.00F, setG = 0.82F, setB = 0.64F;
        float nitR = 0.62F, nitG = 0.70F, nitB = 0.86F;
        float cr = (dayR * (1.0F - sunset) + setR * sunset) * (1.0F - night) + nitR * night;
        float cg = (dayG * (1.0F - sunset) + setG * sunset) * (1.0F - night) + nitG * night;
        float cb = (dayB * (1.0F - sunset) + setB * sunset) * (1.0F - night) + nitB * night;
        sunColOut.set(cr, cg, cb);

        // 3D 尾迹云背阴云腹：白天柔和冷灰蓝 / 黄昏暖杏玫瑰影 / 夜晚深银蓝
        float sDayR = 0.82F, sDayG = 0.85F, sDayB = 0.91F;
        float sSetR = 0.84F, sSetG = 0.66F, sSetB = 0.58F;
        float sNitR = 0.36F, sNitG = 0.42F, sNitB = 0.56F;
        float sr = (sDayR * (1.0F - sunset) + sSetR * sunset) * (1.0F - night) + sNitR * night;
        float sg = (sDayG * (1.0F - sunset) + sSetG * sunset) * (1.0F - night) + sNitG * night;
        float sb = (sDayB * (1.0F - sunset) + sSetB * sunset) * (1.0F - night) + sNitB * night;
        shadowOut.set(sr, sg, sb);
    }

    public void destroy() {
        if (ribbonProgram > 0) {
            try {
                GlStateManager.glDeleteProgram(ribbonProgram);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            ribbonProgram = -1;
        }
        if (ribbonVbo > 0) {
            try {
                GlStateManager._glDeleteBuffers(ribbonVbo);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            ribbonVbo = -1;
        }
        if (ribbonVao > 0) {
            try {
                GL30.glDeleteVertexArrays(ribbonVao);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            ribbonVao = -1;
        }
        if (volProgram > 0) {
            try {
                GlStateManager.glDeleteProgram(volProgram);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            volProgram = -1;
        }
        if (volVbo > 0) {
            try {
                GlStateManager._glDeleteBuffers(volVbo);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            volVbo = -1;
        }
        if (volVao > 0) {
            try {
                GL30.glDeleteVertexArrays(volVao);
            } catch (Throwable ignored) {
                // GL context may already be gone.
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
