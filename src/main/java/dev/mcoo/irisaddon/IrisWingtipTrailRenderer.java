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
 * 电影级 GPU 飞机翼尖涡流 → 膨胀尾迹云丝带渲染器（OpenGL 3.3 Core，零 shaderpack 依赖）。
 *
 * <p>三段式真实气动演化（沿每条翼尖轨迹平滑连续过渡）：</p>
 * <ol>
 *   <li><b>翼尖螺旋涡核（age 0.00 → 0.12）</b>：从翼尖剥离的紧致高速旋转凝结细丝；</li>
 *   <li><b>涡旋卷起与 Crow 不稳定性（age 0.12 → 0.35）</b>：半径持续膨胀并伴随真实双涡微幅波浪摆动与下洗；</li>
 *   <li><b>3D 自阴影膨胀尾迹云（age 0.35 → 1.00）</b>：团状翻涌的积云/卷云质感（billow FBM + 顶面日照高光 / 底面天空冷阴影），
 *       尾部由湍流自然撕裂成离散云絮消散在天空中。</li>
 * </ol>
 */
public final class IrisWingtipTrailRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcoo_light_iris_addon");

    /** 每顶点 10 个 float：pos(3) + arcLen/side/age/intensity(4) + tipDist/seed/halfW(3)。 */
    private static final int FLOATS_PER_VERTEX = 10;
    private static final int INITIAL_VERTEX_CAPACITY = 8192;

    private static final String VERTEX_SHADER = """
            #version 330 core
            layout(location = 0) in vec3 aCamRelPos;
            layout(location = 1) in vec4 aTrailA; // x=arcLen, y=side(-1..+1), z=ageNorm(0..1), w=intensity
            layout(location = 2) in vec3 aTrailB; // x=distFromTip, y=seed, z=halfWidthBlocks

            uniform mat4 uViewProj;

            out vec3 vCamRelPos;
            out float vArcLen;
            out float vSide;
            out float vAge;
            out float vIntensity;
            out float vTipDist;
            out float vSeed;
            out float vHalfW;

            void main() {
                vCamRelPos = aCamRelPos;
                vArcLen = aTrailA.x;
                vSide = aTrailA.y;
                vAge = aTrailA.z;
                vIntensity = aTrailA.w;
                vTipDist = aTrailB.x;
                vSeed = aTrailB.y;
                vHalfW = aTrailB.z;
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
            in float vHalfW;

            out vec4 fragColor;

            uniform sampler2D uSceneDepth;
            uniform mat4 uInvProj;
            uniform mat4 uInvView;
            uniform vec2 uResolution;
            uniform int uReverseZ;
            uniform float uTime;
            uniform float uIntensityScale;
            uniform float uContrailAmount;
            uniform vec3 uVaporColor;
            uniform vec3 uCoreTint;
            uniform vec3 uShadowColor;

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

            /** 标准 3 阶 FBM 湍流（适合丝状涡流与边缘侵蚀）。 */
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

            /**
             * 翻涌积云/尾迹云 Billow FBM（圆润团状云朵轮廓，告别平直胶带感）。
             * 1 - |2n - 1| 的平滑版本形成蓬松饱满的云团鼓包。
             */
            float billowCloud(vec2 p) {
                float v = 0.0;
                float amp = 0.52;
                float norm = 0.0;
                for (int i = 0; i < 4; i++) {
                    float n = vnoise(p);
                    float puff = 1.0 - abs(n * 2.0 - 1.0);
                    puff = puff * puff * (1.35 - 0.35 * puff);
                    v += amp * puff;
                    norm += amp;
                    p = p * 2.08 + vec2(19.3, -11.7);
                    amp *= 0.48;
                }
                return v / max(norm, 1.0e-4);
            }

            void main() {
                float age = clamp(vAge, 0.0, 1.0);
                float absSide = abs(vSide);
                if (absSide >= 1.0) {
                    discard;
                }

                // 精确欧氏深度软融合（depthtex1），羽化宽度随尾迹云半径自适应扩张。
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
                float softRange = 0.45 + vHalfW * 0.75;
                float depthSoft = smoothstep(0.0, softRange, tScene - tFrag);

                // ---- 阶段混合：翼尖螺旋涡流 (0) -> 膨胀翻涌尾迹云 (1) ----
                float contrailAmt = clamp(uContrailAmount, 0.0, 2.0);
                float contrailPhase = smoothstep(0.05, 0.28, age) * min(contrailAmt, 1.25);

                // ---- Stage 1：翼尖紧致螺旋涡核 ----
                float spiralOffset = sin(vArcLen * 1.75 - uTime * 3.8 + vSeed) * (0.11 + 0.14 * age);
                float coreDist = abs(vSide - spiralOffset);
                float vortexNoise = fbm3(vec2(vArcLen * 0.45 - uTime * 0.25 + vSeed, vSide * 2.2 + vSeed * 0.37));
                float coreSharp = mix(11.5, 3.0, pow(age, 0.70));
                float vortexCore = exp(-coreDist * coreDist * coreSharp) * (1.0 - smoothstep(0.10, 0.48, age));
                float vortexSheath = pow(max(0.0, 1.0 - absSide * absSide), 1.4)
                        * smoothstep(0.20 + 0.38 * age, 0.85, vortexNoise + 0.32 * (1.0 - age))
                        * (1.0 - smoothstep(0.18, 0.65, age));
                float vortexDensity = (vortexCore * 0.92 + vortexSheath * 0.58);

                // ---- Stage 2 & 3：团状翻涌尾迹云（Billowing Contrail Cloud）----
                // 随时间缓慢飘散的云团坐标（低频云团决定凹凸外轮廓，高频细雾决定卷云丝质感）
                vec2 cloudUv = vec2(vArcLen * 0.19 - uTime * 0.05 + vSeed * 1.3, vSide * 1.55 + vSeed * 0.41);
                float cloudPuff = billowCloud(cloudUv);
                float cloudWisp = fbm3(vec2(vArcLen * 0.52 + uTime * 0.08 + vSeed * 2.1, vSide * 3.1 - vSeed));

                // 凹凸不规则的云朵外缘（绝不是两条平行直线！）
                float edgeWarp = (cloudPuff - 0.5) * 0.46 + (cloudWisp - 0.5) * 0.22;
                float radialDist = absSide / max(0.35, 0.76 + edgeWarp);
                float radialFalloff = smoothstep(1.0, 0.12, radialDist);

                // 尾迹云随年龄先凝结增厚，后半段被湍流撕裂成离散卷云絮消散
                float cloudField = cloudPuff * 0.68 + cloudWisp * 0.32;
                float breakup = smoothstep(0.16 + 0.56 * pow(age, 0.92), 0.86, cloudField + 0.28 * (1.0 - age));
                float cloudEnvelope = smoothstep(0.04, 0.22, age) * pow(1.0 - age, 1.15);
                float contrailDensity = radialFalloff * breakup * cloudEnvelope * (0.78 + 0.45 * cloudPuff) * contrailAmt;

                // 起头从翼尖丝滑浮现
                float headFade = smoothstep(0.0, 0.36, vTipDist);
                float combined = (vortexDensity * (1.0 - 0.35 * contrailPhase) + contrailDensity * 0.95)
                        * headFade * vIntensity * uIntensityScale;

                float alpha = clamp(combined * 0.66, 0.0, 0.88) * depthSoft;
                if (alpha < 0.003) {
                    discard;
                }

                // ---- 3D 体积云光照（顶面受光暖白/金橙 + 云团底面/厚核天空冷蓝自阴影）----
                float puffUp = billowCloud(cloudUv + vec2(0.0, 0.26));
                float puffFwd = billowCloud(cloudUv + vec2(0.22, 0.0));
                float slopeLight = clamp(0.55 + (cloudPuff - puffUp) * 1.45 + (cloudPuff - puffFwd) * 0.55
                        + (0.35 - 0.35 * vSide), 0.0, 1.0);
                // 云团厚处自阴影更有立体感，薄雾边缘透光发亮（银边散射 Silver Lining）
                float silverLining = smoothstep(0.45, 0.95, radialDist) * (0.22 + 0.25 * cloudWisp);
                float litFactor = clamp(slopeLight * 0.82 + silverLining, 0.0, 1.0);

                vec3 vortexCol = mix(uVaporColor, uCoreTint, clamp(vortexCore * 0.8 + 0.15, 0.0, 1.0));
                vec3 cloudCol = mix(uShadowColor, uCoreTint, litFactor);
                vec3 finalColor = mix(vortexCol, cloudCol, clamp(contrailPhase, 0.0, 1.0));
                finalColor *= (0.92 + 0.14 * cloudWisp);

                fragColor = vec4(finalColor, alpha);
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
    private int uniformContrailAmount = -1;
    private int uniformVaporColor = -1;
    private int uniformCoreTint = -1;
    private int uniformShadowColor = -1;

    private FloatBuffer vertexBuffer = BufferUtils.createFloatBuffer(INITIAL_VERTEX_CAPACITY * FLOATS_PER_VERTEX);
    private final List<IrisWingtipTrailCollector.TrailSample> scratchSamples = new ArrayList<>(512);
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
            uniformContrailAmount = GlStateManager._glGetUniformLocation(program, "uContrailAmount");
            uniformVaporColor = GlStateManager._glGetUniformLocation(program, "uVaporColor");
            uniformCoreTint = GlStateManager._glGetUniformLocation(program, "uCoreTint");
            uniformShadowColor = GlStateManager._glGetUniformLocation(program, "uShadowColor");

            vao = GlStateManager._glGenVertexArrays();
            vbo = GlStateManager._glGenBuffers();
            if (program <= 0 || vao <= 0 || vbo <= 0 || uniformViewProj < 0 || uniformSceneDepth < 0) {
                throw new IllegalStateException("翼尖涡流/尾迹云程序/VAO/VBO 创建失败");
            }
            int stride = FLOATS_PER_VERTEX * Float.BYTES;
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GlStateManager._vertexAttribPointer(0, 3, GL11.GL_FLOAT, false, stride, 0L);
            GlStateManager._enableVertexAttribArray(0);
            GlStateManager._vertexAttribPointer(1, 4, GL11.GL_FLOAT, false, stride, 3L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(1);
            GlStateManager._vertexAttribPointer(2, 3, GL11.GL_FLOAT, false, stride, 7L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(2);
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            initialized = true;
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("[mcoo_light_iris_addon] 翼尖涡流/尾迹云渲染器初始化失败", throwable);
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
        float contrailAmount = IrisAddonConfig.flymeContrailAmount();
        int vertexCount = buildRibbonMesh(eye, nowSec, contrailAmount);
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
        Vector3f shadowColor = new Vector3f();
        computeAtmosphericColors(minecraft.level, vaporColor, coreTint, shadowColor);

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
            GL20.glUniform1f(uniformContrailAmount, contrailAmount);
            GL20.glUniform3f(uniformVaporColor, vaporColor.x, vaporColor.y, vaporColor.z);
            GL20.glUniform3f(uniformCoreTint, coreTint.x, coreTint.y, coreTint.z);
            GL20.glUniform3f(uniformShadowColor, shadowColor.x, shadowColor.y, shadowColor.z);

            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, vertexBuffer, GL15.GL_STREAM_DRAW);
            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, vertexCount);

            if (!loggedFirstDraw) {
                loggedFirstDraw = true;
                LOGGER.info("[mcoo_light_iris_addon] 飞机翼尖涡流→尾迹云 GPU Pass 已激活：ribbons={} vertices={} "
                                + "intensity={} width={} length={} contrail={}",
                        IrisWingtipTrailCollector.ribbons().size(), vertexCount,
                        IrisAddonConfig.flymeTrailIntensity(),
                        IrisAddonConfig.flymeTrailWidth(),
                        IrisAddonConfig.flymeTrailLength(),
                        contrailAmount);
            }
        } catch (Throwable throwable) {
            LOGGER.error("[mcoo_light_iris_addon] 飞机翼尖涡流/尾迹云绘制失败（已捕获）", throwable);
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

    /** 计算采样点经气动下洗 + Crow 双涡波浪不稳定性变形后的相机相对坐标。 */
    private static void deformedCamRelPos(IrisWingtipTrailCollector.TrailSample s, float seed,
                                          Vec3 eye, double nowSec, float contrailAmount, Vector3f out) {
        float ageSec = (float) Math.max(0.0D, nowSec - s.birthTimeSec);
        float ageNorm = Math.min(1.0F, ageSec / Math.max(0.05F, s.lifetimeSec));
        // 气动下洗：离翼尖越近下沉略快，进入尾迹云后趋于平缓悬浮在空中
        double downwash = -0.26D * ageSec / (1.0D + 0.14D * ageSec);
        // 真实 Crow 不稳定性：尾迹云随年龄出现柔和的 3D 波浪起伏
        float crowAmp = Math.min(contrailAmount, 1.5F) * 0.45F * (float) Math.pow(ageNorm, 1.35D);
        double crowX = Math.sin(s.arcLength * 0.085D + seed) * crowAmp;
        double crowY = Math.cos(s.arcLength * 0.065D + seed * 1.7D) * crowAmp * 0.65D;
        double crowZ = Math.sin(s.arcLength * 0.075D + seed * 2.3D) * crowAmp;
        out.set(
                (float) (s.x + crowX - eye.x),
                (float) (s.y + downwash + crowY - eye.y),
                (float) (s.z + crowZ - eye.z));
    }

    /** 把所有活跃翼尖丝带展开成面向相机的连续三角形带（翼尖细涡核 → 膨胀尾迹云）。 */
    private int buildRibbonMesh(Vec3 eye, double nowSec, float contrailAmount) {
        vertexBuffer.clear();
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

                deformedCamRelPos(s0, ribbon.seed, eye, nowSec, contrailAmount, pPrev);
                deformedCamRelPos(s1, ribbon.seed, eye, nowSec, contrailAmount, pCurr);

                computeTangent(scratchSamples, i, ribbon.seed, eye, nowSec, contrailAmount, tA, tB, tangent);
                computeSide(pPrev, tangent, viewDir, sidePrev);
                computeTangent(scratchSamples, i + 1, ribbon.seed, eye, nowSec, contrailAmount, tA, tB, tangent);
                computeSide(pCurr, tangent, viewDir, sideCurr);
                if (sidePrev.dot(sideCurr) < 0.0F) {
                    sideCurr.negate();
                }

                // 翼尖紧致涡核（~0.1 格）平滑膨胀为宽阔翻涌尾迹云（可达 1.8~3.5 格宽！）
                float halfW0 = computeHalfWidth(s0.baseRadius, age0, contrailAmount, widthScale);
                float halfW1 = computeHalfWidth(s1.baseRadius, age1, contrailAmount, widthScale);
                float distTip0 = Math.max(0.0F, headArc - s0.arcLength);
                float distTip1 = Math.max(0.0F, headArc - s1.arcLength);

                ensureCapacity(vertices + 6);
                putVertex(pPrev.x - sidePrev.x * halfW0, pPrev.y - sidePrev.y * halfW0, pPrev.z - sidePrev.z * halfW0,
                        s0.arcLength, -1.0F, age0, s0.intensity, distTip0, ribbon.seed, halfW0);
                putVertex(pPrev.x + sidePrev.x * halfW0, pPrev.y + sidePrev.y * halfW0, pPrev.z + sidePrev.z * halfW0,
                        s0.arcLength, +1.0F, age0, s0.intensity, distTip0, ribbon.seed, halfW0);
                putVertex(pCurr.x + sideCurr.x * halfW1, pCurr.y + sideCurr.y * halfW1, pCurr.z + sideCurr.z * halfW1,
                        s1.arcLength, +1.0F, age1, s1.intensity, distTip1, ribbon.seed, halfW1);

                putVertex(pPrev.x - sidePrev.x * halfW0, pPrev.y - sidePrev.y * halfW0, pPrev.z - sidePrev.z * halfW0,
                        s0.arcLength, -1.0F, age0, s0.intensity, distTip0, ribbon.seed, halfW0);
                putVertex(pCurr.x + sideCurr.x * halfW1, pCurr.y + sideCurr.y * halfW1, pCurr.z + sideCurr.z * halfW1,
                        s1.arcLength, +1.0F, age1, s1.intensity, distTip1, ribbon.seed, halfW1);
                putVertex(pCurr.x - sideCurr.x * halfW1, pCurr.y - sideCurr.y * halfW1, pCurr.z - sideCurr.z * halfW1,
                        s1.arcLength, -1.0F, age1, s1.intensity, distTip1, ribbon.seed, halfW1);
                vertices += 6;
            }
        }
        vertexBuffer.flip();
        return vertices;
    }

    private static float computeHalfWidth(float baseRadius, float ageNorm, float contrailAmount, float widthScale) {
        float vortexExpand = 1.0F + 2.8F * (float) Math.pow(ageNorm, 0.85D);
        float contrailExpand = contrailAmount * 17.5F * (float) Math.pow(ageNorm, 1.12D);
        return baseRadius * (vortexExpand + contrailExpand) * widthScale;
    }

    private static void computeTangent(List<IrisWingtipTrailCollector.TrailSample> list, int idx, float seed,
                                       Vec3 eye, double nowSec, float contrailAmount,
                                       Vector3f scratchA, Vector3f scratchB, Vector3f out) {
        IrisWingtipTrailCollector.TrailSample cur = list.get(idx);
        IrisWingtipTrailCollector.TrailSample prev = (idx > 0 && list.get(idx - 1).segmentId == cur.segmentId)
                ? list.get(idx - 1) : cur;
        IrisWingtipTrailCollector.TrailSample next = (idx + 1 < list.size() && list.get(idx + 1).segmentId == cur.segmentId)
                ? list.get(idx + 1) : cur;
        deformedCamRelPos(prev, seed, eye, nowSec, contrailAmount, scratchA);
        deformedCamRelPos(next, seed, eye, nowSec, contrailAmount, scratchB);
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
                           float ageNorm, float intensity, float tipDist, float seed, float halfW) {
        vertexBuffer.put(x).put(y).put(z)
                .put(arcLen).put(side).put(ageNorm).put(intensity)
                .put(tipDist).put(seed).put(halfW);
    }

    /**
     * 根据昼夜/黄昏计算三组大气云色：
     * <ul>
     *   <li>{@code coreOut}：云团向阳高光面（正午洁白、黄昏暖金粉、夜晚月光银白）；</li>
     *   <li>{@code vaporOut}：翼尖水汽中间色；</li>
     *   <li>{@code shadowOut}：尾迹云厚核/底面天空冷阴影（白天冷灰蓝、黄昏紫灰、夜晚深银蓝）。</li>
     * </ul>
     */
    private static void computeAtmosphericColors(ClientLevel level,
                                                 Vector3f vaporOut, Vector3f coreOut, Vector3f shadowOut) {
        int skyDarken = level != null ? level.getSkyDarken() : 0;
        float night = Math.max(0.0F, Math.min(1.0F, skyDarken / 11.0F));
        float sunset = Math.max(0.0F, 1.0F - Math.abs(night - 0.45F) / 0.35F);

        // 翼尖水汽基色
        float vr = 0.96F * (1.0F - night) + 0.52F * night;
        float vg = 0.97F * (1.0F - night) + 0.60F * night;
        float vb = 1.00F * (1.0F - night) + 0.76F * night;
        vr = Math.min(1.0F, vr + sunset * 0.16F);
        vg = Math.min(1.0F, vg + sunset * 0.02F);
        vb = Math.max(0.32F, vb - sunset * 0.16F);
        vaporOut.set(vr, vg, vb);

        // 向阳面高光（黄昏染出迷人金橙玫瑰色）
        float cr = Math.min(1.0F, vr * 1.04F + 0.04F + sunset * 0.08F);
        float cg = Math.min(1.0F, vg * 1.02F + 0.03F - sunset * 0.02F);
        float cb = Math.min(1.0F, vb * 1.00F + 0.02F - sunset * 0.06F);
        coreOut.set(cr, cg, cb);

        // 云团背阴底面（冷蓝灰阴影赋予强烈 3D 体积感）
        float sr = 0.72F * (1.0F - night) + 0.30F * night + sunset * 0.06F;
        float sg = 0.78F * (1.0F - night) + 0.36F * night - sunset * 0.04F;
        float sb = 0.89F * (1.0F - night) + 0.50F * night + sunset * 0.04F;
        shadowOut.set(
                Math.max(0.0F, Math.min(1.0F, sr)),
                Math.max(0.0F, Math.min(1.0F, sg)),
                Math.max(0.0F, Math.min(1.0F, sb)));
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
                GL30.glDeleteVertexArrays(vao);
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
