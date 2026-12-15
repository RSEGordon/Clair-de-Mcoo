package dev.mcoo.irisaddon;

import java.nio.ByteBuffer;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.pipeline.RenderTarget;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 电影级屏幕空间孤立亮点光晕 & Masaki Kawase 三级指数连续星芒 Pass（OpenGL 3.3 Core，完整支持 Voxy 远景低模）。
 *
 * <p>为什么旧版单 Pass 10-tap 会出现“虚线串珠 + 八角光晕点”？</p>
 * <ul>
 *   <li>单 Pass 10 步拉长到 95 px 时，步距达 10~15 px，2px 小灯会被采成一串断续小点；</li>
 *   <li>本版采用真实相机后期工业标准 <b>Kawase 3 级 Ping-Pong 指数拉丝（步距 1 → 4 → 16，每级 4 tap）</b>：
 *       把 1px 孤立亮点无缝延展成 <b>64 半分辨率纹素（≈ 128~210 全分辨率像素）的 100% 连续锐利衍射针芒</b>，
 *       零虚线、零断节，配合 <b>2 级可分离高斯光学光晕</b> 彻底消灭八角光斑！</li>
 * </ul>
 */
public final class ScreenSpaceStarburstPass {
    private static final Logger LOGGER = LoggerFactory.getLogger(McooLightIrisAddon.MOD_ID);

    private static final String FULLSCREEN_VS = """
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

    /** Pass 1（半分辨率 RGBA16F）：2×2 峰值抗闪烁采样 + 局部环形反差提取孤立小亮点。 */
    private static final String EXTRACT_FS = """
            #version 330 core
            in vec2 vUV;
            out vec4 fragColor;

            uniform sampler2D uSceneColor;
            uniform vec2 uInvFullRes;
            uniform float uLumaThreshold;
            uniform float uRingRadiusPx;
            uniform float uNightWeight;

            float luma(vec3 c) {
                return dot(c, vec3(0.2126, 0.7152, 0.0722));
            }

            void main() {
                vec2 halfTexel = uInvFullRes * 0.5;
                vec3 s00 = texture(uSceneColor, vUV + vec2(-halfTexel.x, -halfTexel.y)).rgb;
                vec3 s10 = texture(uSceneColor, vUV + vec2( halfTexel.x, -halfTexel.y)).rgb;
                vec3 s01 = texture(uSceneColor, vUV + vec2(-halfTexel.x,  halfTexel.y)).rgb;
                vec3 s11 = texture(uSceneColor, vUV + vec2( halfTexel.x,  halfTexel.y)).rgb;
                vec3 c = max(max(s00, s10), max(s01, s11));
                float cLuma = luma(c);
                float cPeak = max(max(c.r, c.g), c.b);
                float centerVal = max(cLuma, cPeak * 0.86);
                if (centerVal <= uLumaThreshold) {
                    fragColor = vec4(0.0);
                    return;
                }

                vec2 ringStep = uInvFullRes * uRingRadiusPx;
                float ringSum = 0.0;
                float ringBrightCount = 0.0;
                const vec2 DIRS[8] = vec2[8](
                    vec2( 1.0,  0.0), vec2(-1.0,  0.0),
                    vec2( 0.0,  1.0), vec2( 0.0, -1.0),
                    vec2( 0.7071,  0.7071), vec2(-0.7071,  0.7071),
                    vec2( 0.7071, -0.7071), vec2(-0.7071, -0.7071)
                );
                for (int i = 0; i < 8; i++) {
                    vec3 sc = texture(uSceneColor, vUV + DIRS[i] * ringStep).rgb;
                    float sl = max(luma(sc), max(max(sc.r, sc.g), sc.b) * 0.82);
                    ringSum += sl;
                    ringBrightCount += step(uLumaThreshold * 0.88, sl);
                }
                float ringAvg = ringSum * 0.125;
                float areaReject = 1.0 - smoothstep(2.5, 5.5, ringBrightCount);
                float contrast = centerVal - ringAvg;
                float minContrast = mix(0.26, 0.14, uNightWeight);
                float contrastMask = smoothstep(minContrast, minContrast + 0.30, contrast);
                float brightMask = smoothstep(uLumaThreshold, min(0.995, uLumaThreshold + 0.20), centerVal);

                float energy = brightMask * contrastMask * areaReject;
                if (energy <= 0.002) {
                    fragColor = vec4(0.0);
                    return;
                }

                vec3 normCol = c / max(cPeak, 1.0e-4);
                float sat = cPeak - min(min(c.r, c.g), c.b);
                vec3 vivid = mix(normCol, pow(normCol, vec3(1.22)), smoothstep(0.08, 0.45, sat));
                fragColor = vec4(vivid * energy, energy);
            }
            """;

    /** Pass 2（半分辨率可分离 9-tap 高斯）：生成 100% 丝滑正圆光学光晕，彻底消灭八角噪点。 */
    private static final String HALO_BLUR_FS = """
            #version 330 core
            in vec2 vUV;
            out vec4 fragColor;

            uniform sampler2D uSource;
            uniform vec2 uAxisStep;
            uniform float uGain;

            const float WEIGHTS[5] = float[5](0.227027, 0.1945946, 0.1216216, 0.054054, 0.016216);

            void main() {
                vec3 sum = texture(uSource, vUV).rgb * WEIGHTS[0];
                for (int i = 1; i < 5; i++) {
                    vec2 off = uAxisStep * float(i);
                    sum += texture(uSource, vUV + off).rgb * WEIGHTS[i];
                    sum += texture(uSource, vUV - off).rgb * WEIGHTS[i];
                }
                fragColor = vec4(sum * uGain, 1.0);
            }
            """;

    /**
     * Pass 3（Kawase 单向 4-tap 指数拉丝核）：
     * 串联 3 遍（stride = 1, 4, 16）等价于 64 步逐像素连续指数卷积，彻底消灭虚线串珠，
     * 每一根光圈星芒都是锋利丝滑的真实光学衍射针芒，并带轻微真实棱镜色散！
     */
    private static final String KAWASE_STREAK_FS = """
            #version 330 core
            in vec2 vUV;
            layout(location=0) out vec4 fragColor;
            layout(location=1) out vec4 opposite;
            uniform sampler2D uSource;
            uniform sampler2D uReverse;
            uniform vec2 uDirStep;
            uniform float uAtten;
            uniform float uGain;
            uniform vec3 uChroma;
            uniform int uStage;

            void main() {
                // Preserve each direction separately until the final additive pass.
                vec3 a = texture(uSource, vUV).rgb;
                vec3 b = uStage == 0 ? a : texture(uReverse, vUV).rgb;
                float w = uAtten;
                for (int s = 1; s < 4; s++) {
                    vec2 d = uDirStep * float(s);
                    vec3 weight = w * mix(vec3(1.0), uChroma, float(s) * 0.3333);
                    a += texture(uSource, vUV + d).rgb * weight;
                    b += texture(uReverse, vUV - d).rgb * weight;
                    w *= uAtten;
                }
                fragColor = vec4((uStage == 2 ? a + b : a) * uGain, 1.0);
                opposite = vec4(b * uGain, 1.0);
            }
            """;

    /** Pass 4（全屏 Screen Blend 合成）：柔和肩部限幅后叠加回 mainRenderTarget。 */
    private static final String COMPOSITE_FS = """
            #version 330 core
            in vec2 vUV;
            out vec4 fragColor;

            uniform sampler2D uAccumTex;

            void main() {
                vec3 c = texture(uAccumTex, vUV).rgb;
                // 温和软肩压顶：既让单颗远景小灯星芒锋利耀眼，又避免成百上千盏灯笼重叠过曝成死白
                c = c / (1.0 + 0.58 * c);
                c = min(c, vec3(0.95));
                if (max(max(c.r, c.g), c.b) < 1.0e-4) {
                    discard;
                }
                fragColor = vec4(c, 0.0);
            }
            """;

    private int extractProgram = -1;
    private int haloBlurProgram = -1;
    private int streakProgram = -1;
    private int compositeProgram = -1;
    private int vao = -1;

    private int hotspotFbo = -1;
    private int hotspotTex = -1;
    private static final int[] PAIR = {GL30.GL_COLOR_ATTACHMENT0, GL30.GL_COLOR_ATTACHMENT1};
    private int reverseA = -1, reverseB = -1, kStage, kReverse;
    private int pingAFbo = -1;
    private int pingATex = -1;
    private int pingBFbo = -1;
    private int pingBTex = -1;
    private int accumFbo = -1;
    private int accumTex = -1;
    private int halfWidth = -1;
    private int halfHeight = -1;

    private int eUniformSceneColor = -1;
    private int eUniformInvFullRes = -1;
    private int eUniformLumaThreshold = -1;
    private int eUniformRingRadiusPx = -1;
    private int eUniformNightWeight = -1;

    private int hUniformSource = -1;
    private int hUniformAxisStep = -1;
    private int hUniformGain = -1;

    private int kUniformSource = -1;
    private int kUniformDirStep = -1;
    private int kUniformAtten = -1;
    private int kUniformGain = -1;
    private int kUniformChroma = -1;

    private int cUniformAccumTex = -1;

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
            int vs1 = GlShaders.compile(GL20.GL_VERTEX_SHADER, "mcoo_ss_extract.vsh", FULLSCREEN_VS);
            int fs1 = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "mcoo_ss_extract.fsh", EXTRACT_FS);
            extractProgram = GlShaders.link("mcoo_ss_extract", vs1, fs1);
            eUniformSceneColor = GlStateManager._glGetUniformLocation(extractProgram, "uSceneColor");
            eUniformInvFullRes = GlStateManager._glGetUniformLocation(extractProgram, "uInvFullRes");
            eUniformLumaThreshold = GlStateManager._glGetUniformLocation(extractProgram, "uLumaThreshold");
            eUniformRingRadiusPx = GlStateManager._glGetUniformLocation(extractProgram, "uRingRadiusPx");
            eUniformNightWeight = GlStateManager._glGetUniformLocation(extractProgram, "uNightWeight");

            int vs2 = GlShaders.compile(GL20.GL_VERTEX_SHADER, "mcoo_ss_halo.vsh", FULLSCREEN_VS);
            int fs2 = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "mcoo_ss_halo.fsh", HALO_BLUR_FS);
            haloBlurProgram = GlShaders.link("mcoo_ss_halo", vs2, fs2);
            hUniformSource = GlStateManager._glGetUniformLocation(haloBlurProgram, "uSource");
            hUniformAxisStep = GlStateManager._glGetUniformLocation(haloBlurProgram, "uAxisStep");
            hUniformGain = GlStateManager._glGetUniformLocation(haloBlurProgram, "uGain");

            int vs3 = GlShaders.compile(GL20.GL_VERTEX_SHADER, "mcoo_ss_kawase.vsh", FULLSCREEN_VS);
            int fs3 = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "mcoo_ss_kawase.fsh", KAWASE_STREAK_FS);
            streakProgram = GlShaders.link("mcoo_ss_kawase", vs3, fs3);
            kStage = GlStateManager._glGetUniformLocation(streakProgram, "uStage");
            kReverse = GlStateManager._glGetUniformLocation(streakProgram, "uReverse");
            kUniformSource = GlStateManager._glGetUniformLocation(streakProgram, "uSource");
            kUniformDirStep = GlStateManager._glGetUniformLocation(streakProgram, "uDirStep");
            kUniformAtten = GlStateManager._glGetUniformLocation(streakProgram, "uAtten");
            kUniformGain = GlStateManager._glGetUniformLocation(streakProgram, "uGain");
            kUniformChroma = GlStateManager._glGetUniformLocation(streakProgram, "uChroma");

            int vs4 = GlShaders.compile(GL20.GL_VERTEX_SHADER, "mcoo_ss_comp.vsh", FULLSCREEN_VS);
            int fs4 = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "mcoo_ss_comp.fsh", COMPOSITE_FS);
            compositeProgram = GlShaders.link("mcoo_ss_comp", vs4, fs4);
            cUniformAccumTex = GlStateManager._glGetUniformLocation(compositeProgram, "uAccumTex");

            vao = GlStateManager._glGenVertexArrays();
            if (extractProgram <= 0 || haloBlurProgram <= 0 || streakProgram <= 0
                    || compositeProgram <= 0 || vao <= 0) {
                throw new IllegalStateException("Kawase 星芒程序或 VAO 创建失败");
            }
            initialized = true;
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("[mcoo_light_iris_addon] Kawase 屏幕空间星芒/光晕 Pass 初始化失败", throwable);
            destroy();
            failed = true;
            return false;
        }
    }

    private boolean ensureTargets(int fullWidth, int fullHeight) {
        int targetW = Math.max(1, fullWidth / 2);
        int targetH = Math.max(1, fullHeight / 2);
        if (hotspotFbo > 0 && accumFbo > 0 && halfWidth == targetW && halfHeight == targetH) {
            return true;
        }
        destroyTargets();
        int prevFbo = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            int[] pair;
            pair = createHalfTarget(targetW, targetH);
            hotspotTex = pair[0];
            hotspotFbo = pair[1];
            pair = createHalfTarget(targetW, targetH);
            pingATex = pair[0];
            pingAFbo = pair[1];
            reverseA = halfTexture(targetW,targetH);
            GlStateManager._glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT1,
                    GL11.GL_TEXTURE_2D, reverseA, 0);
            pair = createHalfTarget(targetW, targetH);
            pingBTex = pair[0];
            pingBFbo = pair[1];
            reverseB = halfTexture(targetW,targetH);
            GlStateManager._glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT1,
                    GL11.GL_TEXTURE_2D, reverseB, 0);
            pair = createHalfTarget(targetW, targetH);
            accumTex = pair[0];
            accumFbo = pair[1];
            halfWidth = targetW;
            halfHeight = targetH;
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("[mcoo_light_iris_addon] Kawase 星芒半分辨率 FBO 分配失败", throwable);
            destroyTargets();
            return false;
        } finally {
            GlStateManager._bindTexture(0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, prevFbo);
        }
    }

    private static int halfTexture(int w, int h) {
        int tex = GlStateManager._genTexture();
        if (tex <= 0) {
            throw new IllegalStateException("glGenTextures 返回 0");
        }
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(tex);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA16F, w, h,
                0, GL11.GL_RGBA, GL30.GL_HALF_FLOAT, (ByteBuffer) null);

        return tex;
    }

    private static int[] createHalfTarget(int w, int h) {
        int tex = halfTexture(w,h);
        int fbo = GlStateManager.glGenFramebuffers();
        if (fbo <= 0) {
            GlStateManager._deleteTexture(tex);
            throw new IllegalStateException("glGenFramebuffers 返回 0");
        }
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
        GlStateManager._glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                GL11.GL_TEXTURE_2D, tex, 0);
        GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
        GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
        int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
        if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
            GlStateManager._glDeleteFramebuffers(fbo);
            GlStateManager._deleteTexture(tex);
            throw new IllegalStateException("Kawase FBO incomplete: 0x" + Integer.toHexString(status));
        }
        return new int[]{tex, fbo};
    }

    public void render(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets) {
        boolean drawHalo = IrisAddonConfig.bloomWorldBlockHaloEnabled();
        boolean drawStar = IrisAddonConfig.starburstEnabled()
                && IrisAddonConfig.starburstWorldBlocksEnabled()
                && IrisAddonConfig.starburstIntensity() > 0.001F;
        if (!drawHalo && !drawStar) {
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
        if (mainTarget == null || mainTarget.width <= 0 || mainTarget.height <= 0) {
            return;
        }
        int width = mainTarget.width;
        int height = mainTarget.height;
        GlFramebuffer screenTarget = renderTargets.screenFramebuffer();
        if (screenTarget == null || !ensureTargets(width, height)) {
            return;
        }

        float resScale = height / 1080.0F;
        float minB = IrisAddonConfig.starburstMinBrightness();
        float lumaThreshold = 0.42F + (minB / 15.0F) * 0.42F;
        float ringRadiusPx = Math.max(4.0F, IrisAddonConfig.starburstMaxScreenPx() * 0.55F * resScale);
        int skyDarken = minecraft.level.getSkyDarken();
        float nightWeight = Math.max(0.0F, Math.min(1.0F, skyDarken / 11.0F));

        int blades = IrisAddonConfig.starburstApertureBlades();
        // 真实摄影光学：偶数叶片 -> N 条单向芒；奇数叶片 -> 2N 条单向芒
        int rayCount = ((blades & 1) == 0) ? blades : (blades * 2);
        float starLength = IrisAddonConfig.starburstLength();
        float starIntensity = IrisAddonConfig.starburstIntensity();
        // 长度滑条（0.40..2.00）同时控制 Kawase 指数衰减率（0.86..0.955）与基准步长缩放，拉满时芒针锋利悠长！
        float lengthNorm = Math.max(0.0F, Math.min(1.0F, (starLength - 0.40F) / 1.60F));
        float baseAtten = 0.855F + 0.105F * lengthNorm;
        float stepScale = (0.72F + 0.46F * lengthNorm) * Math.max(0.75F, resScale);

        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            IrisPipelineAccess.forceBindFramebuffer(screenTarget);
            if (!renderTargets.ensureSceneColorCopy(width, height)
                    || !renderTargets.copySceneColor(width, height)) {
                return;
            }

            GlStateManager._disableScissorTest();
            GlStateManager._disableDepthTest();
            GlStateManager._depthMask(false);
            GlStateManager._disableCull();
            GlStateManager._glBindVertexArray(vao);

            // ---- Step 1: 半分辨率孤立小亮点提取 -> hotspotFbo ----
            bindFbo(hotspotFbo, halfWidth, halfHeight);
            GlStateManager._colorMask(0, 0xF);
            GlStateManager._disableBlend(0);
            GlStateManager._glUseProgram(extractProgram);
            GL20.glUniform1i(eUniformSceneColor, 4);
            GL20.glUniform2f(eUniformInvFullRes, 1.0F / width, 1.0F / height);
            GL20.glUniform1f(eUniformLumaThreshold, lumaThreshold);
            GL20.glUniform1f(eUniformRingRadiusPx, ringRadiusPx);
            GL20.glUniform1f(eUniformNightWeight, nightWeight);
            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);

            // 清空半分辨率累加缓冲 accumFbo
            bindFbo(accumFbo, halfWidth, halfHeight);
            GL11.glClearColor(0.0F, 0.0F, 0.0F, 0.0F);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);

            float invHalfW = 1.0F / halfWidth;
            float invHalfH = 1.0F / halfHeight;

            // ---- Step 2: 2 级可分离 9-tap 高斯正圆光学光晕 -> accumFbo（由「光晕」页签独立开关控制）----
            if (drawHalo) {
                float haloSpread = 1.85F * Math.max(0.75F, resScale);
                GlStateManager._glUseProgram(haloBlurProgram);
                GL20.glUniform1i(hUniformSource, 0);

                bindFbo(pingAFbo, halfWidth, halfHeight);
                GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
                GlStateManager._disableBlend(0);
                bindTex0(hotspotTex);
                GL20.glUniform2f(hUniformAxisStep, invHalfW * haloSpread, 0.0F);
                GL20.glUniform1f(hUniformGain, 1.0F);
                GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);

                bindFbo(accumFbo, halfWidth, halfHeight);
                GlStateManager._enableBlend(0);
                GlStateManager._blendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE, GL11.GL_ZERO, GL11.GL_ONE);
                bindTex0(pingATex);
                GL20.glUniform2f(hUniformAxisStep, 0.0F, invHalfH * haloSpread);
                GL20.glUniform1f(hUniformGain, 0.85F);
                GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);
            }

            // ---- Step 3: Kawase 3 级连续单向指数星芒拉丝（由「星芒」页签独立开关控制）----
            if (drawStar) {
                GlStateManager._glUseProgram(streakProgram);
                GL20.glUniform1i(kUniformSource, 0);
                GL20.glUniform1i(kReverse, 1);
                GlStateManager._colorMask(1, 0xF);
                GlStateManager._disableBlend(1);
                // 15° 优雅倾斜角，避免正交呆板十字
                double baseAngle = Math.toRadians(15.0D);
                double angleStep = (Math.PI * 2.0D) / rayCount;
                float rayGain = (0.34F * starIntensity) / (float) Math.sqrt(rayCount / 6.0D);

                float atten1 = baseAtten;
                float atten4 = (float) Math.pow(baseAtten, 4.0D);
                float atten16 = (float) Math.pow(baseAtten, 16.0D);

                for (int r = 0; r < rayCount / 2; r++) {
                    double theta = baseAngle + r * angleStep;
                    float dx = (float) Math.cos(theta) * invHalfW * stepScale;
                    float dy = (float) Math.sin(theta) * invHalfH * stepScale;

                    // Pass 3a: stride = 1 (1px -> 4px 连续细芒)
                    bindFbo(pingAFbo, halfWidth, halfHeight);
                    GlStateManager._disableBlend(0);
                    GL20.glDrawBuffers(PAIR);
                    GL20.glUniform1i(kStage, 0);
                    GlStateManager._activeTexture(GL13.GL_TEXTURE1);
                    GlStateManager._bindTexture(0);
                    GlStateManager._bindTexture(hotspotTex);
                    bindTex0(hotspotTex);
                    GL20.glUniform2f(kUniformDirStep, dx, dy);
                    GL20.glUniform1f(kUniformAtten, atten1);
                    GL20.glUniform1f(kUniformGain, 0.58F);
                    GL20.glUniform3f(kUniformChroma, 1.0F, 1.0F, 1.0F);
                    GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);

                    // Pass 3b: stride = 4 (4px -> 16px 连续中芒)
                    bindFbo(pingBFbo, halfWidth, halfHeight);
                    GL20.glDrawBuffers(PAIR);
                    GL20.glUniform1i(kStage, 1);
                    GlStateManager._activeTexture(GL13.GL_TEXTURE1);
                    GlStateManager._bindTexture(0);
                    GlStateManager._bindTexture(reverseA);
                    bindTex0(pingATex);
                    GL20.glUniform2f(kUniformDirStep, dx * 4.0F, dy * 4.0F);
                    GL20.glUniform1f(kUniformAtten, atten4);
                    GL20.glUniform1f(kUniformGain, 0.62F);
                    GL20.glUniform3f(kUniformChroma, 1.04F, 1.00F, 0.96F);
                    GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);

                    // Pass 3c: stride = 16 (16px -> 64 半分纹素 ≈ 128~210px 锋利连续长芒 -> 累加至 accumFbo)
                    bindFbo(accumFbo, halfWidth, halfHeight);
                    GlStateManager._enableBlend(0);
                    GlStateManager._blendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE, GL11.GL_ZERO, GL11.GL_ONE);
                    GL20.glUniform1i(kStage, 2);
                    GlStateManager._activeTexture(GL13.GL_TEXTURE1);
                    GlStateManager._bindTexture(0);
                    GlStateManager._bindTexture(reverseB);
                    bindTex0(pingBTex);
                    GL20.glUniform2f(kUniformDirStep, dx * 16.0F, dy * 16.0F);
                    GL20.glUniform1f(kUniformAtten, atten16);
                    GL20.glUniform1f(kUniformGain, rayGain);
                    // 芒尖极轻微光学色散
                    GL20.glUniform3f(kUniformChroma, 1.12F, 1.00F, 0.92F);
                    GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);
                }
            }

            // ---- Step 4: Screen Blend 柔和合成回 mainRenderTarget ----
            IrisPipelineAccess.forceBindFramebuffer(screenTarget);
            GlStateManager._viewport(0, 0, width, height);
            GlStateManager._colorMask(0, 0x7);
            GlStateManager._enableBlend(0);
            GlStateManager._blendFuncSeparate(
                    GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR,
                    GL11.GL_ZERO, GL11.GL_ONE);
            bindTex0(accumTex);
            GlStateManager._glUseProgram(compositeProgram);
            GL20.glUniform1i(cUniformAccumTex, 0);
            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);

            if (!loggedFirstDraw) {
                loggedFirstDraw = true;
                LOGGER.info("[mcoo_light_iris_addon] Kawase 3 级连续星芒 + 高斯光晕 Pass 已激活（支持 Voxy 远景）："
                                + "half={}x{} blades={} rays={} atten={} stepScale={}",
                        halfWidth, halfHeight, blades, rayCount,
                        String.format("%.3f", baseAtten), String.format("%.2f", stepScale));
            }
        } catch (Throwable throwable) {
            LOGGER.error("[mcoo_light_iris_addon] Kawase 屏幕空间星芒 Pass 绘制失败（已捕获）", throwable);
        } finally {
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glUseProgram(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE1);
            GlStateManager._bindTexture(0);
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

    private static void bindFbo(int fbo, int w, int h) {
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
        GlStateManager._viewport(0, 0, w, h);
    }

    private static void bindTex0(int tex) {
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        GlStateManager._bindTexture(0);
        GlStateManager._bindTexture(tex);
    }

    private void destroyTargets() {
        int[] fbos = {hotspotFbo, pingAFbo, pingBFbo, accumFbo};
        int[] texs = {reverseA, reverseB, hotspotTex, pingATex, pingBTex, accumTex};
        for (int fbo : fbos) {
            if (fbo > 0) {
                try {
                    GlStateManager._glDeleteFramebuffers(fbo);
                } catch (Throwable ignored) {
                }
            }
        }
        for (int tex : texs) {
            if (tex > 0) {
                try {
                    GlStateManager._deleteTexture(tex);
                } catch (Throwable ignored) {
                }
            }
        }
        hotspotFbo = pingAFbo = pingBFbo = accumFbo = -1;
        reverseA = reverseB = -1;
        hotspotTex = pingATex = pingBTex = accumTex = -1;
        halfWidth = halfHeight = -1;
    }

    public void destroy() {
        destroyTargets();
        int[] progs = {extractProgram, haloBlurProgram, streakProgram, compositeProgram};
        for (int p : progs) {
            if (p > 0) {
                try {
                    GlStateManager.glDeleteProgram(p);
                } catch (Throwable ignored) {
                }
            }
        }
        extractProgram = haloBlurProgram = streakProgram = compositeProgram = -1;
        if (vao > 0) {
            try {
                GL30.glDeleteVertexArrays(vao);
            } catch (Throwable ignored) {
            }
            vao = -1;
        }
        initialized = false;
        failed = false;
        loggedFirstDraw = false;
    }
}
