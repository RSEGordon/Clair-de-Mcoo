package dev.mcoo.lights.client.iris;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.textures.GpuTexture;
import dev.mcoo.lights.client.BeamOcclusion;
import dev.mcoo.lights.client.SearchlightCone;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.RenderTargets;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.phys.Vec3;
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
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.FloatBuffer;
import java.util.List;

/**
 * Phase 2B：Iris 光影下的**单层真体积光锥** GPU Pass。
 *
 * <p><b>执行时机</b>：{@code IrisStageHooks#onAfterFinalPass}，即
 * {@code FinalPassRenderer.renderFinalPass()} 之后、HUD/GUI 之前。Phase 1 已用四款光影实测
 * 证明：此刻完整世界画面（地形/天空/云/水/玻璃/色调映射）已经在
 * {@code gameRenderer.mainRenderTarget().getColorTexture()} 里，而 Iris 的
 * {@code depthtex1}（不透明深度）仍然完好。</p>
 *
 * <h2>为什么不再是“三层空心壳”</h2>
 * <p>旧实现把 {@link SearchlightCone#LAYERS} 的三层锥面各画一遍：屏幕空间里三层叠在一起，
 * 只要穿过染色玻璃，就能看到三圈同心的“洋葱圈”和层与层之间的多边形缝隙。Phase 2B 改成
 * <b>一个封闭外包络锥体</b>：</p>
 * <ul>
 *   <li>静态单位圆锥网格（32 段侧面 + 远端封盖，CCW 外法线），初始化时只上传一次
 *       VAO/VBO，<b>零每帧顶点重建</b>；每盏灯只改 4 个 {@code vec3} 变换 + 若干标量 uniform；</li>
 *   <li>绘制时开 {@code GL_CULL_FACE} + {@code glCullFace(GL_FRONT)} —— <b>只画背面</b>。
 *       锥体是凸的，所以无论相机在光束外部还是走进光束内部，每个被覆盖的屏幕像素都
 *       恰好命中一个背面三角形：既不会三层重叠，也不会“进光消失”；</li>
 *   <li>片元里做<b>闭式射线-圆锥解析求交</b>得到 {@code [tEnter, tExit]}，再取 5 个解析采样点
 *       做光程积分；没有任何逐像素 ray marching 循环、没有额外深度采样。</li>
 * </ul>
 *
 * <h2>逐扇区遮挡 / 玻璃染色查表</h2>
 * <p>每帧每盏灯把 {@link BeamOcclusion.Sector} 数据写进一张 <b>128 × 4 RGBA32F</b>
 * 纹理（整帧复用同一个 GL 纹理对象，绘制每盏灯前 {@code glTexSubImage2D}，~8KB）：</p>
 * <pre>
 *   y=0 : (cut, crossing0, crossing1, crossing2)      无交界面填 1e6
 *   y=1 : (color0.rgb, 1)                             玻璃前（纯白）
 *   y=2 : (color1.rgb, 1)                             穿过第 1 层玻璃后的染色
 *   y=3 : (color2.rgb, 1)                             穿过第 2 层玻璃后的染色
 * </pre>
 * <p>扇区编号严格复刻 {@link SearchlightCone#radials(Vector3f)}：{@code side = axis × up}、
 * {@code side2 = axis × side}，扇区 {@code i} 覆盖角度 {@code [(i-1), i]·(2π/N)}；
 * 片元用 {@code atan(dot(perp,uSide2), dot(perp,uSide))} 反算扇区号，再用整数
 * {@code texelFetch} 命中同一扇区，边界零偏移。</p>
 *
 * <h2>混合</h2>
 * <p>Screen Blend：{@code src*1 + dst*(1-src)}（{@code GL_ONE, GL_ONE_MINUS_SRC_COLOR}），
 * 片元输出 {@code vec4(outColor, 0.0)}，RGB 写掩码 {@code 0x7}。Beer-Lambert 透射曲线
 * {@code (1-exp(-radiance))*0.68} 保证最亮也只吃掉 68% 背光，石砖纹理 / 玻璃格线 / 星空
 * 始终清晰透出；双光束交叉自然提亮、没有发灰黑边。白光束用暖白→冷雾白的自然色温，
 * 穿过染色玻璃时保持原有鲜艳色相。</p>
 *
 * <p>本类不引用任何 Shaderpack 名称、不修改 Shaderpack 文件；阴影 pass 由
 * {@link IrisStageHooks} 双重判据严格跳过。</p>
 */
public final class IrisBeamRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcoo_lights");

    /** 单位圆锥侧面 + 封盖的分段数（固定 32；与遮挡射线的“光束精度”解耦）。 */
    private static final int CONE_SEGMENTS = 32;
    /** 每个顶点 3 个 float（局部单位锥坐标，位置由 uniform 变换到相机相对世界空间）。 */
    private static final int FLOATS_PER_VERTEX = 3;
    /** 单位圆锥顶点数：侧面 32×3 + 封盖 32×3。 */
    private static final int CONE_VERTEX_COUNT = CONE_SEGMENTS * 6;

    /** 扇区查表纹理尺寸（宽 × 高）与行布局。 */
    private static final int SECTOR_TEX_WIDTH = 128;
    private static final int SECTOR_TEX_HEIGHT = 4;
    private static final int SECTOR_ROW_CUT = 0;
    private static final int SECTOR_ROW_COLOR0 = 1;
    private static final int SECTOR_ROW_COLOR1 = 2;
    private static final int SECTOR_ROW_COLOR2 = 3;
    /** 无交界面时的哨兵值（与 Shader 里的 INF 一致）。 */
    private static final float NO_CROSSING = 1.0e6f;

    /** 光程积分采样点数（用户规格：5 点，解析算术，无循环采样深度）。 */
    private static final int SECTOR_SAMPLES = 5;
    /** 贴墙软交界宽度（格）。 */
    private static final float SOFT_DEPTH = 0.65F;
    /** 全局亮度强度；在实机上按 “100% / 45° / 100 格” 目视标定。 */
    private static final float INTENSITY = 0.55F;
    /** 网格渲染长度最多用到远平面的这个比例，避免远端封盖被 far plane 裁掉。 */
    private static final float FAR_PLANE_MARGIN = 0.92F;
    private static final float MIN_RENDER_LENGTH = 0.05F;

    private static final String VERTEX_SHADER = """
            #version 330 core
            layout(location = 0) in vec3 aPos;

            uniform mat4 uViewProj;
            uniform vec3 uApex;
            uniform vec3 uSideScaled;
            uniform vec3 uSide2Scaled;
            uniform vec3 uAxisScaled;

            out vec3 vCamRelPos;

            void main() {
                // 单位圆锥（顶点在原点，底面 z=1、半径 1）逐灯变换到“相机相对世界空间”。
                vec3 p = uApex + uSideScaled * aPos.x + uSide2Scaled * aPos.y + uAxisScaled * aPos.z;
                vCamRelPos = p;
                gl_Position = uViewProj * vec4(p, 1.0);
            }
            """;

    private static final String FRAGMENT_SHADER = """
            #version 330 core

            in vec3 vCamRelPos;
            out vec4 fragColor;

            uniform sampler2D uSceneDepth;
            uniform sampler2D uSectorTex;
            uniform vec2 uResolution;
            uniform int uReverseZ;
            uniform mat4 uInvProj;
            uniform vec3 uFogColor;
            uniform float uSoftDepth;
            uniform float uIntensity;

            uniform vec3 uApex;
            uniform vec3 uAxis;
            uniform vec3 uSide;
            uniform vec3 uSide2;
            uniform float uCosHalf;
            uniform float uTanHalf;
            uniform float uRange;
            uniform float uBeamStart;
            uniform float uBrightness;
            uniform int uSegments;

            const float TAU = 6.283185307179586;
            const float INF = 1.0e6;

            /** 同一个扇区在 128 宽查表纹理里的 texel 列（GLSL int 除法，与 Java 端完全一致）。 */
            int sectorTexel(int sector) {
                return clamp((sector * 128) / uSegments, 0, 127);
            }

            /**
             * 闭式射线-单叶圆锥求交。
             * 圆锥：apex + 轴向 a∈[0, coneLen]，半径 = tanHalf * a。
             * 返回 false = 射线完全不碰这个光锥（直接 discard）。
             */
            bool intersectCone(vec3 rd, out float tEnter, out float tExit) {
                float coneLen = max(uRange - uBeamStart, 0.001);
                vec3 co = -uApex;
                float dv = dot(rd, uAxis);
                float cov = dot(co, uAxis);
                float dco = dot(rd, co);
                float coco = dot(co, co);
                float cos2 = uCosHalf * uCosHalf;

                // ---- 两个轴向平面：axialFromApex ∈ [0, coneLen] ----
                // 射线距离 t 的上限必须是 +INF，而不是圆锥轴长 coneLen：
                // 否则相机距短射程灯超过 range 格时，整条光束会被错误裁掉。
                float s0 = 0.0;
                float s1 = INF;
                if (abs(dv) < 1.0e-6) {
                    if (cov < 0.0 || cov > coneLen) {
                        return false;
                    }
                } else {
                    float ta = -cov / dv;
                    float tb = (coneLen - cov) / dv;
                    s0 = max(s0, min(ta, tb));
                    s1 = min(s1, max(ta, tb));
                    if (s1 <= s0) {
                        return false;
                    }
                }

                // ---- 侧面二次方程：q(t) = a t² + 2 b t + c，q >= 0 表示在圆锥内部 ----
                float a = dv * dv - cos2;
                float b = dv * cov - dco * cos2;
                float c = cov * cov - coco * cos2;
                float disc = b * b - a * c;

                if (a > 1.0e-7) {
                    // 向上抛物线：内部 = 两根之外（取轴向平面夹紧后更长的一段）。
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
                    // disc <= 0：射线始终在双锥内部（例如沿轴方向），轴向平面决定区间。
                } else if (a < -1.0e-7) {
                    // 向下抛物线：内部 = 两根之间（从侧面穿入/穿出）。
                    if (disc <= 0.0) {
                        return false;
                    }
                    float sq = sqrt(disc);
                    float r0 = (-b - sq) / a;
                    float r1 = (-b + sq) / a;
                    s0 = max(s0, min(r0, r1));
                    s1 = min(s1, max(r0, r1));
                } else {
                    // 退化：射线平行于某条母线，按线性不等式处理。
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

                tEnter = s0;
                tExit = s1;
                return tExit > tEnter + 1.0e-4;
            }

            void main() {
                vec2 screenUv = gl_FragCoord.xy / uResolution;

                // ---- 真实场景欧氏距离（广角 FOV 下也精确，不做 z 差近似） ----
                float sceneDepth = texture(uSceneDepth, screenUv).r;
                vec2 ndcXY = screenUv * 2.0 - 1.0;
                float sceneNdcZ = (uReverseZ != 0)
                        ? (1.0 - sceneDepth) * 2.0 - 1.0
                        : sceneDepth * 2.0 - 1.0;
                vec4 sceneView = uInvProj * vec4(ndcXY, sceneNdcZ, 1.0);
                float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
                float tScene = 1.0e9;
                if (sceneView.w > 1.0e-6 && abs(sceneDepth - farValue) > 1.0e-7) {
                    tScene = length(sceneView.xyz / sceneView.w);
                }

                // ---- 闭式求交 ----
                vec3 rayDir = normalize(vCamRelPos);
                float tEnter;
                float tExit;
                if (!intersectCone(rayDir, tEnter, tExit)) {
                    discard;
                }
                tEnter = max(tEnter, 0.0);
                tExit = min(tExit, tScene);
                if (tExit <= tEnter) {
                    discard;
                }

                // ---- 扇区 cut 闭式夹紧（墙体 / 遮光玻璃 / depthtex1 里没有的遮挡）----
                // 只在区间中点取一次扇区：cut 用来截断整条光程，而不是逐采样点判决，
                // 因此不会像“逐点 cutMask”那样把墙沿量化成 5 圈同心洋葱环。
                float midT = 0.5 * (tEnter + tExit);
                vec3 midRel = midT * rayDir - uApex;
                float midAxialFromApex = dot(midRel, uAxis);
                vec3 midPerp = midRel - uAxis * midAxialFromApex;
                float midTheta = atan(dot(midPerp, uSide2), dot(midPerp, uSide));
                if (midTheta < 0.0) {
                    midTheta += TAU;
                }
                int midSector = int(ceil(midTheta * (float(uSegments) / TAU) - 1.0e-4));
                midSector = midSector % uSegments;
                float midCut = texelFetch(uSectorTex, ivec2(sectorTexel(midSector), 0), 0).r;
                // axisDot 的正负决定 tCut 是“出口”还是“入口”：
                // 迎面回望探照灯（axisDot < 0）时，cut 平面在相机后方，必须抬高 tEnter，
                // 而不能像旧代码那样压 tExit——否则会出现巨大半屏截断伪影。
                float axisDot = dot(rayDir, uAxis);
                float rayCov = dot(-uApex, uAxis);
                if (axisDot > 1.0e-6) {
                    float tCut = (midCut - uBeamStart - rayCov) / axisDot;
                    tExit = min(tExit, tCut);
                } else if (axisDot < -1.0e-6) {
                    float tCut = (midCut - uBeamStart - rayCov) / axisDot;
                    tEnter = max(tEnter, tCut);
                } else if (rayCov > midCut - uBeamStart) {
                    discard;
                }
                if (tExit <= tEnter) {
                    discard;
                }

                float dt = (tExit - tEnter) / 5.0;
                vec3 accum = vec3(0.0);

                // ---- 5 点解析光程积分（零额外纹理深度采样） ----
                for (int k = 0; k < 5; k++) {
                    float t = mix(tEnter, tExit, (float(k) + 0.5) / 5.0);
                    vec3 p = t * rayDir;
                    vec3 rel = p - uApex;
                    float axialFromApex = dot(rel, uAxis);
                    if (axialFromApex <= 0.0) {
                        continue;
                    }
                    float axial = axialFromApex + uBeamStart;
                    vec3 perp = rel - uAxis * axialFromApex;
                    float maxR = max(uTanHalf * axialFromApex, 1.0e-4);
                    float rNorm = length(perp) / maxR;
                    if (rNorm >= 1.0) {
                        continue;
                    }

                    // ---- 扇区查表：atan 反算扇区号，与 SearchlightCone.radials 同一套基 ----
                    float theta = atan(dot(perp, uSide2), dot(perp, uSide));
                    if (theta < 0.0) {
                        theta += TAU;
                    }
                    int sector = int(ceil(theta * (float(uSegments) / TAU) - 1.0e-4));
                    sector = sector % uSegments;

                    int tx = sectorTexel(sector);
                    vec4 cutRow = texelFetch(uSectorTex, ivec2(tx, 0), 0);
                    vec3 col0 = texelFetch(uSectorTex, ivec2(tx, 1), 0).rgb;
                    vec3 col1 = texelFetch(uSectorTex, ivec2(tx, 2), 0).rgb;
                    vec3 col2 = texelFetch(uSectorTex, ivec2(tx, 3), 0).rgb;

                    // 穿过玻璃后的染色：跨过交界面时 0.12 格软化，保持色相鲜艳。
                    float k0 = smoothstep(cutRow.g - 0.12, cutRow.g + 0.12, axial);
                    float k1 = smoothstep(cutRow.b - 0.12, cutRow.b + 0.12, axial);
                    float k2 = smoothstep(cutRow.a - 0.12, cutRow.a + 0.12, axial);
                    vec3 tint = mix(mix(col0, col1, k0), col2, max(k1, k2));

                    // ---- 自然色温：白光束不用死白，中心暖白、外缘冷雾白；染色玻璃保持鲜艳 ----
                    float tintPeak = max(max(tint.r, tint.g), tint.b);
                    float tintMin = min(min(tint.r, tint.g), tint.b);
                    float tintSat = (tintPeak - tintMin) / max(tintPeak, 1.0e-4);
                    vec3 warmWhite = vec3(1.0, 0.96, 0.87);
                    vec3 rimWhite = vec3(0.88, 0.93, 1.0);
                    vec3 naturalWhite = mix(warmWhite, rimWhite, smoothstep(0.0, 1.0, rNorm));
                    tint = mix(naturalWhite, tint, smoothstep(0.08, 0.40, tintSat));

                    // 径向核心-边缘柔和分布：中心亮芯、四周丝滑羽化到 0。
                    float radial = pow(max(0.0, 1.0 - rNorm * rNorm), 1.65);

                    // 轴向衰减按真实 range 归一化：range 改短/改长，比例完全匹配。
                    float u = clamp((axial - uBeamStart) / max(uRange - uBeamStart, 1.0), 0.0, 1.0);
                    float axialFalloff = smoothstep(0.0, 0.025, u) * pow(1.0 - u, 1.55);

                    float depthSoft = smoothstep(0.0, uSoftDepth, tScene - t);

                    // 局部截面通量归一化：光通量在灯口细颈处高度集中、向外随半径平方弥散。
                    // 不做这一步，穿透光程 dt 会随半径线性膨胀，造成“灯口暗、远处一团亮云”的倒挂。
                    float spreadNorm = 1.0 / max(0.85, 0.55 + maxR * 0.55);
                    accum += tint * radial * axialFalloff * depthSoft * dt * spreadNorm;
                }

                // ---- 亮度 / 张角 / 距离自适应归一化 ----
                // 光程 dt 随张角自然变长，用 tanHalf 做温和补偿；亮度仍是线性主控。
                float norm = max(0.45, uTanHalf * 2.5 + 0.35);
                vec3 radiance = accum * (uBrightness / norm) * uIntensity;

                // ---- 轻度融入雾色（只削弱低饱和度的灰光，染色玻璃保持鲜艳） ----
                float peak = max(max(radiance.r, radiance.g), radiance.b);
                float minc = min(min(radiance.r, radiance.g), radiance.b);
                float saturation = (peak - minc) / max(peak, 1.0e-4);
                radiance = mix(radiance, uFogColor * peak, 0.10 * (1.0 - saturation));

                // ---- 软肩压缩 + Screen Blend（防过曝死白） ----
                // Beer-Lambert 透射上限：最亮也只吃掉 68% 的背光，保证石砖纹理 / 玻璃格线 /
                // 夜空星星始终清晰透出，绝不糊成一片死白。
                vec3 outColor = (1.0 - exp(-radiance)) * 0.68;
                if (max(max(outColor.r, outColor.g), outColor.b) < 1.0e-4) {
                    discard;
                }
                fragColor = vec4(outColor, 0.0);
            }
            """;

    private int program = -1;
    private int vao = -1;
    private int vbo = -1;
    private int sectorTexture = -1;
    private boolean initialized;
    private boolean failed;

    // 顶点着色器 uniform
    private int uniformViewProj = -1;
    private int uniformApex = -1;
    private int uniformSideScaled = -1;
    private int uniformSide2Scaled = -1;
    private int uniformAxisScaled = -1;
    // 片元着色器 uniform
    private int uniformSceneDepth = -1;
    private int uniformSectorTex = -1;
    private int uniformResolution = -1;
    private int uniformReverseZ = -1;
    private int uniformInvProj = -1;
    private int uniformFogColor = -1;
    private int uniformSoftDepth = -1;
    private int uniformIntensity = -1;
    private int uniformAxis = -1;
    private int uniformSide = -1;
    private int uniformSide2 = -1;
    private int uniformCosHalf = -1;
    private int uniformTanHalf = -1;
    private int uniformRange = -1;
    private int uniformBeamStart = -1;
    private int uniformBrightness = -1;
    private int uniformSegments = -1;

    private final FloatBuffer matrixBuffer = BufferUtils.createFloatBuffer(16);
    private final FloatBuffer sectorBuffer =
            BufferUtils.createFloatBuffer(SECTOR_TEX_WIDTH * SECTOR_TEX_HEIGHT * 4);
    private final Vector3f fogColor = new Vector3f();

    private boolean preferSceneDepth;
    private boolean loggedFirstDraw;
    private boolean loggedDepthUnavailable;
    private boolean loggedFallbackProjection;
    private boolean loggedDepthFallback;
    private long frameCount;

    /** 初始化 GL program / 静态圆锥 VAO/VBO / 可复用扇区查表纹理；失败后本会话不再重试。 */
    public boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            int vertexShader = compileShader(GL20.GL_VERTEX_SHADER, "mcoo_beam.vsh", VERTEX_SHADER);
            int fragmentShader = compileShader(GL20.GL_FRAGMENT_SHADER, "mcoo_beam.fsh", FRAGMENT_SHADER);
            program = linkProgram("mcoo_beam", vertexShader, fragmentShader);

            uniformViewProj = GlStateManager._glGetUniformLocation(program, "uViewProj");
            uniformApex = GlStateManager._glGetUniformLocation(program, "uApex");
            uniformSideScaled = GlStateManager._glGetUniformLocation(program, "uSideScaled");
            uniformSide2Scaled = GlStateManager._glGetUniformLocation(program, "uSide2Scaled");
            uniformAxisScaled = GlStateManager._glGetUniformLocation(program, "uAxisScaled");

            uniformSceneDepth = GlStateManager._glGetUniformLocation(program, "uSceneDepth");
            uniformSectorTex = GlStateManager._glGetUniformLocation(program, "uSectorTex");
            uniformResolution = GlStateManager._glGetUniformLocation(program, "uResolution");
            uniformReverseZ = GlStateManager._glGetUniformLocation(program, "uReverseZ");
            uniformInvProj = GlStateManager._glGetUniformLocation(program, "uInvProj");
            uniformFogColor = GlStateManager._glGetUniformLocation(program, "uFogColor");
            uniformSoftDepth = GlStateManager._glGetUniformLocation(program, "uSoftDepth");
            uniformIntensity = GlStateManager._glGetUniformLocation(program, "uIntensity");
            uniformAxis = GlStateManager._glGetUniformLocation(program, "uAxis");
            uniformSide = GlStateManager._glGetUniformLocation(program, "uSide");
            uniformSide2 = GlStateManager._glGetUniformLocation(program, "uSide2");
            uniformCosHalf = GlStateManager._glGetUniformLocation(program, "uCosHalf");
            uniformTanHalf = GlStateManager._glGetUniformLocation(program, "uTanHalf");
            uniformRange = GlStateManager._glGetUniformLocation(program, "uRange");
            uniformBeamStart = GlStateManager._glGetUniformLocation(program, "uBeamStart");
            uniformBrightness = GlStateManager._glGetUniformLocation(program, "uBrightness");
            uniformSegments = GlStateManager._glGetUniformLocation(program, "uSegments");

            if (program <= 0) {
                throw new IllegalStateException("IrisBeamRenderer program 创建失败");
            }
            if (uniformViewProj < 0 || uniformApex < 0 || uniformSideScaled < 0
                    || uniformSide2Scaled < 0 || uniformAxisScaled < 0
                    || uniformSceneDepth < 0 || uniformSectorTex < 0 || uniformResolution < 0
                    || uniformReverseZ < 0 || uniformInvProj < 0 || uniformFogColor < 0
                    || uniformSoftDepth < 0 || uniformIntensity < 0
                    || uniformAxis < 0 || uniformSide < 0 || uniformSide2 < 0
                    || uniformCosHalf < 0 || uniformTanHalf < 0 || uniformRange < 0
                    || uniformBeamStart < 0 || uniformBrightness < 0 || uniformSegments < 0) {
                throw new IllegalStateException("IrisBeamRenderer shader uniform 缺失");
            }

            // ---- 静态单位圆锥：侧面 32 段 + 远端封盖，外法线 CCW ----
            FloatBuffer cone = buildUnitCone();
            int coneFloats = cone.remaining();
            vao = GlStateManager._glGenVertexArrays();
            vbo = GlStateManager._glGenBuffers();
            if (vao <= 0 || vbo <= 0) {
                throw new IllegalStateException("IrisBeamRenderer VAO/VBO 创建失败");
            }
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, cone, GL15.GL_STATIC_DRAW);
            GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false,
                    FLOATS_PER_VERTEX * Float.BYTES, 0L);
            GlStateManager._enableVertexAttribArray(0);
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);

            // ---- 唯一一张可复用的 128×4 RGBA32F 扇区查表纹理 ----
            sectorTexture = GlStateManager._genTexture();
            if (sectorTexture <= 0) {
                throw new IllegalStateException("IrisBeamRenderer 扇区查表纹理创建失败");
            }
            GlStateManager._activeTexture(GL13.GL_TEXTURE1);
            GlStateManager._bindTexture(sectorTexture);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA32F, SECTOR_TEX_WIDTH, SECTOR_TEX_HEIGHT,
                    0, GL11.GL_RGBA, GL11.GL_FLOAT, (FloatBuffer) null);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);

            initialized = true;
            LOGGER.info("[mcoo_lights] IrisBeamRenderer(Phase 2B): 单层真体积光锥程序编译完成 "
                            + "(program={}, vao={}, vbo={}, coneFloats={}, coneVertices={}, segments={}, "
                            + "sectorTex={}, {}x{} RGBA32F)",
                    program, vao, vbo, coneFloats, CONE_VERTEX_COUNT, CONE_SEGMENTS,
                    sectorTexture, SECTOR_TEX_WIDTH, SECTOR_TEX_HEIGHT);
            return true;
        } catch (Throwable throwable) {
            failed = true;
            LOGGER.error("[mcoo_lights] IrisBeamRenderer(Phase 2B): 初始化失败，Iris 光束停用", throwable);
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
            // 侧面：apex -> b_{i+1} -> b_i（外法线朝外，CCW）
            buffer.put(0.0F).put(0.0F).put(0.0F);
            buffer.put(cos[j]).put(sin[j]).put(1.0F);
            buffer.put(cos[i]).put(sin[i]).put(1.0F);
        }
        for (int i = 0; i < CONE_SEGMENTS; i++) {
            int j = (i + 1) % CONE_SEGMENTS;
            // 远端封盖：b_i -> b_{i+1} -> center（法线 +Z）
            buffer.put(cos[i]).put(sin[i]).put(1.0F);
            buffer.put(cos[j]).put(sin[j]).put(1.0F);
            buffer.put(0.0F).put(0.0F).put(1.0F);
        }
        buffer.flip();
        return buffer;
    }

    /** 在 final pass 之后绘制本帧全部光束。无候选时立即返回（零 GPU 开销）。 */
    public void render(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets) {
        List<IrisBeamCollector.BeamCandidate> candidates = IrisBeamCollector.candidates();
        if (candidates.isEmpty() || pipeline == null || renderTargets == null) {
            return;
        }
        if (!ensureInitialized()) {
            IrisBeamCollector.clear();
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.gameRenderer == null) {
            IrisBeamCollector.clear();
            return;
        }
        RenderTarget mainTarget = minecraft.gameRenderer.mainRenderTarget();
        Camera camera = minecraft.gameRenderer.mainCamera();
        if (mainTarget == null || camera == null) {
            IrisBeamCollector.clear();
            return;
        }
        int width = mainTarget.width;
        int height = mainTarget.height;
        if (width <= 0 || height <= 0) {
            IrisBeamCollector.clear();
            return;
        }
        RenderTargets targets = IrisPipelineAccess.renderTargets(pipeline);
        if (targets == null) {
            IrisBeamCollector.clear();
            return;
        }
        GpuTexture depthTexture = selectDepthTexture(targets);
        if (!(depthTexture instanceof GlTexture glDepth) || glDepth.glId() <= 0) {
            logDepthUnavailable("深度纹理不可用: " + IrisPipelineAccess.describeTexture(depthTexture));
            IrisBeamCollector.clear();
            return;
        }
        int depthId = glDepth.glId();
        String depthSource = depthTexture == targets.getDepthTextureNoTranslucents()
                ? "depthtex1(noTranslucents)" : "depthtex0(scene)";
        if ("depthtex0(scene)".equals(depthSource) && !loggedDepthFallback) {
            loggedDepthFallback = true;
            LOGGER.warn("[mcoo_lights] IrisBeamRenderer: depthtex1 不可用，遮挡采样退回 depthtex0");
        }

        Matrix4fc projection = IrisPipelineAccess.projection();
        boolean reverseZ = IrisPipelineAccess.reverseZ(pipeline);
        if (projection == null || !finite(projection)) {
            projection = fallbackProjection(camera, width, height);
            reverseZ = false;
            if (!loggedFallbackProjection) {
                loggedFallbackProjection = true;
                LOGGER.warn("[mcoo_lights] IrisBeamRenderer: Iris 捕获投影矩阵不可用，改用 Camera FOV 标准 Z 投影");
            }
        }
        Matrix4f inverseProjection;
        try {
            inverseProjection = new Matrix4f(projection).invert();
        } catch (Throwable throwable) {
            LOGGER.warn("[mcoo_lights] IrisBeamRenderer: 投影矩阵不可逆", throwable);
            IrisBeamCollector.clear();
            return;
        }
        Matrix4f viewRotation = camera.getViewRotationMatrix(new Matrix4f());
        Matrix4f viewProjection = new Matrix4f(projection).mul(viewRotation);
        float farPlane = farPlane(inverseProjection, reverseZ);

        Vec3 eye = camera.position();
        readFogColor(minecraft.level, fogColor);

        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        GlFramebuffer screenTarget = renderTargets.screenFramebuffer();
        if (screenTarget == null) {
            IrisBeamCollector.clear();
            return;
        }
        int drawnBeams = 0;
        int drawnVertices = 0;
        try {
            IrisPipelineAccess.forceBindFramebuffer(screenTarget);
            GlStateManager._viewport(0, 0, width, height);
            GlStateManager._disableScissorTest();

            // Iris 深度纹理 -> GL_TEXTURE0；先绑 0 绕过 GlStateManager 的绑定缓存。
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(depthId);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL30.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);

            // 扇区查表纹理 -> GL_TEXTURE1（整个 Pass 期间保持单位 1 为活动单位，
            // 这样 glTexSubImage2D 永远写这张纹理，不会误写深度纹理）。
            GlStateManager._activeTexture(GL13.GL_TEXTURE1);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(sectorTexture);

            beginBeamState();

            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glUseProgram(program);
            matrixBuffer.clear();
            viewProjection.get(matrixBuffer);
            GL20.glUniformMatrix4fv(uniformViewProj, false, matrixBuffer);
            matrixBuffer.clear();
            inverseProjection.get(matrixBuffer);
            GL20.glUniformMatrix4fv(uniformInvProj, false, matrixBuffer);
            GL20.glUniform1i(uniformSceneDepth, 0);
            GL20.glUniform1i(uniformSectorTex, 1);
            GL20.glUniform2f(uniformResolution, (float) width, (float) height);
            GL20.glUniform1i(uniformReverseZ, reverseZ ? 1 : 0);
            GL20.glUniform3f(uniformFogColor, fogColor.x, fogColor.y, fogColor.z);
            GL20.glUniform1f(uniformSoftDepth, SOFT_DEPTH);
            GL20.glUniform1f(uniformIntensity, INTENSITY);

            for (IrisBeamCollector.BeamCandidate candidate : candidates) {
                if (drawBeam(candidate, eye, farPlane)) {
                    drawnBeams++;
                    drawnVertices += CONE_VERTEX_COUNT;
                }
            }

            frameCount++;
            if (!loggedFirstDraw && drawnBeams > 0) {
                loggedFirstDraw = true;
                LOGGER.info("[mcoo_lights] Iris 单层真体积光锥 Pass 已激活：candidates={} drawnBeams={} "
                                + "vertices={} target=mainRenderTarget(fbo={}, color0={}, {}x{}) depthSource={} "
                                + "depthId={} reverseZ={} farPlane={} intensity={} softDepth={}",
                        candidates.size(), drawnBeams, drawnVertices, screenTarget.getId(),
                        screenTarget.getColorAttachment(0), width, height, depthSource, depthId,
                        reverseZ, farPlane, INTENSITY, SOFT_DEPTH);
            }
        } catch (Throwable throwable) {
            LOGGER.error("[mcoo_lights] Iris 光束 Pass 绘制失败（已捕获，不影响 HUD/GUI）", throwable);
        } finally {
            endBeamState();
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previousFramebuffer);
            IrisBeamCollector.clear();
        }
    }

    /** 画一盏灯：上传该灯的扇区查表 + 设置逐灯 uniform + 一次 drawArrays。 */
    private boolean drawBeam(IrisBeamCollector.BeamCandidate candidate, Vec3 eye, float farPlane) {
        float brightness = candidate.config().brightness() / 100.0F;
        if (!(brightness > 0.0F) || Float.isNaN(brightness)) {
            return false;
        }
        Vector3f axis = new Vector3f(candidate.beam().direction()).normalize();
        // 与 SearchlightCone.radials 完全一致的正交基：side = axis × up，side2 = axis × side。
        Vector3f up = Math.abs(axis.y) > 0.9F
                ? new Vector3f(1.0F, 0.0F, 0.0F) : new Vector3f(0.0F, 1.0F, 0.0F);
        Vector3f side = new Vector3f(axis).cross(up).normalize();
        Vector3f side2 = new Vector3f(axis).cross(side).normalize();

        float range = candidate.config().range();
        float tanHalf = (float) Math.tan(Math.toRadians(candidate.config().angleDeg() * 0.5F));
        if (!(tanHalf > 0.0F) || !Float.isFinite(tanHalf)) {
            return false;
        }
        float cosHalf = (float) (1.0 / Math.sqrt(1.0 + (double) tanHalf * tanHalf));

        BeamOcclusion.Sector[] sectors = candidate.sectors();
        int segments = sectors != null && sectors.length > 0
                ? sectors.length : SearchlightCone.segments();
        if (segments <= 0) {
            return false;
        }
        float maxCut = 0.0F;
        if (sectors != null) {
            for (BeamOcclusion.Sector sector : sectors) {
                if (sector != null && sector.length() > maxCut) {
                    maxCut = sector.length();
                }
            }
        } else {
            maxCut = range;
        }
        // 网格从 apex（origin + axis*BEAM_START）量起，所以要多算 0.5 格；
        // 再夹到 far plane 的 92%，避免远端封盖被裁掉。
        float renderLength = Math.max(maxCut - SearchlightCone.BEAM_START, MIN_RENDER_LENGTH);
        renderLength = Math.min(renderLength, farPlane * FAR_PLANE_MARGIN);

        double originX = candidate.x() + candidate.beam().origin().x() - eye.x;
        double originY = candidate.y() + candidate.beam().origin().y() - eye.y;
        double originZ = candidate.z() + candidate.beam().origin().z() - eye.z;
        Vector3f apex = new Vector3f((float) originX, (float) originY, (float) originZ)
                .fma(SearchlightCone.BEAM_START, axis);

        float radiusScale = tanHalf * renderLength;
        Vector3f sideScaled = new Vector3f(side).mul(radiusScale);
        Vector3f side2Scaled = new Vector3f(side2).mul(radiusScale);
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
        GL20.glUniform1f(uniformRange, range);
        GL20.glUniform1f(uniformBeamStart, SearchlightCone.BEAM_START);
        GL20.glUniform1f(uniformBrightness, brightness);
        GL20.glUniform1i(uniformSegments, segments);

        uploadSectorTexture(sectors, segments, range);
        GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, CONE_VERTEX_COUNT);
        return true;
    }

    /**
     * 把一盏灯的扇区数据写进 128×4 RGBA32F 纹理（整帧复用同一个纹理对象）。
     * 每个 sector 精确落在 {@code sector*128/segments} 这个 texel 上，Shader 用整数除法命中。
     */
    private void uploadSectorTexture(BeamOcclusion.Sector[] sectors, int segments, float range) {
        sectorBuffer.clear();
        // 先把整行按“texel 所属扇区”铺满，保证任何未命中的 texel 也是合理值；
        // 再把 Shader 真正会 fetch 的 texel 精确写一遍。
        for (int y = 0; y < SECTOR_TEX_HEIGHT; y++) {
            for (int x = 0; x < SECTOR_TEX_WIDTH; x++) {
                int sector = Math.min(segments - 1, (int) ((long) x * segments / SECTOR_TEX_WIDTH));
                writeSectorTexel(sectors, range, x, y, sector);
            }
        }
        for (int sector = 0; sector < segments; sector++) {
            int x = sector * SECTOR_TEX_WIDTH / segments;
            for (int y = 0; y < SECTOR_TEX_HEIGHT; y++) {
                writeSectorTexel(sectors, range, x, y, sector);
            }
        }
        // 绝对 put 不会移动 position：先把 position 推到最后再 flip，才是完整的一整块数据。
        sectorBuffer.position(sectorBuffer.capacity());
        sectorBuffer.flip();
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, SECTOR_TEX_WIDTH, SECTOR_TEX_HEIGHT,
                GL11.GL_RGBA, GL11.GL_FLOAT, sectorBuffer);
    }

    private void writeSectorTexel(BeamOcclusion.Sector[] sectors, float range, int x, int y, int sector) {
        float cut = range;
        float c0 = NO_CROSSING;
        float c1 = NO_CROSSING;
        float c2 = NO_CROSSING;
        int rgb0 = BeamOcclusion.WHITE;
        int rgb1 = BeamOcclusion.WHITE;
        int rgb2 = BeamOcclusion.WHITE;
        if (sectors != null && sector >= 0 && sector < sectors.length && sectors[sector] != null) {
            BeamOcclusion.Sector data = sectors[sector];
            cut = data.length();
            float[] crossings = data.crossings();
            int[] colors = data.colors();
            if (crossings != null) {
                if (crossings.length > 0) {
                    c0 = crossings[0];
                }
                if (crossings.length > 1) {
                    c1 = crossings[1];
                }
                if (crossings.length > 2) {
                    c2 = crossings[2];
                }
            }
            if (colors != null && colors.length > 0) {
                rgb0 = colors[0];
                rgb1 = colors.length > 1 ? colors[1] : colors[0];
                rgb2 = colors.length > 2 ? colors[2] : rgb1;
            }
        }
        int offset = (y * SECTOR_TEX_WIDTH + x) * 4;
        switch (y) {
            case SECTOR_ROW_CUT -> {
                sectorBuffer.put(offset, cut);
                sectorBuffer.put(offset + 1, c0);
                sectorBuffer.put(offset + 2, c1);
                sectorBuffer.put(offset + 3, c2);
            }
            case SECTOR_ROW_COLOR0 -> putColor(offset, rgb0);
            case SECTOR_ROW_COLOR1 -> putColor(offset, rgb1);
            default -> putColor(offset, rgb2);
        }
    }

    private void putColor(int offset, int rgb) {
        sectorBuffer.put(offset, ((rgb >> 16) & 0xFF) / 255.0F);
        sectorBuffer.put(offset + 1, ((rgb >> 8) & 0xFF) / 255.0F);
        sectorBuffer.put(offset + 2, (rgb & 0xFF) / 255.0F);
        sectorBuffer.put(offset + 3, 1.0F);
    }

    private GpuTexture selectDepthTexture(RenderTargets targets) {
        if (!preferSceneDepth) {
            GpuTexture noTranslucents = targets.getDepthTextureNoTranslucents();
            if (noTranslucents != null && !noTranslucents.isClosed()) {
                return noTranslucents;
            }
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
            // 维度没有属性 / API 变动：使用安全回退色。
        }
    }

    private void logDepthUnavailable(String reason) {
        if (loggedDepthUnavailable) {
            return;
        }
        loggedDepthUnavailable = true;
        LOGGER.warn("[mcoo_lights] IrisBeamRenderer: 无法取得深度纹理，跳过光束绘制：{}", reason);
    }

    /** 从逆投影反推远平面距离（标准 Z 取 NDC +1，Reverse-Z 取 NDC -1）；无限远投影安全回退。 */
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
            // 落到下面的安全值。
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
            throw new IllegalStateException(label + " 编译失败: " + log);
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
            throw new IllegalStateException(label + " 链接失败: " + log);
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
        GlStateManager._colorMask(0, 0x7); // 只写 RGB，不破坏场景 alpha
        GlStateManager._enableCull();
        // 只画背面：凸锥体保证每个被覆盖像素恰好命中一次（含相机走进光束内部）。
        GL11.glCullFace(GL11.GL_FRONT);
        GlStateManager._disableDepthTest();
        GlStateManager._depthMask(false);
        GlStateManager._enableBlend(0);
        // Screen Blend：src + dst*(1-src)，天然防过曝死白。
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
                // GL 上下文可能已经销毁
            }
            program = -1;
        }
        if (sectorTexture != -1) {
            try {
                GlStateManager._deleteTexture(sectorTexture);
            } catch (Throwable ignored) {
                // GL 上下文可能已经销毁
            }
            sectorTexture = -1;
        }
        if (vbo != -1) {
            try {
                GlStateManager._glDeleteBuffers(vbo);
            } catch (Throwable ignored) {
                // GL 上下文可能已经销毁
            }
            vbo = -1;
        }
        if (vao != -1) {
            try {
                GL30.glDeleteVertexArrays(vao);
            } catch (Throwable ignored) {
                // GL 上下文可能已经销毁
            }
            vao = -1;
        }
        uniformViewProj = -1;
        uniformApex = -1;
        uniformSideScaled = -1;
        uniformSide2Scaled = -1;
        uniformAxisScaled = -1;
        uniformSceneDepth = -1;
        uniformSectorTex = -1;
        uniformResolution = -1;
        uniformReverseZ = -1;
        uniformInvProj = -1;
        uniformFogColor = -1;
        uniformSoftDepth = -1;
        uniformIntensity = -1;
        uniformAxis = -1;
        uniformSide = -1;
        uniformSide2 = -1;
        uniformCosHalf = -1;
        uniformTanHalf = -1;
        uniformRange = -1;
        uniformBeamStart = -1;
        uniformBrightness = -1;
        uniformSegments = -1;
        preferSceneDepth = false;
        loggedFirstDraw = false;
        loggedDepthUnavailable = false;
        loggedFallbackProjection = false;
        loggedDepthFallback = false;
        frameCount = 0;
        initialized = false;
        failed = false;
        IrisBeamCollector.clear();
    }
}
