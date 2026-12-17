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
 * 电影级 GPU 真 3D 体积喷口尾焰与超音速加力马赫环（Mach Diamonds）渲染器（OpenGL 3.3 Core）。
 *
 * <ul>
 *   <li><b>紧致定向包围盒背面光追</b>：仅对尾焰覆盖的屏幕像素执行 3D 体积步进，
 *       支持相机从外部任意角度观看或直接飞入尾焰内部，零穿帮、零多边形棱角；</li>
 *   <li>喷口暖白热芯沿轴向过渡到金橙色焰流，马赫环只调制近端亮度。</li>
 *   <li><b>亚像素深度遮挡</b>：复用 {@code depthtex1 + depthtex0 + 3D VoxelGrid}，
 *       金属尾喷罩自然包住内缩喉道、机身/机翼/第三人称玩家严格遮挡尾焰，玻璃与水体保持透视；</li>
 *   <li><b>发射-吸收混合（{@code GL_ONE, GL_ONE_MINUS_SRC_ALPHA}）</b>：
 *       夜空下纯净 HDR 烈焰发光，白天云层前依然饱和高对比、绝不泛白也绝无黑边。</li>
 * </ul>
 */
public final class IrisJetFlameRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Mcoo Radiance");

    /** 标准右手法则外向逆时针单位盒（X,Y in [-1,1], Z in [0,1]），36 顶点静态上传一次。 */
    private static final float[] UNIT_BOX_VERTS = {
            // +Z (z = 1)
            -1f, -1f, 1f,   1f, -1f, 1f,   1f,  1f, 1f,
            -1f, -1f, 1f,   1f,  1f, 1f,  -1f,  1f, 1f,
            // -Z (z = 0)
            -1f, -1f, 0f,  -1f,  1f, 0f,   1f,  1f, 0f,
            -1f, -1f, 0f,   1f,  1f, 0f,   1f, -1f, 0f,
            // +X (x = 1)
             1f, -1f, 0f,   1f,  1f, 0f,   1f,  1f, 1f,
             1f, -1f, 0f,   1f,  1f, 1f,   1f, -1f, 1f,
            // -X (x = -1)
            -1f, -1f, 0f,  -1f, -1f, 1f,  -1f,  1f, 1f,
            -1f, -1f, 0f,  -1f,  1f, 1f,  -1f,  1f, 0f,
            // +Y (y = 1)
            -1f,  1f, 0f,  -1f,  1f, 1f,   1f,  1f, 1f,
            -1f,  1f, 0f,   1f,  1f, 1f,   1f,  1f, 0f,
            // -Y (y = -1)
            -1f, -1f, 0f,   1f, -1f, 0f,   1f, -1f, 1f,
            -1f, -1f, 0f,   1f, -1f, 1f,  -1f, -1f, 1f
    };

    private static final String VERTEX_SHADER = """
            #version 330 core
            layout(location = 0) in vec3 aUnitPos; // x,y in [-1,1], z in [0,1]

            uniform mat4 uViewProj;
            uniform vec3 uOrigin;
            uniform vec3 uRight;
            uniform vec3 uUp;
            uniform vec3 uAxis;
            uniform vec4 uBoxBounds; // x=padRx, y=padRy, z=zMin(-throatDepth), w=zMax

            out vec3 vCamRelPos;

            void main() {
                float lx = aUnitPos.x * uBoxBounds.x;
                float ly = aUnitPos.y * uBoxBounds.y;
                float lz = mix(uBoxBounds.z, uBoxBounds.w, aUnitPos.z);
                vec3 camRel = uOrigin + uRight * lx + uUp * ly + uAxis * lz;
                vCamRelPos = camRel;
                gl_Position = uViewProj * vec4(camRel, 1.0);
            }
            """;

    private static final String FRAGMENT_SHADER = """
            #version 330 core
            in vec3 vCamRelPos;
            out vec4 fragColor;

            uniform sampler2D uSceneDepth;
            uniform sampler2D uFullDepth;
            uniform sampler3D uVoxelTex;
            uniform int uHasVoxelGrid;
            uniform vec3 uCamMinusVoxelMin;
            uniform ivec3 uVoxelSize;
            uniform ivec3 uTexelBase;
            uniform mat4 uInvProj;
            uniform mat4 uInvView;
            uniform vec2 uResolution;
            uniform int uReverseZ;

            uniform vec3 uOrigin;
            uniform vec3 uRight;
            uniform vec3 uUp;
            uniform vec3 uAxis;
            uniform vec4 uDims;      // x=rx, y=ry, z=throatDepth, w=plumeLen
            uniform vec4 uBoxBounds; // x=padRx, y=padRy, z=zMin, w=zMax
            uniform vec4 uParams;    // x=throttle, y=afterburner, z=intensity, w=seed
            uniform float uTime;
            uniform float uSpeedMps;
            uniform float uDarkness;
            uniform int uSteps;
            uniform int uSpaceship;
            uniform vec3 uTintColor;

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

            float hash31(vec3 p) {
                p = fract(p * vec3(0.1031, 0.1030, 0.0973));
                p += dot(p, p.yxz + 33.33);
                return fract((p.x + p.y) * p.z);
            }

            float vnoise3(vec3 p) {
                vec3 i = floor(p);
                vec3 f = fract(p);
                f = f * f * (3.0 - 2.0 * f);
                float n000 = hash31(i + vec3(0.0, 0.0, 0.0));
                float n100 = hash31(i + vec3(1.0, 0.0, 0.0));
                float n010 = hash31(i + vec3(0.0, 1.0, 0.0));
                float n110 = hash31(i + vec3(1.0, 1.0, 0.0));
                float n001 = hash31(i + vec3(0.0, 0.0, 1.0));
                float n101 = hash31(i + vec3(1.0, 0.0, 1.0));
                float n011 = hash31(i + vec3(0.0, 1.0, 1.0));
                float n111 = hash31(i + vec3(1.0, 1.0, 1.0));
                float nx00 = mix(n000, n100, f.x);
                float nx10 = mix(n010, n110, f.x);
                float nx01 = mix(n001, n101, f.x);
                float nx11 = mix(n011, n111, f.x);
                float nxy0 = mix(nx00, nx10, f.y);
                float nxy1 = mix(nx01, nx11, f.y);
                return mix(nxy0, nxy1, f.z);
            }

            float fbm2(vec3 p) {
                return 0.65 * vnoise3(p) + 0.35 * vnoise3(p * 2.13 + vec3(11.7, 5.3, 19.1));
            }

            float bell(float x) {
                return exp(-x*x);
            }

            void main() {
                vec2 screenUv = gl_FragCoord.xy / uResolution;
                vec3 camOrigin = (uInvView * vec4(0.0, 0.0, 0.0, 1.0)).xyz;
                vec3 rd = normalize(vCamRelPos - camOrigin);

                // 变换相机射线到喷口局部右手正交系 (right, up, axis)
                vec3 rel = camOrigin - uOrigin;
                vec3 roL = vec3(dot(rel, uRight), dot(rel, uUp), dot(rel, uAxis));
                vec3 rdL = vec3(dot(rd, uRight), dot(rd, uUp), dot(rd, uAxis));

                vec3 bMin = vec3(-uBoxBounds.x, -uBoxBounds.y, uBoxBounds.z);
                vec3 bMax = vec3( uBoxBounds.x,  uBoxBounds.y, uBoxBounds.w);
                vec3 safeRd = mix(rdL, vec3(1.0e-6), lessThan(abs(rdL), vec3(1.0e-6)));
                vec3 t0 = (bMin - roL) / safeRd;
                vec3 t1 = (bMax - roL) / safeRd;
                vec3 tMinV = min(t0, t1);
                vec3 tMaxV = max(t0, t1);
                float tNear = max(max(tMinV.x, tMinV.y), tMinV.z);
                float tFar  = min(min(tMaxV.x, tMaxV.y), tMaxV.z);

                float tScene = effectiveSceneDist(screenUv, camOrigin);
                float tStart = max(0.0, tNear);
                float tEnd = min(tFar, tScene);
                if (tEnd <= tStart + 1.0e-4) {
                    discard;
                }

                float rx = uDims.x;
                float ry = uDims.y;
                float throatDepth = uDims.z;
                float plumeLen = max(uDims.w, 0.12);
                float avgR = 0.5 * (rx + ry);

                float throttle = uParams.x;
                float ab = uParams.y;
                float intensity = uParams.z;
                float seed = uParams.w;

                float dry = smoothstep(0.08, 0.90, throttle);
                float throatVis = max(0.72 * smoothstep(0.06, 0.35, throttle), smoothstep(0.0, 0.28, ab));
                float plumeVis = max(0.86 * dry, smoothstep(0.0, 0.68, ab));
                float shock = smoothstep(0.0, 1.0, ab);
                float exposure = intensity * mix(1.0, 0.84, uDarkness);

                // Oblique rays cross several shock fronts. Keep the sample spacing below
                // their thickness even when the nozzle is only a few pixels across.
                float axialSpan = abs(rdL.z) * (tEnd - tStart) / plumeLen;
                int steps = clamp(max(uSteps, int(ceil(42.0 * axialSpan))), 12, 48);
                float stepLen = (tEnd - tStart) / float(steps);

                // 声学高频脉动（每台发动机独立相位，模拟奥林匹斯 593 加力轰鸣）
                float acoustic = 0.985 + 0.015 * sin(uTime * 42.0 + seed * 29.0);
                float flow = uTime * 5.0 + seed * 17.3;
                float stretch = 0.52 / (1.0 + 0.45 * ab + 0.004 * uSpeedMps);
                vec2 invRadii = 1.0 / vec2(rx, ry);

                vec3 throat = vec3(0.0);
                vec3 plume = vec3(0.0);

                if (uSpaceship != 0) {
                    // ---------------------------------------------------------
                    // 航天器离子 / 强互作用力推进器：纯净等离子射流 + 磁约束谐振环
                    // ---------------------------------------------------------
                    float pwr = smoothstep(0.01, 0.25, throttle);
                    float boost = smoothstep(0.0, 1.0, ab);
                    float speedN = clamp(uSpeedMps / 40.0, 0.0, 1.0);
                    float plasmaAcoustic = 0.985 + 0.015 * sin(uTime * 34.0 + seed * 19.0);
                    float plasmaFlow = uTime * (9.5 + 7.5 * boost) + seed * 13.7;
                    float plasmaStretch = 0.58 / (1.0 + 0.35 * boost + 0.004 * uSpeedMps);

                    vec3 baseTint = max(uTintColor, vec3(0.04));
                    vec3 colCore = mix(baseTint, vec3(1.0), 0.88);
                    vec3 colMid  = mix(baseTint, vec3(1.0), 0.22);
                    vec3 colOuter = pow(baseTint, vec3(1.55)) * vec3(0.76, 0.86, 1.08);

                    for (int i = 0; i < 48; i++) {
                        if (i >= steps) {
                            break;
                        }
                        float t = tStart + (float(i) + 0.5) * stepLen;
                        vec3 p = roL + rdL * t;
                        float depthFade = smoothstep(0.0, 0.075, tScene - t);
                        if (depthFade <= 0.001) {
                            continue;
                        }
                        vec2 crossSection = p.xy * invRadii;
                        float radius = length(crossSection);
                        float axialIn = smoothstep(-0.14 * avgR, 0.08 * avgR, p.z);
                        if (axialIn < 1.0 && radius < 1.04) {
                            float cavity = smoothstep(-throatDepth, -0.30 * throatDepth, p.z) * (1.0 - axialIn);
                            float disc = 1.0 - smoothstep(0.55, 0.96, radius);
                            float ring = bell((radius - 0.80) * 11.0);
                            throat += (colCore * disc * (0.95 + 0.85 * boost) + colMid * ring * 1.45)
                                    * cavity * pwr * (0.75 + 0.90 * throttle) * depthFade;
                        }
                        if (axialIn <= 0.001 || pwr <= 0.001) {
                            continue;
                        }
                        float u = clamp(p.z / plumeLen, 0.0, 1.0);
                        // 水滴形流线收束包络：喷口饱满，往后收成锐利高速等离子尾锥
                        float width = 0.96 - 0.50 * pow(u, 0.72) - 0.28 * u * u;
                        float r = radius / max(width, 0.06);
                        if (r >= 1.50) {
                            continue;
                        }
                        float noise = fbm2(vec3(crossSection * 1.65, p.z / avgR * plasmaStretch - plasmaFlow)) - 0.5;
                        r *= 1.0 + (0.04 + 0.11 * u) * noise;

                        // 紧致白炽等离子束芯 + 柔和饱和电离外鞘
                        float spine = bell(2.35 * r) * exp(-1.55 * u) * (1.0 - smoothstep(0.75, 1.0, u));
                        float sheath = bell(1.18 * r) * (1.0 - smoothstep(0.80, 1.32, r))
                                * exp(-u * (1.35 + 1.75 * u)) * (1.0 - smoothstep(0.82, 1.0, u));

                        // 磁约束驻波能量环（加力/高速下显现精致的科幻等离激波纹理）
                        float phase = u * (3.6 + 1.4 * boost) - 0.16;
                        float cell = abs(fract(phase) - 0.5);
                        float pinch = bell(6.5 * (cell - 0.18 * r)) * exp(-2.4 * u)
                                * (0.28 * speedN + 0.72 * boost);

                        float coreMix = clamp(
                                (1.0 - smoothstep(0.03, 0.26 + 0.22 * boost, u)) * (1.0 - smoothstep(0.32, 0.82, r))
                                        + 0.45 * pinch * (1.0 - smoothstep(0.25, 0.75, r)),
                                0.0, 1.0);
                        float midMix = (1.0 - smoothstep(0.15, 0.72, u)) * (1.0 - smoothstep(0.45, 1.15, r));
                        vec3 col = mix(colOuter, colMid, midMix);
                        col = mix(col, colCore, coreMix);

                        float density = (spine * (1.25 + 0.85 * boost) + sheath * (0.92 + 0.35 * speedN))
                                * (1.0 + 0.38 * pinch + 0.08 * noise);
                        plume += col * density * (1.25 + 1.10 * speedN + 2.15 * boost)
                                * pwr * axialIn * plasmaAcoustic * depthFade;
                    }
                } else {
                    for (int i = 0; i < 48; i++) {
                        if (i >= steps) {
                            break;
                        }
                        float t = tStart + (float(i) + 0.5) * stepLen;
                        vec3 p = roL + rdL * t;

                        // 场景遮挡交界柔化（消除尾喷罩/机身切口锯齿）
                        float depthFade = smoothstep(0.0, 0.075, tScene - t);
                        if (depthFade <= 0.001) {
                            continue;
                        }

                        vec2 crossSection = p.xy * invRadii;
                        float radius = length(crossSection);
                        float axialIn = smoothstep(-0.12 * avgR, 0.10 * avgR, p.z);
                        if (axialIn < 1.0 && radius < 1.0) {
                            float cavity = smoothstep(-throatDepth, -0.35 * throatDepth, p.z) * (1.0 - axialIn);
                            float disc = 1.0 - smoothstep(0.58, 0.95, radius);
                            float rim = bell((radius - 0.74) * 10.0);
                            vec3 hot = mix(vec3(1.0, 0.30, 0.045), vec3(1.0, 0.93, 0.74), shock);
                            throat += (hot * disc + vec3(1.0, 0.53, 0.12) * rim)
                                    * cavity * throatVis * (0.5 + 1.7 * throttle) * depthFade;
                        }
                        if (axialIn == 0.0 || plumeVis <= 0.001) continue;

                        // A continuous elliptical column. Low-frequency, advected noise only
                        // perturbs its boundary, so it cannot produce detached sparks or puffs.
                        float u = clamp(p.z / plumeLen, 0.0, 1.0);
                        float width = 0.94 - 0.31 * sqrt(u) - 0.11 * u * u;
                        float r = radius / width;
                        if (r >= 1.55) continue;
                        float noise = fbm2(vec3(crossSection * 1.9, p.z / avgR * stretch - flow)) - 0.5;
                        r *= 1.0 + (0.07 + 0.18 * u) * noise;
                        float body = bell(1.22 * r) * (1.0 - smoothstep(0.85, 1.34, r));
                        float falloff = exp(-u * (1.70 + 2.15 * u)) * (1.0 - smoothstep(0.84, 1.0, u));

                        // Only the first nozzle diameter reaches cream white under reheat.
                        // Dry thrust keeps a shorter, softer copper-orange flame without a white core.
                        float hotCore = (1.0 - smoothstep(0.026, 0.11, u))
                                * (1.0 - smoothstep(0.53, 1.05, r)) * shock;
                        float gold = (1.0 - smoothstep(0.13, 0.56, u))
                                * (1.0 - smoothstep(0.4, 1.1, r)) * (0.45 + 0.55 * shock);
                        vec3 outerCol = mix(vec3(1.0, 0.34, 0.065), vec3(1.0, 0.42, 0.10), shock);
                        vec3 tint = mix(outerCol, vec3(1.0, 0.61, 0.095), gold);
                        tint = mix(tint, vec3(1.0, 0.99, 0.86), hotCore);

                        // Subtle stationary compression bands inside the uninterrupted flow.
                        float phase = u * (4.7 + u) - 0.22;
                        float cell = abs(fract(phase) - 0.5);
                        float band = bell(5.0 * (cell - 0.22 * r)) * shock * exp(-3.2 * u);
                        float density = body * (1.0 + 0.32 * band + 0.12 * noise);
                        plume += tint * density * falloff * (1.08 * dry + 0.07 * shock + 3.25 * ab)
                                * plumeVis * axialIn * acoustic * depthFade;
                    }
                }

                // Compensate for longer rays down the plume without amplifying clipped rays.
                float pathScale = max(length(rdL.xy), min(1.0, avgR / plumeLen));
                vec3 accumEmit = throat + plume * pathScale;
                float maxEmit = max(max(accumEmit.r, accumEmit.g), accumEmit.b);
                if (maxEmit < 1.0e-4) {
                    discard;
                }

                // 统一映射整条射线的能量，保持 RGB 比例，避免沿轴观察时三个通道同时饱和。
                float opticalDepth = maxEmit * stepLen * exposure / max(avgR, 0.16);
                float energy = 1.0 - exp(-opticalDepth);
                vec3 tint = accumEmit / maxEmit;
                fragColor = vec4(tint * energy * 0.985, energy * 0.96);
            }
            """;

    private int program = -1;
    private int vao = -1;
    private int vbo = -1;
    private boolean initialized;
    private boolean failed;

    private int uViewProj = -1;
    private int uSceneDepth = -1;
    private int uFullDepth = -1;
    private int uVoxelTex = -1;
    private int uHasVoxelGrid = -1;
    private int uCamMinusVoxelMin = -1;
    private int uVoxelSize = -1;
    private int uTexelBase = -1;
    private int uInvProj = -1;
    private int uInvView = -1;
    private int uResolution = -1;
    private int uReverseZ = -1;

    private int uOrigin = -1;
    private int uRight = -1;
    private int uUp = -1;
    private int uAxis = -1;
    private int uDims = -1;
    private int uBoxBounds = -1;
    private int uParams = -1;
    private int uTime = -1;
    private int uSpeedMps = -1;
    private int uDarkness = -1;
    private int uSteps = -1;
    private int uSpaceship = -1;
    private int uTintColor = -1;

    private final FloatBuffer matrixBuffer = BufferUtils.createFloatBuffer(16);
    private boolean loggedFirstDraw;
    private boolean loggedGlError;

    private boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            int vs = GlShaders.compile(GL20.GL_VERTEX_SHADER, "mcoo_iris_jet_flame.vsh", VERTEX_SHADER);
            int fs = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "mcoo_iris_jet_flame.fsh", FRAGMENT_SHADER);
            program = GlShaders.link("mcoo_iris_jet_flame", vs, fs);

            uViewProj = GlStateManager._glGetUniformLocation(program, "uViewProj");
            uSceneDepth = GlStateManager._glGetUniformLocation(program, "uSceneDepth");
            uFullDepth = GlStateManager._glGetUniformLocation(program, "uFullDepth");
            uVoxelTex = GlStateManager._glGetUniformLocation(program, "uVoxelTex");
            uHasVoxelGrid = GlStateManager._glGetUniformLocation(program, "uHasVoxelGrid");
            uCamMinusVoxelMin = GlStateManager._glGetUniformLocation(program, "uCamMinusVoxelMin");
            uVoxelSize = GlStateManager._glGetUniformLocation(program, "uVoxelSize");
            uTexelBase = GlStateManager._glGetUniformLocation(program, "uTexelBase");
            uInvProj = GlStateManager._glGetUniformLocation(program, "uInvProj");
            uInvView = GlStateManager._glGetUniformLocation(program, "uInvView");
            uResolution = GlStateManager._glGetUniformLocation(program, "uResolution");
            uReverseZ = GlStateManager._glGetUniformLocation(program, "uReverseZ");

            uOrigin = GlStateManager._glGetUniformLocation(program, "uOrigin");
            uRight = GlStateManager._glGetUniformLocation(program, "uRight");
            uUp = GlStateManager._glGetUniformLocation(program, "uUp");
            uAxis = GlStateManager._glGetUniformLocation(program, "uAxis");
            uDims = GlStateManager._glGetUniformLocation(program, "uDims");
            uBoxBounds = GlStateManager._glGetUniformLocation(program, "uBoxBounds");
            uParams = GlStateManager._glGetUniformLocation(program, "uParams");
            uTime = GlStateManager._glGetUniformLocation(program, "uTime");
            uSpeedMps = GlStateManager._glGetUniformLocation(program, "uSpeedMps");
            uDarkness = GlStateManager._glGetUniformLocation(program, "uDarkness");
            uSteps = GlStateManager._glGetUniformLocation(program, "uSteps");
            uSpaceship = GlStateManager._glGetUniformLocation(program, "uSpaceship");
            uTintColor = GlStateManager._glGetUniformLocation(program, "uTintColor");

            if (program <= 0 || uViewProj < 0 || uSceneDepth < 0 || uOrigin < 0 || uDims < 0) {
                throw new IllegalStateException("IrisJetFlameRenderer uniform/program 缺失");
            }

            vao = GlStateManager._glGenVertexArrays();
            vbo = GlStateManager._glGenBuffers();
            if (vao <= 0 || vbo <= 0) {
                throw new IllegalStateException("IrisJetFlameRenderer VAO/VBO 创建失败");
            }
            FloatBuffer buf = BufferUtils.createFloatBuffer(UNIT_BOX_VERTS.length);
            buf.put(UNIT_BOX_VERTS).flip();
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, buf, GL15.GL_STATIC_DRAW);
            GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false, 3 * Float.BYTES, 0L);
            GlStateManager._enableVertexAttribArray(0);
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);

            initialized = true;
            LOGGER.info("[mcoo_light_iris_addon] IrisJetFlameRenderer: 3D 体积喷口尾焰与马赫环程序编译完成 (program={})",
                    program);
            return true;
        } catch (Throwable throwable) {
            failed = true;
            LOGGER.error("[mcoo_light_iris_addon] IrisJetFlameRenderer 初始化失败，喷口尾焰停用", throwable);
            destroy();
            return false;
        }
    }

    public void render(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets, GpuVoxelGrid voxelGrid) {
        if (IrisJetFlameCollector.isEmpty() || pipeline == null || renderTargets == null) {
            return;
        }
        if (!IrisAddonConfig.flymeEnabled() || !IrisAddonConfig.flymeJetFlameEnabled() || !ensureInitialized()) {
            IrisJetFlameCollector.clear();
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gameRenderer == null) {
            IrisJetFlameCollector.clear();
            return;
        }
        RenderTarget mainTarget = mc.gameRenderer.mainRenderTarget();
        Camera camera = mc.gameRenderer.mainCamera();
        if (mainTarget == null || camera == null || mainTarget.width <= 0 || mainTarget.height <= 0) {
            IrisJetFlameCollector.clear();
            return;
        }
        RenderTargets irisTargets = IrisPipelineAccess.renderTargets(pipeline);
        if (irisTargets == null) {
            IrisJetFlameCollector.clear();
            return;
        }
        GpuTexture opaqueDepthTex = irisTargets.getDepthTextureNoTranslucents();
        if (opaqueDepthTex == null || opaqueDepthTex.isClosed()) {
            opaqueDepthTex = irisTargets.getDepthTexture();
        }
        if (!(opaqueDepthTex instanceof GlTexture glOpaque) || glOpaque.glId() <= 0) {
            IrisJetFlameCollector.clear();
            return;
        }
        GpuTexture fullDepthTex = irisTargets.getDepthTexture();
        int opaqueDepthId = glOpaque.glId();
        int fullDepthId = (fullDepthTex instanceof GlTexture glFull && !fullDepthTex.isClosed() && glFull.glId() > 0)
                ? glFull.glId() : opaqueDepthId;

        GlFramebuffer screenTarget = renderTargets.screenFramebuffer();
        if (screenTarget == null) {
            IrisJetFlameCollector.clear();
            return;
        }

        Matrix4fc proj = IrisPipelineAccess.projection();
        boolean reverseZ = IrisPipelineAccess.reverseZ(pipeline);
        if (proj == null || !finite(proj)) {
            IrisJetFlameCollector.clear();
            return;
        }
        Matrix4f viewMat = IrisPipelineAccess.viewMatrix(camera);
        Matrix4f invProj;
        Matrix4f invView;
        try {
            invProj = new Matrix4f(proj).invert();
            invView = new Matrix4f(viewMat).invert();
        } catch (Throwable ignored) {
            IrisJetFlameCollector.clear();
            return;
        }
        Matrix4f viewProj = new Matrix4f(proj).mul(viewMat);

        List<IrisJetFlameCollector.JetFlame> flames = IrisJetFlameCollector.flames();
        if (flames.isEmpty()) {
            return;
        }

        int width = mainTarget.width;
        int height = mainTarget.height;
        float darkness = computeDarkness(mc);
        int baseSteps = switch (IrisAddonConfig.activePreset()) {
            case POTATO -> 14;
            case LOW -> 18;
            case MEDIUM -> 22;
            case HIGH -> 26;
            case ULTRA -> 30;
            default -> 24;
        };

        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        int prevCullFace = GL11.glGetInteger(GL11.GL_CULL_FACE_MODE);
        int prevFrontFace = GL11.glGetInteger(GL11.GL_FRONT_FACE);
        try {
            IrisPipelineAccess.forceBindFramebuffer(screenTarget);
            GlStateManager._viewport(0, 0, width, height);
            GlStateManager._disableScissorTest();
            GlStateManager._disableDepthTest();
            GlStateManager._depthMask(false);
            GlStateManager._enableCull();
            GL11.glFrontFace(GL11.GL_CCW);
            GL11.glCullFace(GL11.GL_FRONT);
            GlStateManager._enableBlend(0);
            GL20.glBlendEquationSeparate(GL30.GL_FUNC_ADD, GL30.GL_FUNC_ADD);
            GlStateManager._blendFuncSeparate(
                    GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA,
                    GL11.GL_ZERO, GL11.GL_ONE);
            GlStateManager._colorMask(0, 0x7);

            bindDepthUnit(GL13.GL_TEXTURE0, opaqueDepthId);
            bindDepthUnit(GL13.GL_TEXTURE1, fullDepthId);

            boolean hasGrid = voxelGrid != null && voxelGrid.isReady();
            GlStateManager._activeTexture(GL13.GL_TEXTURE2);
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, hasGrid ? voxelGrid.textureId() : 0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);

            GlStateManager._glUseProgram(program);

            GL20.glUniform1i(uSceneDepth, 0);
            GL20.glUniform1i(uFullDepth, 1);
            GL20.glUniform1i(uVoxelTex, 2);
            GL20.glUniform1i(uHasVoxelGrid, hasGrid ? 1 : 0);
            if (hasGrid) {
                Vec3 camPos = camera.position();
                GL20.glUniform3f(uCamMinusVoxelMin,
                        (float) (camPos.x - voxelGrid.minBlockX()),
                        (float) (camPos.y - voxelGrid.minBlockY()),
                        (float) (camPos.z - voxelGrid.minBlockZ()));
                GL20.glUniform3i(uVoxelSize,
                        voxelGrid.maxBlockX() - voxelGrid.minBlockX() + 1,
                        voxelGrid.maxBlockY() - voxelGrid.minBlockY() + 1,
                        voxelGrid.maxBlockZ() - voxelGrid.minBlockZ() + 1);
                GL20.glUniform3i(uTexelBase, voxelGrid.texelBaseX(), voxelGrid.texelBaseY(), voxelGrid.texelBaseZ());
            }

            uploadMat4(uViewProj, viewProj);
            uploadMat4(uInvProj, invProj);
            uploadMat4(uInvView, invView);
            GL20.glUniform2f(uResolution, (float) width, (float) height);
            GL20.glUniform1i(uReverseZ, reverseZ ? 1 : 0);
            GL20.glUniform1f(uDarkness, darkness);

            GlStateManager._glBindVertexArray(vao);

            int drawn = 0;
            for (IrisJetFlameCollector.JetFlame f : flames) {
                float avgR = 0.5F * (f.rx() + f.ry());
                float throatDepth = Math.max(0.20F, avgR * 0.72F);
                float padRx = f.rx() * 1.46F;
                float padRy = f.ry() * 1.46F;
                float zMax = f.length();

                float distSq = f.camX() * f.camX() + f.camY() * f.camY() + f.camZ() * f.camZ();
                int steps = distSq > 48.0F * 48.0F ? Math.max(12, baseSteps - 8)
                        : (distSq > 24.0F * 24.0F ? Math.max(14, baseSteps - 4) : baseSteps);

                GL20.glUniform3f(uOrigin, f.camX(), f.camY(), f.camZ());
                GL20.glUniform3f(uRight, f.rightX(), f.rightY(), f.rightZ());
                GL20.glUniform3f(uUp, f.upX(), f.upY(), f.upZ());
                GL20.glUniform3f(uAxis, f.axisX(), f.axisY(), f.axisZ());
                GL20.glUniform4f(uDims, f.rx(), f.ry(), throatDepth, f.length());
                GL20.glUniform4f(uBoxBounds, padRx, padRy, -throatDepth, zMax);
                GL20.glUniform4f(uParams, f.throttle(), f.afterburner(), f.intensity(), f.seed());
                GL20.glUniform1f(uTime, f.timeSeconds());
                GL20.glUniform1f(uSpeedMps, f.speedMps());
                GL20.glUniform1i(uSteps, steps);
                if (uSpaceship >= 0) {
                    GL20.glUniform1i(uSpaceship, f.spaceship() ? 1 : 0);
                }
                if (uTintColor >= 0) {
                    GL20.glUniform3f(uTintColor, f.tintR(), f.tintG(), f.tintB());
                }

                GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 36);
                drawn++;
            }

            if (!loggedFirstDraw && drawn > 0) {
                loggedFirstDraw = true;
                IrisJetFlameCollector.JetFlame first = flames.get(0);
                LOGGER.info("[mcoo_light_iris_addon] IrisJetFlameRenderer 首次绘制：nozzles={} rx={} ry={} len={} "
                                + "throttle={} afterburner={}",
                        drawn,
                        String.format("%.3f", first.rx()),
                        String.format("%.3f", first.ry()),
                        String.format("%.2f", first.length()),
                        String.format("%.2f", first.throttle()),
                        String.format("%.2f", first.afterburner()));
            }
            int err = IrisPipelineAccess.drainGlErrors();
            if (err != 0 && !loggedGlError) {
                loggedGlError = true;
                LOGGER.warn("[mcoo_light_iris_addon] IrisJetFlameRenderer GL error=0x{}",
                        Integer.toHexString(err));
            }
        } finally {
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glUseProgram(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE2);
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE1);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._colorMask(0, 0xF);
            GlStateManager._depthMask(true);
            GlStateManager._enableDepthTest();
            GlStateManager._disableBlend(0);
            GL11.glFrontFace(prevFrontFace);
            GL11.glCullFace(prevCullFace);
            GlStateManager._enableCull();
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
            IrisJetFlameCollector.clear();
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

    private void uploadMat4(int location, Matrix4fc matrix) {
        if (location < 0) {
            return;
        }
        matrixBuffer.clear();
        matrix.get(matrixBuffer);
        matrixBuffer.position(0);
        GL20.glUniformMatrix4fv(location, false, matrixBuffer);
    }

    private static float computeDarkness(Minecraft mc) {
        if (mc == null || mc.level == null) {
            return 0.0F;
        }
        float skyDarken = mc.level.getSkyDarken();
        return Math.clamp(skyDarken / 11.0F, 0.0F, 1.0F);
    }

    private static boolean finite(Matrix4fc m) {
        return Float.isFinite(m.m00()) && Float.isFinite(m.m11())
                && Float.isFinite(m.m22()) && Float.isFinite(m.m33())
                && Float.isFinite(m.m30()) && Float.isFinite(m.m31()) && Float.isFinite(m.m32());
    }

    public void destroy() {
        if (vbo > 0) {
            GlStateManager._glDeleteBuffers(vbo);
            vbo = -1;
        }
        if (vao > 0) {
            GL30.glDeleteVertexArrays(vao);
            vao = -1;
        }
        if (program > 0) {
            GL20.glDeleteProgram(program);
            program = -1;
        }
        initialized = false;
        failed = false;
        loggedFirstDraw = false;
        loggedGlError = false;
    }
}
