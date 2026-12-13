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
 * 屏幕空间局部孤立亮点光晕 & 相机光圈星芒 Pass（OpenGL 3.3 Core，零 Voxy/区块限制）。
 *
 * <p>为什么采用屏幕空间孤立亮点提取而不是扫描区块？</p>
 * <ul>
 *   <li><b>100% 兼容 Voxy / Distant Horizons 远景低模（LOD）</b>：哪怕 2000 格外未加载区块的
 *       城市路灯、高楼障碍灯、远方机场跑道灯，只要光影/Voxy 把它画进了最终画面，都会自动亮出
 *       相机星芒与柔和光晕，且天然自带远景遮挡；</li>
 *   <li><b>局部高反差过滤（自动拒掉云海/天空/大白墙/贴脸大灯）</b>：对比中心像素与半径由
 *       {@code starburst.maxScreenPx} 决定的外环亮度——大片云层、白天蓝天、雪地或贴脸大发光墙
 *       内外亮度接近（反差 ≈ 0）直接归零；只有小而亮的孤立光源（火把、灯笼、末地烛、远景路灯、
 *       机场边灯）才产生星芒与光晕；</li>
 *   <li><b>两段式极轻 GPU 管线</b>：半分辨率亮点提取（{@code RGBA16F}）→ 多轴定向光圈衍射星芒
 *       + 柔和双环光学光晕 Screen Blend 合成到 {@code mainRenderTarget}，耗时 &lt; 0.35 ms。</li>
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

    /**
     * Pass 1（半分辨率 RGBA16F）：2×2 峰值防 1px 闪烁采样 + 局部环形反差提取孤立小亮点。
     */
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
                // 2×2 峰值采样：避免 1~2px 的超远 Voxy 城市小灯在镜头移动时闪烁丢帧
                vec2 halfTexel = uInvFullRes * 0.5;
                vec3 s00 = texture(uSceneColor, vUV + vec2(-halfTexel.x, -halfTexel.y)).rgb;
                vec3 s10 = texture(uSceneColor, vUV + vec2( halfTexel.x, -halfTexel.y)).rgb;
                vec3 s01 = texture(uSceneColor, vUV + vec2(-halfTexel.x,  halfTexel.y)).rgb;
                vec3 s11 = texture(uSceneColor, vUV + vec2( halfTexel.x,  halfTexel.y)).rgb;
                vec3 c = max(max(s00, s10), max(s01, s11));
                float cLuma = luma(c);
                float cPeak = max(max(c.r, c.g), c.b);
                // 同时看亮度和峰值通道（确保纯红/纯蓝/纯绿航空灯与跑道灯同样敏锐触发！）
                float centerVal = max(cLuma, cPeak * 0.86);
                if (centerVal <= uLumaThreshold) {
                    fragColor = vec4(0.0);
                    return;
                }

                // 外环 8 点局部背景采样：半径直接挂钩用户的「最大屏幕尺寸」滑条！
                // 大片云海、白天蓝天、雪地、太阳圆盘、贴脸大灯板：外环一样亮 -> contrast ≈ 0 -> 自动滤除！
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
                // 若外环超过一半采样点本身也极亮，说明中心处于大片高亮面（如白天云海/白墙/大太阳）内，直接过滤！
                float areaReject = 1.0 - smoothstep(2.5, 5.5, ringBrightCount);
                // 局部反差：孤立小灯比周围背景明显更亮
                float contrast = centerVal - ringAvg;
                float minContrast = mix(0.26, 0.14, uNightWeight);
                float contrastMask = smoothstep(minContrast, minContrast + 0.32, contrast);
                float brightMask = smoothstep(uLumaThreshold, min(0.995, uLumaThreshold + 0.22), centerVal);

                float energy = brightMask * contrastMask * areaReject;
                if (energy <= 0.002) {
                    fragColor = vec4(0.0);
                    return;
                }

                // 保留并适度提纯灯具色相（红障碍灯出红芒、暖黄路灯出金芒、蓝滑行道灯出蓝芒）
                vec3 normCol = c / max(cPeak, 1.0e-4);
                float sat = cPeak - min(min(c.r, c.g), c.b);
                vec3 vivid = mix(normCol, pow(normCol, vec3(1.25)), smoothstep(0.08, 0.45, sat));
                fragColor = vec4(vivid * energy, energy);
            }
            """;

    /**
     * Pass 2（全屏 Screen Blend）：对半分辨率孤立亮点图做柔和大半径光学光晕 + 多轴光圈衍射星芒卷积。
     */
    private static final String STARBURST_FS = """
            #version 330 core
            in vec2 vUV;
            out vec4 fragColor;

            uniform sampler2D uHotspotTex;
            uniform vec2 uInvRes;
            uniform int uSpikeAxes;
            uniform int uDrawStarburst;
            uniform float uStarIntensity;
            uniform float uStarLengthPx;
            uniform float uHaloRadiusPx;

            void main() {
                vec3 center = texture(uHotspotTex, vUV).rgb;

                // ---- 1) 柔和多环光学光晕（为 Voxy 远景灯、火把、灯笼提供温润大气光环）----
                vec3 halo = center * 0.42;
                const vec2 RING8[8] = vec2[8](
                    vec2( 1.0,  0.0), vec2(-1.0,  0.0),
                    vec2( 0.0,  1.0), vec2( 0.0, -1.0),
                    vec2( 0.7071,  0.7071), vec2(-0.7071,  0.7071),
                    vec2( 0.7071, -0.7071), vec2(-0.7071, -0.7071)
                );
                // 内圈（紧密光晕）+ 外圈（柔和散射，旋转 22.5° 消除八角采样痕迹）
                vec2 r1 = uInvRes * (uHaloRadiusPx * 0.42);
                vec2 r2 = uInvRes * uHaloRadiusPx;
                vec3 innerSum = vec3(0.0);
                vec3 outerSum = vec3(0.0);
                for (int i = 0; i < 8; i++) {
                    vec2 d = RING8[i];
                    innerSum += texture(uHotspotTex, vUV + d * r1).rgb;
                    // 旋转 22.5°: cos=0.9239, sin=0.3827
                    vec2 dr = vec2(d.x * 0.9239 - d.y * 0.3827, d.x * 0.3827 + d.y * 0.9239);
                    outerSum += texture(uHotspotTex, vUV + dr * r2).rgb;
                }
                halo += innerSum * (0.52 / 8.0) + outerSum * (0.34 / 8.0);
                vec3 outCol = halo * 0.68;

                // ---- 2) 真实相机光圈衍射星芒（沿 N 条叶片轴双向步进卷积，含轻微色散）----
                if (uDrawStarburst != 0 && uSpikeAxes > 0 && uStarIntensity > 0.001) {
                    vec3 star = vec3(0.0);
                    float angleStep = 3.14159265 / float(uSpikeAxes);
                    // 略微斜置 15° 让 4/6/8 芒更像真实相机镜头而非呆板十字架
                    float baseAngle = 0.261799;
                    const int TAPS = 10;
                    for (int a = 0; a < 9; a++) {
                        if (a >= uSpikeAxes) {
                            break;
                        }
                        float theta = baseAngle + float(a) * angleStep;
                        vec2 dir = vec2(cos(theta), sin(theta)) * uInvRes;
                        for (int k = 1; k <= TAPS; k++) {
                            float f = float(k) / float(TAPS);
                            // 非线性步进：近灯芯密、芒尖远，10 步就能拉出顺滑长芒无断节
                            float distPx = uStarLengthPx * pow(f, 1.38);
                            float falloff = exp(-f * 3.1) * (1.0 - f * 0.85);
                            vec2 off = dir * distPx;
                            vec3 pPos = texture(uHotspotTex, vUV + off).rgb;
                            vec3 pNeg = texture(uHotspotTex, vUV - off).rgb;
                            // 轻微镜头色散：芒尖偏暖红、中段偏白、内侧略冷蓝
                            vec3 disp = vec3(1.0 + 0.14 * f, 1.0, 1.0 + 0.12 * (1.0 - f));
                            star += (pPos + pNeg) * falloff * disp;
                        }
                    }
                    // 轴数越多按 1/sqrt(axes) 温和归一，避免 9 叶片 18 芒过曝
                    float axisNorm = 1.0 / sqrt(float(uSpikeAxes));
                    outCol += star * (0.145 * axisNorm * uStarIntensity);
                }

                // 柔和软肩压顶（防止密集城市灯光区过曝发白），配合 Screen Blend 干净叠加
                outCol = outCol / (1.0 + 0.65 * outCol);
                outCol = min(outCol, vec3(0.92));
                if (max(max(outCol.r, outCol.g), outCol.b) < 1.0e-4) {
                    discard;
                }
                fragColor = vec4(outCol, 0.0);
            }
            """;

    private int extractProgram = -1;
    private int starburstProgram = -1;
    private int vao = -1;
    private int hotspotFbo = -1;
    private int hotspotTex = -1;
    private int hotspotWidth = -1;
    private int hotspotHeight = -1;

    private int eUniformSceneColor = -1;
    private int eUniformInvFullRes = -1;
    private int eUniformLumaThreshold = -1;
    private int eUniformRingRadiusPx = -1;
    private int eUniformNightWeight = -1;

    private int sUniformHotspotTex = -1;
    private int sUniformInvRes = -1;
    private int sUniformSpikeAxes = -1;
    private int sUniformDrawStarburst = -1;
    private int sUniformStarIntensity = -1;
    private int sUniformStarLengthPx = -1;
    private int sUniformHaloRadiusPx = -1;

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
            int vs1 = GlShaders.compile(GL20.GL_VERTEX_SHADER, "mcoo_ss_star_extract.vsh", FULLSCREEN_VS);
            int fs1 = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "mcoo_ss_star_extract.fsh", EXTRACT_FS);
            extractProgram = GlShaders.link("mcoo_ss_star_extract", vs1, fs1);
            eUniformSceneColor = GlStateManager._glGetUniformLocation(extractProgram, "uSceneColor");
            eUniformInvFullRes = GlStateManager._glGetUniformLocation(extractProgram, "uInvFullRes");
            eUniformLumaThreshold = GlStateManager._glGetUniformLocation(extractProgram, "uLumaThreshold");
            eUniformRingRadiusPx = GlStateManager._glGetUniformLocation(extractProgram, "uRingRadiusPx");
            eUniformNightWeight = GlStateManager._glGetUniformLocation(extractProgram, "uNightWeight");

            int vs2 = GlShaders.compile(GL20.GL_VERTEX_SHADER, "mcoo_ss_starburst.vsh", FULLSCREEN_VS);
            int fs2 = GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "mcoo_ss_starburst.fsh", STARBURST_FS);
            starburstProgram = GlShaders.link("mcoo_ss_starburst", vs2, fs2);
            sUniformHotspotTex = GlStateManager._glGetUniformLocation(starburstProgram, "uHotspotTex");
            sUniformInvRes = GlStateManager._glGetUniformLocation(starburstProgram, "uInvRes");
            sUniformSpikeAxes = GlStateManager._glGetUniformLocation(starburstProgram, "uSpikeAxes");
            sUniformDrawStarburst = GlStateManager._glGetUniformLocation(starburstProgram, "uDrawStarburst");
            sUniformStarIntensity = GlStateManager._glGetUniformLocation(starburstProgram, "uStarIntensity");
            sUniformStarLengthPx = GlStateManager._glGetUniformLocation(starburstProgram, "uStarLengthPx");
            sUniformHaloRadiusPx = GlStateManager._glGetUniformLocation(starburstProgram, "uHaloRadiusPx");

            vao = GlStateManager._glGenVertexArrays();
            if (extractProgram <= 0 || starburstProgram <= 0 || vao <= 0) {
                throw new IllegalStateException("屏幕空间星芒程序或 VAO 创建失败");
            }
            initialized = true;
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("[mcoo_light_iris_addon] 屏幕空间星芒/光晕 Pass 初始化失败", throwable);
            destroy();
            failed = true;
            return false;
        }
    }

    private boolean ensureHotspotTarget(int fullWidth, int fullHeight) {
        int halfW = Math.max(1, fullWidth / 2);
        int halfH = Math.max(1, fullHeight / 2);
        if (hotspotFbo > 0 && hotspotTex > 0 && hotspotWidth == halfW && hotspotHeight == halfH) {
            return true;
        }
        destroyHotspotTarget();
        int prevFbo = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            int tex = GlStateManager._genTexture();
            if (tex <= 0) {
                throw new IllegalStateException("hotspot glGenTextures 返回 0");
            }
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(tex);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA16F, halfW, halfH,
                    0, GL11.GL_RGBA, GL30.GL_HALF_FLOAT, (ByteBuffer) null);

            int fbo = GlStateManager.glGenFramebuffers();
            if (fbo <= 0) {
                throw new IllegalStateException("hotspot glGenFramebuffers 返回 0");
            }
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
            GlStateManager._glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                    GL11.GL_TEXTURE_2D, tex, 0);
            GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
            GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
            int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
            if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("hotspot FBO incomplete: 0x" + Integer.toHexString(status));
            }
            hotspotTex = tex;
            hotspotFbo = fbo;
            hotspotWidth = halfW;
            hotspotHeight = halfH;
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("[mcoo_light_iris_addon] 屏幕空间亮点提取 FBO 创建失败", throwable);
            destroyHotspotTarget();
            return false;
        } finally {
            GlStateManager._bindTexture(0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, prevFbo);
        }
    }

    public void render(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets) {
        if (!IrisAddonConfig.starburstWorldBlocksEnabled()) {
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
        if (screenTarget == null || !ensureHotspotTarget(width, height)) {
            return;
        }

        // 1080p 归一化比例：保证 1080p / 2K / 4K 屏幕下「最大屏幕尺寸」和芒长视觉观感完全一致！
        float resScale = height / 1080.0F;
        float minB = IrisAddonConfig.starburstMinBrightness();
        // minBrightness 0..15 -> 屏幕亮度门槛 0.42..0.84（默认 12 -> 0.756，精准抓取高亮灯具、忽略普通亮面）
        float lumaThreshold = 0.42F + (minB / 15.0F) * 0.42F;
        // 外环检测半径直接挂钩「最大屏幕尺寸」（1080p 基准 px × 分辨率比例）
        float ringRadiusPx = Math.max(4.0F, IrisAddonConfig.starburstMaxScreenPx() * 0.55F * resScale);
        int skyDarken = minecraft.level.getSkyDarken();
        float nightWeight = Math.max(0.0F, Math.min(1.0F, skyDarken / 11.0F));

        int blades = IrisAddonConfig.starburstApertureBlades();
        int spikeAxes = ((blades & 1) == 0) ? (blades / 2) : blades;
        float starLengthPx = 38.0F * IrisAddonConfig.starburstLength() * resScale;
        float haloRadiusPx = 11.0F * resScale;

        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            // 先把当前 mainRenderTarget（含 Voxy 远景低模灯与世界方块灯）拷入 sceneColorCopy（unit 4）
            IrisPipelineAccess.forceBindFramebuffer(screenTarget);
            if (!renderTargets.ensureSceneColorCopy(width, height)
                    || !renderTargets.copySceneColor(width, height)) {
                return;
            }

            GlStateManager._disableScissorTest();
            GlStateManager._disableDepthTest();
            GlStateManager._depthMask(false);
            GlStateManager._disableCull();

            // ---- Pass 1: 半分辨率孤立小亮点提取 -> hotspotFbo ----
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, hotspotFbo);
            GlStateManager._viewport(0, 0, hotspotWidth, hotspotHeight);
            GlStateManager._colorMask(0, 0xF);
            GlStateManager._disableBlend(0);

            GlStateManager._glUseProgram(extractProgram);
            GL20.glUniform1i(eUniformSceneColor, 4);
            GL20.glUniform2f(eUniformInvFullRes, 1.0F / width, 1.0F / height);
            GL20.glUniform1f(eUniformLumaThreshold, lumaThreshold);
            GL20.glUniform1f(eUniformRingRadiusPx, ringRadiusPx);
            GL20.glUniform1f(eUniformNightWeight, nightWeight);

            GlStateManager._glBindVertexArray(vao);
            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);

            // ---- Pass 2: 柔和光晕 + 多轴光圈星芒 -> Screen Blend 叠加回 mainRenderTarget ----
            IrisPipelineAccess.forceBindFramebuffer(screenTarget);
            GlStateManager._viewport(0, 0, width, height);
            GlStateManager._colorMask(0, 0x7);
            GlStateManager._enableBlend(0);
            GlStateManager._blendFuncSeparate(
                    GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR,
                    GL11.GL_ZERO, GL11.GL_ONE);

            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(hotspotTex);

            GlStateManager._glUseProgram(starburstProgram);
            GL20.glUniform1i(sUniformHotspotTex, 0);
            GL20.glUniform2f(sUniformInvRes, 1.0F / width, 1.0F / height);
            GL20.glUniform1i(sUniformSpikeAxes, spikeAxes);
            GL20.glUniform1i(sUniformDrawStarburst, IrisAddonConfig.starburstEnabled() ? 1 : 0);
            GL20.glUniform1f(sUniformStarIntensity, IrisAddonConfig.starburstIntensity());
            GL20.glUniform1f(sUniformStarLengthPx, starLengthPx);
            GL20.glUniform1f(sUniformHaloRadiusPx, haloRadiusPx);

            GlStateManager._glBindVertexArray(vao);
            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);

            if (!loggedFirstDraw) {
                loggedFirstDraw = true;
                LOGGER.info("[mcoo_light_iris_addon] 屏幕空间孤立亮点星芒/光晕 Pass 已激活（兼容 Voxy 远景低模）："
                                + "half={}x{} lumaThresh={} ringRadiusPx={} blades={} axes={} starLenPx={}",
                        hotspotWidth, hotspotHeight,
                        String.format("%.2f", lumaThreshold),
                        String.format("%.1f", ringRadiusPx),
                        blades, spikeAxes, String.format("%.1f", starLengthPx));
            }
        } catch (Throwable throwable) {
            LOGGER.error("[mcoo_light_iris_addon] 屏幕空间星芒/光晕 Pass 绘制失败（已捕获）", throwable);
        } finally {
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glUseProgram(0);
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

    private void destroyHotspotTarget() {
        if (hotspotFbo > 0) {
            try {
                GlStateManager._glDeleteFramebuffers(hotspotFbo);
            } catch (Throwable ignored) {
            }
            hotspotFbo = -1;
        }
        if (hotspotTex > 0) {
            try {
                GlStateManager._deleteTexture(hotspotTex);
            } catch (Throwable ignored) {
            }
            hotspotTex = -1;
        }
        hotspotWidth = -1;
        hotspotHeight = -1;
    }

    public void destroy() {
        destroyHotspotTarget();
        if (extractProgram > 0) {
            try {
                GlStateManager.glDeleteProgram(extractProgram);
            } catch (Throwable ignored) {
            }
            extractProgram = -1;
        }
        if (starburstProgram > 0) {
            try {
                GlStateManager.glDeleteProgram(starburstProgram);
            } catch (Throwable ignored) {
            }
            starburstProgram = -1;
        }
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
