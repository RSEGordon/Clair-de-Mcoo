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
 * 电影级 GPU 飞机翼尖涡流丝带渲染器（OpenGL 3.3 Core，零 shaderpack 依赖）。
 *
 * <p>在 {@code IrisStageHooks#onAfterFinalPass} 中执行，写入
 * {@code mainRenderTarget().getColorTexture()} 并采样 Iris {@code depthtex1} 做柔和深度融合：</p>
 * <ul>
 *   <li>连续面向相机的 3D 翼尖轨迹丝带（无烟花粒子 20Hz 断档）；</li>
 *   <li>双层气动水汽结构：翼尖紧致螺旋涡核 + 随年龄自然扩张的 3 阶 FBM 湍流凝结水雾；</li>
 *   <li>尾部由湍流噪声自然撕裂成絮状烟丝消散；</li>
 *   <li>随昼夜 / 黄昏自动呈现洁白 / 金橙逆光 / 月光银蓝大气色温。</li>
 * </ul>
 */
public final class IrisWingtipTrailRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcoo_light_iris_addon");

    /** 每顶点 9 个 float：pos(3) + arcLen(1) + side(1) + ageNorm(1) + intensity(1) + tipDist(1) + seed(1)。 */
    private static final int FLOATS_PER_VERTEX = 9;
    private static final int INITIAL_VERTEX_CAPACITY = 4096;

    private static final String VERTEX_SHADER = """
            #version 330 core
            layout(location = 0) in vec3 aCamRelPos;
            layout(location = 1) in vec4 aTrailA; // x=arcLen, y=side(-1..+1), z=ageNorm(0..1), w=intensity
            layout(location = 2) in vec2 aTrailB; // x=distFromTip, y=seed

            uniform mat4 uViewProj;

            out vec3 vCamRelPos;
            out float vArcLen;
            out float vSide;
            out float vAge;
            out float vIntensity;
            out float vTipDist;
            out float vSeed;

            void main() {
                vCamRelPos = aCamRelPos;
                vArcLen = aTrailA.x;
                vSide = aTrailA.y;
                vAge = aTrailA.z;
                vIntensity = aTrailA.w;
                vTipDist = aTrailB.x;
                vSeed = aTrailB.y;
                gl_Position = uViewProj * vec4(aCamRelPos, 1.0);
            }
            """;

    private static final String FRAGMENT_SHADER = """
            #version 330 core
            in vec3 vCamRelPos;
            in float vArcLen;
            in float vSide;
            in float vAge;
            in float vIntensity;
            in float vTipDist;
            in float vSeed;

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

            float fbm(vec2 p) {
                float v = 0.0;
                float amp = 0.55;
                for (int i = 0; i < 3; i++) {
                    v += amp * vnoise(p);
                    p = p * 2.07 + vec2(13.7, 7.3);
                    amp *= 0.5;
                }
                return v;
            }

            void main() {
                float age = clamp(vAge, 0.0, 1.0);
                float absSide = abs(vSide);
                if (absSide >= 1.0) {
                    discard;
                }

                // 精确欧氏深度软融合（depthtex1），擦过机翼、山体与建筑边缘自然羽化。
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
                float depthSoft = smoothstep(0.0, 0.55, tScene - tFrag);

                // ---- 气动涡核 + 螺旋旋转 + 湍流凝结水汽 ----
                // 螺旋绕轴扭转（翼尖附近清晰可见的细丝涡核）
                float swirlFreq = 1.65;
                float spiralOffset = sin(vArcLen * swirlFreq - uTime * 3.5 + vSeed) * (0.12 + 0.16 * age);
                float coreDist = abs(vSide - spiralOffset);

                // 3 阶 FBM 湍流噪声（随年龄逐步增强，把尾部自然撕成丝状水雾）
                vec2 noiseUv = vec2(vArcLen * 0.42 - uTime * 0.25 + vSeed, vSide * 2.1 + vSeed * 0.37);
                float turb = fbm(noiseUv);
                float fine = vnoise(vec2(vArcLen * 1.35 + vSeed * 2.1, vSide * 4.5 - uTime * 0.8));

                // 1) 紧致涡核：从翼尖剥离的高压凝结细丝，越往后越松散
                float coreSharpness = mix(10.5, 3.2, pow(age, 0.75));
                float core = exp(-coreDist * coreDist * coreSharpness) * (1.0 - 0.55 * age);

                // 2) 外层扩散水雾：随年龄变宽，边缘叠加湍流絮状侵蚀
                float edgeMask = pow(max(0.0, 1.0 - absSide * absSide), 1.35);
                float wispMask = smoothstep(0.18 + 0.42 * age, 0.86, turb * 0.72 + fine * 0.28 + 0.36 * (1.0 - age));
                float sheath = edgeMask * wispMask * (0.55 + 0.45 * smoothstep(0.0, 0.22, age));

                // 起头平滑从翼尖浮现（避免生硬齐头切边），尾部自然衰减
                float headFade = smoothstep(0.0, 0.38, vTipDist);
                float tailFade = pow(1.0 - age, 1.30);

                float density = (core * 0.85 + sheath * 0.65) * headFade * tailFade * vIntensity * uIntensityScale;
                float alpha = clamp(density * 0.62, 0.0, 0.82) * depthSoft;
                if (alpha < 0.003) {
                    discard;
                }

                // 涡核略亮、外雾柔和过渡；受昼夜/黄昏大气色温着色
                vec3 color = mix(uVaporColor, uCoreTint, clamp(core * 0.75 + 0.15 * (1.0 - age), 0.0, 1.0));
                color *= (0.90 + 0.18 * turb);
                fragColor = vec4(color, alpha);
            }
            """;

    private int program = -1;
    private int vao = -1;
    private int vbo = -1;
    private int uniformViewProj = -1;
    private int uniformSceneDepth = -1;
    private int uniformInvProj = -1;
    private int uniformInvView = -1;
    private int uniformResolution = -1;
    private int uniformReverseZ = -1;
    private int uniformTime = -1;
    private int uniformIntensityScale = -1;
    private int uniformVaporColor = -1;
    private int uniformCoreTint = -1;

    private FloatBuffer vertexBuffer = BufferUtils.createFloatBuffer(INITIAL_VERTEX_CAPACITY * FLOATS_PER_VERTEX);
    private final List<IrisWingtipTrailCollector.TrailSample> scratchSamples = new ArrayList<>(256);
    private final Matrix4f matrixScratch = new Matrix4f();
    private final FloatBuffer matrixBuffer = BufferUtils.createFloatBuffer(16);
    private boolean initialized;
    private boolean failed;
    private boolean loggedFirstDraw;

    private boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            int vs = GlShaders.compile(GL20.GL_VERTEX_SHADER, "mcoo_wingtip_trail.vsh", VERTEX_SHADER);
            int fs = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "mcoo_wingtip_trail.fsh", FRAGMENT_SHADER);
            program = GlShaders.link("mcoo_wingtip_trail", vs, fs);
            uniformViewProj = GlStateManager._glGetUniformLocation(program, "uViewProj");
            uniformSceneDepth = GlStateManager._glGetUniformLocation(program, "uSceneDepth");
            uniformInvProj = GlStateManager._glGetUniformLocation(program, "uInvProj");
            uniformInvView = GlStateManager._glGetUniformLocation(program, "uInvView");
            uniformResolution = GlStateManager._glGetUniformLocation(program, "uResolution");
            uniformReverseZ = GlStateManager._glGetUniformLocation(program, "uReverseZ");
            uniformTime = GlStateManager._glGetUniformLocation(program, "uTime");
            uniformIntensityScale = GlStateManager._glGetUniformLocation(program, "uIntensityScale");
            uniformVaporColor = GlStateManager._glGetUniformLocation(program, "uVaporColor");
            uniformCoreTint = GlStateManager._glGetUniformLocation(program, "uCoreTint");

            vao = GlStateManager._glGenVertexArrays();
            vbo = GlStateManager._glGenBuffers();
            if (program <= 0 || vao <= 0 || vbo <= 0 || uniformViewProj < 0 || uniformSceneDepth < 0) {
                throw new IllegalStateException("翼尖涡流程序/VAO/VBO 创建失败");
            }
            int stride = FLOATS_PER_VERTEX * Float.BYTES;
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false, stride, 0L);
            GlStateManager._enableVertexAttribArray(0);
            GlStateManager._vertexAttribPointer(1, 4, GL11.GL_FLOAT, false, stride, 3L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(1);
            GlStateManager._vertexAttribPointer(2, 2, GL11.GL_FLOAT, false, stride, 7L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(2);
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            initialized = true;
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("[mcoo_light_iris_addon] 翼尖涡流渲染器初始化失败", throwable);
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
        int vertexCount = buildRibbonMesh(eye, nowSec);
        if (vertexCount < 3) {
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
        Vector3f coreTint = new Vector3f();
        computeAtmosphericColors(minecraft.level, vaporColor, coreTint);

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
            GlStateManager._disableCull();
            GlStateManager._enableBlend(0);
            GlStateManager._blendFuncSeparate(
                    GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA,
                    GL11.GL_ZERO, GL11.GL_ONE);

            GlStateManager._glUseProgram(program);
            matrixBuffer.clear();
            matrixScratch.get(matrixBuffer);
            GL20.glUniformMatrix4fv(uniformViewProj, false, matrixBuffer);
            matrixBuffer.clear();
            invProj.get(matrixBuffer);
            GL20.glUniformMatrix4fv(uniformInvProj, false, matrixBuffer);
            matrixBuffer.clear();
            invView.get(matrixBuffer);
            GL20.glUniformMatrix4fv(uniformInvView, false, matrixBuffer);
            GL20.glUniform1i(uniformSceneDepth, 0);
            GL20.glUniform2f(uniformResolution, (float) width, (float) height);
            GL20.glUniform1i(uniformReverseZ, reverseZ ? 1 : 0);
            GL20.glUniform1f(uniformTime, (float) (nowSec % 3600.0D));
            GL20.glUniform1f(uniformIntensityScale, IrisAddonConfig.flymeTrailIntensity());
            GL20.glUniform3f(uniformVaporColor, vaporColor.x, vaporColor.y, vaporColor.z);
            GL20.glUniform3f(uniformCoreTint, coreTint.x, coreTint.y, coreTint.z);

            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, vertexBuffer, GL15.GL_STREAM_DRAW);
            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, vertexCount);

            if (!loggedFirstDraw) {
                loggedFirstDraw = true;
                LOGGER.info("[mcoo_light_iris_addon] 飞机翼尖涡流 GPU 丝带 Pass 已激活：ribbons={} vertices={} "
                                + "intensity={} width={} length={}",
                        IrisWingtipTrailCollector.ribbons().size(), vertexCount,
                        IrisAddonConfig.flymeTrailIntensity(),
                        IrisAddonConfig.flymeTrailWidth(),
                        IrisAddonConfig.flymeTrailLength());
            }
        } catch (Throwable throwable) {
            LOGGER.error("[mcoo_light_iris_addon] 飞机翼尖涡流绘制失败（已捕获）", throwable);
        } finally {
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

    /** 把所有活跃翼尖丝带展开成面向相机的连续三角形带。 */
    private int buildRibbonMesh(Vec3 eye, double nowSec) {
        vertexBuffer.clear();
        int vertices = 0;
        float widthScale = IrisAddonConfig.flymeTrailWidth();

        Vector3f tangent = new Vector3f();
        Vector3f viewDir = new Vector3f();
        Vector3f sidePrev = new Vector3f();
        Vector3f sideCurr = new Vector3f();
        Vector3f pPrev = new Vector3f();
        Vector3f pCurr = new Vector3f();

        for (IrisWingtipTrailCollector.TrailRibbon ribbon : IrisWingtipTrailCollector.ribbons()) {
            if (ribbon.samples.size() < 2) {
                continue;
            }
            scratchSamples.clear();
            scratchSamples.addAll(ribbon.samples);
            int n = scratchSamples.size();
            float headArc = scratchSamples.get(n - 1).arcLength;

            for (int i = 0; i < n - 1; i++) {
                IrisWingtipTrailCollector.TrailSample s0 = scratchSamples.get(i);
                IrisWingtipTrailCollector.TrailSample s1 = scratchSamples.get(i + 1);
                if (s0.segmentId != s1.segmentId) {
                    continue;
                }
                float ageSec0 = (float) Math.max(0.0D, nowSec - s0.birthTimeSec);
                float ageSec1 = (float) Math.max(0.0D, nowSec - s1.birthTimeSec);
                float age0 = Math.min(1.0F, ageSec0 / Math.max(0.05F, s0.lifetimeSec));
                float age1 = Math.min(1.0F, ageSec1 / Math.max(0.05F, s1.lifetimeSec));
                if (age0 >= 1.0F && age1 >= 1.0F) {
                    continue;
                }

                // 轻微尾流下洗（真实机翼涡旋会缓慢下沉约 0.22 格/秒）
                pPrev.set(
                        (float) (s0.x - eye.x),
                        (float) (s0.y - eye.y - 0.22D * ageSec0),
                        (float) (s0.z - eye.z));
                pCurr.set(
                        (float) (s1.x - eye.x),
                        (float) (s1.y - eye.y - 0.22D * ageSec1),
                        (float) (s1.z - eye.z));

                // 用前后平滑切线避免转弯时丝带拐角出现裂缝
                computeTangent(scratchSamples, i, eye, nowSec, tangent);
                computeSide(pPrev, tangent, viewDir, sidePrev);
                computeTangent(scratchSamples, i + 1, eye, nowSec, tangent);
                computeSide(pCurr, tangent, viewDir, sideCurr);
                if (sidePrev.dot(sideCurr) < 0.0F) {
                    sideCurr.negate();
                }

                float halfW0 = s0.baseRadius * (1.0F + 3.4F * (float) Math.pow(age0, 0.82D)) * widthScale;
                float halfW1 = s1.baseRadius * (1.0F + 3.4F * (float) Math.pow(age1, 0.82D)) * widthScale;
                float distTip0 = Math.max(0.0F, headArc - s0.arcLength);
                float distTip1 = Math.max(0.0F, headArc - s1.arcLength);

                ensureCapacity(vertices + 6);
                // Quad = 2 triangles: (0L, 0R, 1R) + (0L, 1R, 1L)
                putVertex(pPrev.x - sidePrev.x * halfW0, pPrev.y - sidePrev.y * halfW0, pPrev.z - sidePrev.z * halfW0,
                        s0.arcLength, -1.0F, age0, s0.intensity, distTip0, ribbon.seed);
                putVertex(pPrev.x + sidePrev.x * halfW0, pPrev.y + sidePrev.y * halfW0, pPrev.z + sidePrev.z * halfW0,
                        s0.arcLength, +1.0F, age0, s0.intensity, distTip0, ribbon.seed);
                putVertex(pCurr.x + sideCurr.x * halfW1, pCurr.y + sideCurr.y * halfW1, pCurr.z + sideCurr.z * halfW1,
                        s1.arcLength, +1.0F, age1, s1.intensity, distTip1, ribbon.seed);

                putVertex(pPrev.x - sidePrev.x * halfW0, pPrev.y - sidePrev.y * halfW0, pPrev.z - sidePrev.z * halfW0,
                        s0.arcLength, -1.0F, age0, s0.intensity, distTip0, ribbon.seed);
                putVertex(pCurr.x + sideCurr.x * halfW1, pCurr.y + sideCurr.y * halfW1, pCurr.z + sideCurr.z * halfW1,
                        s1.arcLength, +1.0F, age1, s1.intensity, distTip1, ribbon.seed);
                putVertex(pCurr.x - sideCurr.x * halfW1, pCurr.y - sideCurr.y * halfW1, pCurr.z - sideCurr.z * halfW1,
                        s1.arcLength, -1.0F, age1, s1.intensity, distTip1, ribbon.seed);
                vertices += 6;
            }
        }
        vertexBuffer.flip();
        return vertices;
    }

    private static void computeTangent(List<IrisWingtipTrailCollector.TrailSample> list, int idx,
                                       Vec3 eye, double nowSec, Vector3f out) {
        IrisWingtipTrailCollector.TrailSample cur = list.get(idx);
        IrisWingtipTrailCollector.TrailSample prev = (idx > 0 && list.get(idx - 1).segmentId == cur.segmentId)
                ? list.get(idx - 1) : cur;
        IrisWingtipTrailCollector.TrailSample next = (idx + 1 < list.size() && list.get(idx + 1).segmentId == cur.segmentId)
                ? list.get(idx + 1) : cur;
        double agePrev = Math.max(0.0D, nowSec - prev.birthTimeSec);
        double ageNext = Math.max(0.0D, nowSec - next.birthTimeSec);
        out.set(
                (float) (next.x - prev.x),
                (float) ((next.y - 0.22D * ageNext) - (prev.y - 0.22D * agePrev)),
                (float) (next.z - prev.z));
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

    private void ensureCapacity(int requiredVertices) {
        int requiredFloats = requiredVertices * FLOATS_PER_VERTEX;
        if (vertexBuffer.capacity() >= requiredFloats) {
            return;
        }
        int newCapacity = Math.max(requiredFloats, vertexBuffer.capacity() * 2);
        FloatBuffer grown = BufferUtils.createFloatBuffer(newCapacity);
        vertexBuffer.flip();
        grown.put(vertexBuffer);
        vertexBuffer = grown;
    }

    private void putVertex(float x, float y, float z, float arcLen, float side,
                           float ageNorm, float intensity, float tipDist, float seed) {
        vertexBuffer.put(x).put(y).put(z)
                .put(arcLen).put(side).put(ageNorm).put(intensity)
                .put(tipDist).put(seed);
    }

    /** 根据当前天色/昼夜平滑计算翼尖水汽大气色温（白天洁白、黄昏金橙、夜晚月光银蓝）。 */
    private static void computeAtmosphericColors(ClientLevel level, Vector3f vaporOut, Vector3f coreOut) {
        int skyDarken = level != null ? level.getSkyDarken() : 0;
        float night = Math.max(0.0F, Math.min(1.0F, skyDarken / 11.0F));
        // 日出日落过渡带（skyDarken 在 3..7 附近）添入柔和暖金逆光
        float sunset = Math.max(0.0F, 1.0F - Math.abs(night - 0.45F) / 0.35F);

        // 日间云白 -> 夜间月光银蓝
        float vr = 0.96F * (1.0F - night) + 0.54F * night;
        float vg = 0.97F * (1.0F - night) + 0.62F * night;
        float vb = 1.00F * (1.0F - night) + 0.78F * night;
        // 叠加上黄昏暖橙
        vr = Math.min(1.0F, vr + sunset * 0.14F);
        vg = Math.min(1.0F, vg + sunset * 0.02F);
        vb = Math.max(0.35F, vb - sunset * 0.14F);
        vaporOut.set(vr, vg, vb);

        float cr = Math.min(1.0F, vr * 1.05F + 0.04F);
        float cg = Math.min(1.0F, vg * 1.05F + 0.04F);
        float cb = Math.min(1.0F, vb * 1.05F + 0.05F);
        coreOut.set(cr, cg, cb);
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
                GlStateManager._glDeleteVertexArrays(vao);
            } catch (Throwable ignored) {
                // GL context may already be gone.
            }
            vao = -1;
        }
        initialized = false;
        failed = false;
        loggedFirstDraw = false;
        IrisWingtipTrailCollector.clear();
    }
}
