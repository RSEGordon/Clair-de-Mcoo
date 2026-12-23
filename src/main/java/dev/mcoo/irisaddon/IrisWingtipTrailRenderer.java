package dev.mcoo.irisaddon;

import dev.mcoo.irisaddon.graphics.ShaderSource;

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
    private static final Logger LOGGER = LoggerFactory.getLogger("Clair de Mcoo");

    private static final int RIBBON_FLOATS = 12;
    private static final int INITIAL_RIBBON_VERTICES = 8192;

    private static final int VOL_FLOATS = 30;
    private static final int INITIAL_VOL_VERTICES = 8192;
    private static final float VOL_MERGE_SPACING = 4.2F;
    private static final int PRISM_SIDES = 6;

    // =========================================================================
    // Pass 1 Shaders: 丝滑翼尖扰流（带 depthtex0 玩家遮挡 + 干净交棒给尾迹云）
    // =========================================================================

    private static final String RIBBON_VS = ShaderSource.load("effects/wingtip/ribbon.vsh");

    private static final String RIBBON_FS = ShaderSource.load("effects/wingtip/ribbon.fsh");

    // =========================================================================
    // Pass 2 Shaders: 真 3D 光线步进蓬松体积尾迹云（Complementary 风格柔雾积云）
    // =========================================================================

    private static final String VOL_VS = ShaderSource.load("effects/wingtip/vol.vsh");

    private static final String VOL_FS = ShaderSource.load("effects/wingtip/vol.fsh");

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
            GlStateManager._vertexAttribPointer(7, 4, GL11.GL_FLOAT, false, vStride, 26L * Float.BYTES);
            GlStateManager._enableVertexAttribArray(7);

            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);

            if (ribbonProgram <= 0 || volProgram <= 0 || ribbonVao <= 0 || volVao <= 0) {
                throw new IllegalStateException("翼尖扰流 / 体积尾迹云 GPU 资源创建失败");
            }
            initialized = true;
            return true;
        } catch (Throwable throwable) {
            LOGGER.error("[clair_de_mcoo] 翼尖扰流 / 体积尾迹云渲染器初始化失败", throwable);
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
                    LOGGER.info("[clair_de_mcoo] 翼尖扰流丝带 Pass 已激活：ribbons={} verts={} cloudY={} playerOcc={} cloudOcc={}",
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
                    LOGGER.info("[clair_de_mcoo] 真 3D 蓬松体积尾迹云 Pass 已激活：verts={} cloudY={} "
                                    + "playerOcc={} contrail={} width={} length={}",
                            volVerts, IrisPipelineAccess.shaderCloudHeight(), voxelReady,
                            IrisAddonConfig.flymeContrailAmount(),
                            IrisAddonConfig.flymeTrailWidth(),
                            IrisAddonConfig.flymeTrailLength());
                }
            }
        } catch (Throwable throwable) {
            LOGGER.error("[clair_de_mcoo] 翼尖扰流 / 体积尾迹云绘制失败（已捕获）", throwable);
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
            if (ribbon.samples.size() < 2
                    || ribbon.samples.getFirst().smokeMode
                    || ribbon.samples.getFirst().contrailFactor > .008f) {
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
                    float minSpacing = s.smokeMode
                            ? (age < 0.18F ? 1.1F : 2.6F)
                            : (age < 0.14F ? 1.8F : VOL_MERGE_SPACING);
                    if (!scratchVolNodes.isEmpty() && !isLast && (s.arcLength - lastAcceptedArc) < minSpacing) {
                        continue;
                    }
                    deformedCamRelPos(s, ribbon.seed, eye, nowSec, posScratch);
                    float radius = s.smokeMode
                            ? computeSmokeVolumeRadius(s, age, widthScale)
                            : computeContrailVolumeRadius(s, age, widthScale);
                    proximity=Math.max(proximity,radius/Math.max(1f,posScratch.length()));
                    float tailCap = Math.min(1.0F, (float) (i - segStart) / Math.max(1.0F, (segLen - 1) * 0.16F));
                    float cr = ((s.smokeRgb >>> 16) & 0xFF) / 255.0F;
                    float cg = ((s.smokeRgb >>> 8) & 0xFF) / 255.0F;
                    float cb = (s.smokeRgb & 0xFF) / 255.0F;
                    scratchVolNodes.add(new VolNode(
                            posScratch.x, posScratch.y, posScratch.z,
                            radius, age, s.arcLength, s.contrailFactor, tailCap, s.intensity,
                            cr, cg, cb, s.smokeMode ? 1.0F : 0.0F));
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
        if (nodes.size() < 3) {
            return emitVolumetricChainRaw(nodes, seed, vertices, u0, v0, u1, v1, ring0, ring1);
        }
        // The collector deliberately keeps sparse, distance-based samples so a
        // long flight does not exhaust the history. Rebuild a short Hermite
        // chain here; the volume then follows a continuous aircraft turn while
        // preserving the original samples' age and expansion values.
        List<VolNode> smooth = new ArrayList<>(nodes.size() * 3);
        for (int i = 0; i < nodes.size() - 1; i++) {
            VolNode a = nodes.get(i);
            VolNode b = nodes.get(i + 1);
            float dx = b.x - a.x, dy = b.y - a.y, dz = b.z - a.z;
            float distance = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            int steps = Math.clamp((int) Math.ceil(distance / 0.72F), 2, 6);
            VolNode prev = nodes.get(Math.max(0, i - 1));
            VolNode next = nodes.get(Math.min(nodes.size() - 1, i + 2));
            Vector3f ta = tangent(prev, b);
            Vector3f tb = tangent(a, next);
            for (int j = i == 0 ? 0 : 1; j <= steps; j++) {
                float t = j / (float) steps;
                float tt = t * t, ttt = tt * t;
                float h00 = 2 * ttt - 3 * tt + 1;
                float h10 = ttt - 2 * tt + t;
                float h01 = -2 * ttt + 3 * tt;
                float h11 = ttt - tt;
                float mx = h10 * ta.x * distance;
                float my = h10 * ta.y * distance;
                float mz = h10 * ta.z * distance;
                float nx = h11 * tb.x * distance;
                float ny = h11 * tb.y * distance;
                float nz = h11 * tb.z * distance;
                smooth.add(new VolNode(
                        h00 * a.x + mx + h01 * b.x + nx,
                        h00 * a.y + my + h01 * b.y + ny,
                        h00 * a.z + mz + h01 * b.z + nz,
                        a.radius + (b.radius - a.radius) * t,
                        a.age + (b.age - a.age) * t,
                        a.arc + (b.arc - a.arc) * t,
                        a.contrail + (b.contrail - a.contrail) * t,
                        a.tailCap + (b.tailCap - a.tailCap) * t,
                        a.intensity + (b.intensity - a.intensity) * t,
                        a.r + (b.r - a.r) * t,
                        a.g + (b.g - a.g) * t,
                        a.b + (b.b - a.b) * t,
                        a.smokeMode + (b.smokeMode - a.smokeMode) * t));
            }
        }
        return emitVolumetricChainRaw(smooth, seed, vertices, u0, v0, u1, v1, ring0, ring1);
    }

    private static Vector3f tangent(VolNode previous, VolNode next) {
        Vector3f t = new Vector3f(next.x - previous.x, next.y - previous.y, next.z - previous.z);
        return t.lengthSquared() > 1.0E-8F ? t.normalize() : new Vector3f(0, 0, 1);
    }

    private int emitVolumetricChainRaw(List<VolNode> nodes, float seed, int vertices,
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
                .put(seed).put(a.intensity).put(b.intensity)
                .put(0.5F * (a.r + b.r)).put(0.5F * (a.g + b.g)).put(0.5F * (a.b + b.b))
                .put(0.5F * (a.smokeMode + b.smokeMode));
    }

    private static float computeVortexHalfWidth(IrisWingtipTrailCollector.TrailSample s, float ageNorm, float widthScale) {
        float vortexTaper = 1.0F - 0.35F * smoothstep(0.48F, 1.0F, ageNorm);
        return s.baseRadius * (1.25F + 3.6F * (float) Math.pow(ageNorm, 0.72D)) * vortexTaper * widthScale;
    }

    private static float computeSmokeVolumeRadius(IrisWingtipTrailCollector.TrailSample s, float ageNorm, float widthScale) {
        float targetRadius = Math.max(2.10F, Math.min(3.60F, s.wingSpan * 0.28F));
        float expand = (float) Math.pow(smoothstep(0.0F, 0.28F, ageNorm), 0.72D);
        float lateSpread = 1.0F + 0.42F * smoothstep(0.32F, 1.0F, ageNorm);
        return (s.baseRadius + targetRadius * expand * lateSpread) * widthScale;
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
                           float arc, float contrail, float tailCap, float intensity,
                           float r, float g, float b, float smokeMode) {
    }
}
