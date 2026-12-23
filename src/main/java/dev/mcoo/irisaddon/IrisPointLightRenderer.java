package dev.mcoo.irisaddon;

import dev.mcoo.irisaddon.graphics.ShaderSource;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.textures.GpuTexture;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.RenderTargets;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import org.joml.Matrix3f;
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
 * 飞机点光源屏幕空间光晕 Pass（Round 2B）。
 *
 * <h2>为什么不用原版 3D 圆片</h2>
 * <p>{@code flymetothemcoo} 的 {@code submitFlare} 画的是一个 3D 平面圆片（billboard quad）。
 * 圆片一半埋在机翼/机身里，光栅化时被深度缓冲裁掉，于是出现“被机翼切掉的半月形硬边”。
 * 本 Pass 改成<b>屏幕空间 2D 光晕</b> + <b>9 点小圆盘深度可见性</b>：</p>
 * <ul>
 *   <li>在片元里围绕灯泡中心取样 9 个 {@code depthtex0} 线性深度（中心 + 8 个圆周点，
 *       物理灯泡半径投影后约 1.5..4.5 px）；</li>
 *   <li>{@code visibility = 通过点数 / 9}：灯泡露出时整颗光晕完整浮现，绕到机翼/机身/建筑后面时
 *       整颗光晕按比例淡出，<b>既不会被 2 厘米外的机翼切出硬边，也绝不穿模透出机身</b>；</li>
 *   <li>深度必须采样 Iris {@code depthtex0}（{@code targets.getDepthTexture()}）：飞机模型与玻璃的
 *       深度都在 depthtex0 里，用 depthtex1（不透明）会把机身当成不存在。</li>
 * </ul>
 *
 * <h2>着色</h2>
 * <p>高亮白热灯芯 {@code exp(-r²·20)} + 鲜艳饱和色光环 {@code exp(-r²·4.2)} +
 * 柔和宽幅大气散射 {@code exp(-r²·1.15)}；只有较大的外部航空灯（{@code max(width,height) ≥ 0.45}）
 * 才叠加克制的横向镜头炫光，驾驶室小指示灯保持精致。混合用 Screen Blend
 * （{@code GL_ONE, GL_ONE_MINUS_SRC_COLOR}）+ 柔和软肩限幅，颜色写掩码 {@code 0x7}，无黑边、不过曝。</p>
 */
public final class IrisPointLightRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger(McooLightIrisAddon.MOD_ID);

    /** 每顶点：clipXY(2) + uv(2) + rgb(3) + intensity(1) + bulbPx(1) + lightDepth(1) + centerUv(2)
     *  + worldHalf(1) + starburstWeight(1) + starburstOnly(1) + quadScale(1) + areaLamp(1)。 */
    private static final int FLOATS_PER_VERTEX = 17;
    private static final int VERTICES_PER_LIGHT = 6;
    /** 灯泡自身深度容差（格），避免灯座/灯罩表面 Z-fighting。 */
    private static final float DEPTH_BIAS = 0.14F;
    /** 光晕最小/最大屏幕半径（像素），保证远处不消失、近处不撑爆全屏。 */
    private static final float MIN_RADIUS_PX = 2.0F;
    private static final float MAX_RADIUS_FRACTION = 0.26F;
    /** 飞机航空灯相对原版 flare 的半径系数：保持精致航空灯比例，避免近景变成巨大白棉球。 */
    private static final float HALO_RADIUS_SCALE = 0.42F;
    /** 地面载具（汽车大灯/尾灯/刹车灯/转向灯）真实灯罩面光源比例：贴合灯罩尺寸且不外溢穿模。 */
    private static final float GROUND_HALO_RADIUS_SCALE = 0.68F;
    private static final float MIN_BULB_PX = 1.0F;
    private static final float MAX_BULB_PX = 2.6F;
    private static final float MAX_AREA_BULB_PX = 5.5F;
    /** Round 4: 只有屏幕投影直径不超过这么多像素的小灯才允许星芒。 */
    private static final float STARBURST_MAX_SCREEN_DIAMETER_PX = 42.0F;
    /** Round 4: 只有世界包围半径不超过这么多格的小灯/灯罩才允许星芒。 */
    private static final float STARBURST_MAX_WORLD_RADIUS = 0.95F;
    /** Round 4: 小灯的星芒四边形至少这么大（像素），否则远处只剩 2 px 光点看不到芒。 */
    private static final float STARBURST_MIN_RADIUS_PX = 17.0F;
    /** Round 4: 飞机外部航空灯也要有足够像素让芒尖展开（光晕仍保持物理大小）。 */
    private static final float STARBURST_MIN_FLYME_RADIUS_PX = 18.0F;

    private static final String VERTEX_SHADER = ShaderSource.load("lighting/point.vsh");

    private static final String FRAGMENT_SHADER = ShaderSource.load("lighting/point.fsh");

    private int program = -1;
    private int vao = -1;
    private int vbo = -1;
    private boolean initialized;
    private boolean failed;

    private int uniformSceneDepth = -1;
    private int uniformInvProj = -1;
    private int uniformResolution = -1;
    private int uniformReverseZ = -1;
    private int uniformBias = -1;
    private int uniformStarburstEnabled = -1;
    private int uniformSpikeCount = -1;
    private int uniformStarburstIntensity = -1;
    private int uniformStarburstLength = -1;
    private int uniformPhoto, uniformSourceCount;
    private int uniformGlassCheck, uniformInvView, uniformGridOrigin, uniformGridBase, uniformPhotoGrid, uniformOpaqueDepth;

    private float[] vertices = new float[0];
    private FloatBuffer uploadBuffer = BufferUtils.createFloatBuffer(0);
    private final FloatBuffer matrixBuffer = BufferUtils.createFloatBuffer(16);

    private boolean loggedFirstDraw;
    private boolean loggedDepthUnavailable;
    private boolean loggedFallbackProjection;
    private boolean loggedGlError;

    public boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        if (failed) {
            return false;
        }
        try {
            int vertexShader = compileShader(GL20.GL_VERTEX_SHADER, "mcoo_iris_pointlight.vsh", VERTEX_SHADER);
            int fragmentShader = compileShader(GL20.GL_FRAGMENT_SHADER, "mcoo_iris_pointlight.fsh", FRAGMENT_SHADER);
            program = linkProgram("mcoo_iris_pointlight", vertexShader, fragmentShader);
            uniformSceneDepth = GlStateManager._glGetUniformLocation(program, "uSceneDepth");
            uniformInvProj = GlStateManager._glGetUniformLocation(program, "uInvProj");
            uniformResolution = GlStateManager._glGetUniformLocation(program, "uResolution");
            uniformReverseZ = GlStateManager._glGetUniformLocation(program, "uReverseZ");
            uniformBias = GlStateManager._glGetUniformLocation(program, "uBias");
            uniformStarburstEnabled = GlStateManager._glGetUniformLocation(program, "uStarburstEnabled");
            uniformSpikeCount = GlStateManager._glGetUniformLocation(program, "uSpikeCount");
            uniformStarburstIntensity = GlStateManager._glGetUniformLocation(program, "uStarburstIntensity");
            uniformStarburstLength = GlStateManager._glGetUniformLocation(program, "uStarburstLength");
            uniformPhoto = GL20.glGetUniformLocation(program, "uPhoto");
            uniformSourceCount = GL20.glGetUniformLocation(program, "uSourceCount");
            uniformGlassCheck = GL20.glGetUniformLocation(program, "uGlassCheck");
            uniformInvView = GL20.glGetUniformLocation(program, "uInvView");
            uniformGridOrigin = GL20.glGetUniformLocation(program, "uGridOrigin");
            uniformGridBase = GL20.glGetUniformLocation(program, "uGridBase");
            uniformPhotoGrid = GL20.glGetUniformLocation(program, "uPhotoGrid");
            uniformOpaqueDepth = GL20.glGetUniformLocation(program, "uOpaqueDepth");
            if (program <= 0 || uniformSceneDepth < 0 || uniformInvProj < 0
                    || uniformResolution < 0 || uniformReverseZ < 0 || uniformBias < 0
                    || uniformStarburstEnabled < 0 || uniformSpikeCount < 0
                    || uniformStarburstIntensity < 0 || uniformStarburstLength < 0) {
                throw new IllegalStateException("IrisPointLightRenderer uniform/program 缺失");
            }
            vao = GlStateManager._glGenVertexArrays();
            vbo = GlStateManager._glGenBuffers();
            if (vao <= 0 || vbo <= 0) {
                throw new IllegalStateException("IrisPointLightRenderer VAO/VBO 创建失败");
            }
            int stride = FLOATS_PER_VERTEX * Float.BYTES;
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GlStateManager._vertexAttribPointer(0, 2, GL11.GL_FLOAT, false, stride, 0L);
            GlStateManager._vertexAttribPointer(1, 2, GL11.GL_FLOAT, false, stride, 2L * Float.BYTES);
            GlStateManager._vertexAttribPointer(2, 3, GL11.GL_FLOAT, false, stride, 4L * Float.BYTES);
            GlStateManager._vertexAttribPointer(3, 1, GL11.GL_FLOAT, false, stride, 7L * Float.BYTES);
            GlStateManager._vertexAttribPointer(4, 1, GL11.GL_FLOAT, false, stride, 8L * Float.BYTES);
            GlStateManager._vertexAttribPointer(5, 1, GL11.GL_FLOAT, false, stride, 9L * Float.BYTES);
            GlStateManager._vertexAttribPointer(6, 2, GL11.GL_FLOAT, false, stride, 10L * Float.BYTES);
            GlStateManager._vertexAttribPointer(7, 1, GL11.GL_FLOAT, false, stride, 12L * Float.BYTES);
            GlStateManager._vertexAttribPointer(8, 1, GL11.GL_FLOAT, false, stride, 13L * Float.BYTES);
            GlStateManager._vertexAttribPointer(9, 1, GL11.GL_FLOAT, false, stride, 14L * Float.BYTES);
            GlStateManager._vertexAttribPointer(10, 1, GL11.GL_FLOAT, false, stride, 15L * Float.BYTES);
            GlStateManager._vertexAttribPointer(11, 1, GL11.GL_FLOAT, false, stride, 16L * Float.BYTES);
            for (int i = 0; i <= 11; i++) {
                GlStateManager._enableVertexAttribArray(i);
            }
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);

            initialized = true;
            LOGGER.info("[clair_de_mcoo] IrisPointLightRenderer: 屏幕空间飞机灯光晕程序编译完成 "
                    + "(program={}, vao={}, vbo={}, depthBias={}, 9-point disc visibility)", program, vao, vbo, DEPTH_BIAS);
            return true;
        } catch (Throwable throwable) {
            failed = true;
            LOGGER.error("[clair_de_mcoo] IrisPointLightRenderer 初始化失败，飞机灯光晕停用", throwable);
            destroy();
            return false;
        }
    }

    /** 在 final pass 之后绘制本帧全部点光源。 */
    public void render(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets, GpuVoxelGrid grid) {
        List<IrisPointLightCollector.PointLight> lights = IrisPointLightCollector.candidates();
        if (pipeline == null || renderTargets == null) {
            return;
        }
        try {
            renderCandidates(pipeline, renderTargets, grid, lights);
        } finally {
            IrisPointLightCollector.clear();
        }
    }

    void renderCandidates(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets, GpuVoxelGrid grid,
                          List<IrisPointLightCollector.PointLight> lights) {
        boolean photoPoints = HdrPhotoFrame.needsPoints();
        if (lights.isEmpty() && !photoPoints) return;
        boolean flymeLights = IrisAddonConfig.flymeEnabled()
                && IrisAddonConfig.flymeFlareIntensity() > 0.0F;
        boolean starburstLights = IrisAddonConfig.starburstEnabled();
        boolean worldBlockLights = IrisAddonConfig.starburstWorldBlocksEnabled() || IrisAddonConfig.bloomWorldBlockHaloEnabled();
        if (!flymeLights && !starburstLights && !worldBlockLights && !photoPoints && !IrisAddonConfig.fireworksEnabled()) {
            return;
        }
        if (!ensureInitialized()) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.gameRenderer == null) {
            return;
        }
        RenderTarget mainTarget = minecraft.gameRenderer.mainRenderTarget();
        Camera camera = minecraft.gameRenderer.mainCamera();
        if (mainTarget == null || camera == null || mainTarget.width <= 0 || mainTarget.height <= 0) {
            return;
        }
        int width = mainTarget.width;
        int height = mainTarget.height;
        RenderTargets targets = IrisPipelineAccess.renderTargets(pipeline);
        if (targets == null) {
            return;
        }
        // IMPORTANT (Round 2B): the aircraft model and its glass live in depthtex0.
        // depthtex1 (opaque-only) would treat the hull as nonexistent and let halos bleed through it.
        GpuTexture depthTexture = targets.getDepthTexture();
        if (!(depthTexture instanceof GlTexture glDepth) || glDepth.glId() <= 0 || depthTexture.isClosed()) {
            if (!loggedDepthUnavailable) {
                loggedDepthUnavailable = true;
                LOGGER.warn("[clair_de_mcoo] IrisPointLightRenderer: depthtex0 不可用: {}",
                        IrisPipelineAccess.describeTexture(depthTexture));
            }
            return;
        }
        int depthId = glDepth.glId();

        Matrix4fc projection = IrisPipelineAccess.projection();
        boolean reverseZ = IrisPipelineAccess.reverseZ(pipeline);
        if (projection == null || !finite(projection)) {
            projection = fallbackProjection(camera, width, height);
            reverseZ = false;
            if (!loggedFallbackProjection) {
                loggedFallbackProjection = true;
                LOGGER.warn("[clair_de_mcoo] IrisPointLightRenderer: Iris 捕获投影矩阵不可用，改用 Camera FOV 标准 Z 投影");
            }
        }
        Matrix4f inverseProjection;
        try {
            inverseProjection = new Matrix4f(projection).invert();
        } catch (Throwable throwable) {
            return;
        }
        Matrix4f viewMatrix = IrisPipelineAccess.viewMatrix(camera);

        int drawn = buildVertices(lights, projection, viewMatrix, width, height, null, null);
        if (drawn <= 0 && !photoPoints) {
            return;
        }
        int vertexCount = drawn * VERTICES_PER_LIGHT;

        int previousFramebuffer = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        GlFramebuffer screenTarget = renderTargets.screenFramebuffer();
        if (screenTarget == null) {
            return;
        }
        try {
            IrisPipelineAccess.forceBindFramebuffer(screenTarget);
            GlStateManager._viewport(0, 0, width, height);
            GlStateManager._disableScissorTest();

            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(depthId);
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
                    GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR,
                    GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR);

            GlStateManager._glUseProgram(program);
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            if (drawn > 0) upload(vertexCount);

            matrixBuffer.clear();
            inverseProjection.get(matrixBuffer);
            GL20.glUniformMatrix4fv(uniformInvProj, false, matrixBuffer);
            GL20.glUniform1i(uniformSceneDepth, 0);
            GL20.glUniform1i(uniformPhotoGrid, 5);
            GL20.glUniform1i(uniformOpaqueDepth, 1);
            GL20.glUniform2f(uniformResolution, (float) width, (float) height);
            GL20.glUniform1i(uniformReverseZ, reverseZ ? 1 : 0);
            GL20.glUniform1f(uniformBias, DEPTH_BIAS);
            GL20.glUniform1i(uniformStarburstEnabled, IrisAddonConfig.starburstEnabled() ? 1 : 0);
            GL20.glUniform1i(uniformSpikeCount, IrisAddonConfig.starburstSpikeCount());
            GL20.glUniform1f(uniformStarburstIntensity, IrisAddonConfig.starburstIntensity());
            GL20.glUniform1f(uniformStarburstLength, IrisAddonConfig.starburstLength());

            if (drawn > 0) GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, vertexCount);
            var scene = HdrPhotoFrame.scene();
            if (scene != null || photoPoints) {
                int previousGrid = 0, previousDepth = 0;
                boolean glass = false;
                try {
                    var opaque = targets.getDepthTextureNoTranslucents();
                    if (grid != null && grid.isReady() && opaque instanceof GlTexture tex && !tex.isClosed()
                            && tex.glId() > 0 && tex.glId() != depthId) {
                        var eye = camera.position();
                        matrixBuffer.clear();
                        new Matrix4f(viewMatrix).invert().get(matrixBuffer);
                        GL20.glUniformMatrix4fv(uniformInvView, false, matrixBuffer);
                        GL20.glUniform3f(uniformGridOrigin,(float)(eye.x-grid.minBlockX()),
                                (float)(eye.y-grid.minBlockY()),(float)(eye.z-grid.minBlockZ()));
                        GL20.glUniform3i(uniformGridBase,grid.texelBaseX(),grid.texelBaseY(),grid.texelBaseZ());
                        GL13.glActiveTexture(GL13.GL_TEXTURE1);
                        previousDepth = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
                        GL11.glBindTexture(GL11.GL_TEXTURE_2D,tex.glId());
                        GL13.glActiveTexture(GL13.GL_TEXTURE5);
                        previousGrid = GL11.glGetInteger(GL12.GL_TEXTURE_BINDING_3D);
                        GL11.glBindTexture(GL12.GL_TEXTURE_3D,grid.textureId());
                        GL13.glActiveTexture(GL13.GL_TEXTURE0);
                        glass = true;
                        GL20.glUniform1i(uniformGlassCheck,1);
                    }
                    if (scene != null && drawn > 0) scene.draw(uniformPhoto, 1, vertexCount);
                    if (photoPoints) exportPoints(projection, viewMatrix, width, height);
                } finally {
                    if (glass) {
                        GL20.glUniform1i(uniformGlassCheck,0);
                        GL13.glActiveTexture(GL13.GL_TEXTURE5);
                        GL11.glBindTexture(GL12.GL_TEXTURE_3D,previousGrid);
                        GL13.glActiveTexture(GL13.GL_TEXTURE1);
                        GL11.glBindTexture(GL11.GL_TEXTURE_2D,previousDepth);
                        GL13.glActiveTexture(GL13.GL_TEXTURE0);
                    }
                }
            }

            int glError = IrisPipelineAccess.drainGlErrors();
            if (glError != 0 && !loggedGlError) {
                loggedGlError = true;
                LOGGER.warn("[clair_de_mcoo] IrisPointLightRenderer 产生 GL 错误：0x{}",
                        Integer.toHexString(glError));
            }
            if (!loggedFirstDraw) {
                loggedFirstDraw = true;
                LOGGER.info("[clair_de_mcoo] 飞机点光源 Pass 已激活：lights={} drawn={} vertices={} "
                                + "depthSource=depthtex0(id={}) target={}x{} reverseZ={} bias={} "
                                + "flareIntensity={} flareScale={} starburst={} spikes={} intensity={} length={}",
                        lights.size(), drawn, vertexCount, depthId, width, height, reverseZ, DEPTH_BIAS,
                        IrisAddonConfig.flymeFlareIntensity(), IrisAddonConfig.flymeFlareScale(),
                        IrisAddonConfig.starburstEnabled(), IrisAddonConfig.starburstSpikeCount(),
                        IrisAddonConfig.starburstIntensity(), IrisAddonConfig.starburstLength());
            }
        } catch (Throwable throwable) {
            LOGGER.error("[clair_de_mcoo] 飞机点光源 Pass 绘制失败（已捕获，不影响 HUD/GUI）", throwable);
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

    private void upload(int vertexCount) {
        int floats = vertexCount * FLOATS_PER_VERTEX;
        if (uploadBuffer.capacity() < floats) uploadBuffer = BufferUtils.createFloatBuffer(Math.max(floats, 512));
        uploadBuffer.clear();
        uploadBuffer.put(vertices, 0, floats).flip();
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, uploadBuffer, GL15.GL_STREAM_DRAW);
    }

    private void exportPoints(Matrix4fc projection, Matrix4f view, int width, int height) {
        var frame = HdrPhotoFrame.current();
        var lights = IrisPointLightCollector.photoLights();
        if (lights.isEmpty()) return;
        try {
            for (var entry : frame.stars.entrySet()) {
                var lens = entry.getKey();
                if (lens.intensity() == 0) continue;
                int count = buildVertices(lights, projection, view, width, height, lens, null);
                if (count == 0) continue;
                upload(count * VERTICES_PER_LIGHT);
                GL20.glUniform1i(uniformStarburstEnabled, 1);
                GL20.glUniform1i(uniformSpikeCount, lens.spikes());
                GL20.glUniform1f(uniformStarburstIntensity, lens.intensity());
                GL20.glUniform1f(uniformStarburstLength, lens.length());
                entry.getValue().draw(uniformPhoto, 2, count * VERTICES_PER_LIGHT);
            }
            if (frame.wantsSources) {
                int count = buildVertices(lights, projection, view, width, height, null, frame.sources);
                if (count == 0) return;
                upload(count * VERTICES_PER_LIGHT);
                var target = frame.visibilityTarget();
                GL20.glUniform1f(uniformSourceCount, count);
                GlStateManager._viewport(0, 0, count, 1);
                target.draw(uniformPhoto, 3, count * VERTICES_PER_LIGHT);
            }
        } finally {
            GlStateManager._viewport(0, 0, width, height);
            GL20.glUniform1i(uniformStarburstEnabled, IrisAddonConfig.starburstEnabled() ? 1 : 0);
            GL20.glUniform1i(uniformSpikeCount, IrisAddonConfig.starburstSpikeCount());
            GL20.glUniform1f(uniformStarburstIntensity, IrisAddonConfig.starburstIntensity());
            GL20.glUniform1f(uniformStarburstLength, IrisAddonConfig.starburstLength());
        }
    }

    private float[] density = new float[0];
    private final int[] worldOffsets = new int[IrisPointLightCollector.CAPACITY];

    // Deposit each world lamp into a coarse screen grid. Bilinear weights make
    // attenuation continuous as the camera pans. Other lamp types are independent.
    private void balanceWorldLights(int count, int width, int height) {
        if (count < 2) return;
        float cell = Math.max(6f, height / 135f);
        int stride = (int)(width / cell) + 3;
        int size = stride * ((int)(height / cell) + 3);
        if (density.length < size) density = new float[size];
        else java.util.Arrays.fill(density, 0, size, 0f);
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < count; i++) {
                int offset = worldOffsets[i];
                float x = vertices[offset + 10] * width / cell + 1;
                float y = vertices[offset + 11] * height / cell + 1;
                if (x < 0 || y < 0 || x >= stride - 1 || y >= size / stride - 1) continue;
                int k = (int)y * stride + (int)x;
                float u = x - (int)x, v = y - (int)y;
                float a = (1-u)*(1-v), b = u*(1-v), c = (1-u)*v, d = u*v;
                if (pass == 0) {
                    density[k] += a; density[k+1] += b;
                    density[k+stride] += c; density[k+stride+1] += d;
                } else {
                    float total = a*density[k] + b*density[k+1] + c*density[k+stride] + d*density[k+stride+1];
                    float neighbours = Math.max(0f, total - (a*a + b*b + c*c + d*d));
                    float gain = 1f / (1f + neighbours);
                    for (int j = 0; j < VERTICES_PER_LIGHT; j++) vertices[offset + j*FLOATS_PER_VERTEX + 7] *= gain;
                }
            }
        }
    }

    /**
     * 把每颗灯展成 6 个屏幕空间顶点：中心投影到 NDC，半径按该深度的“每单位像素数”换算，
     * 保证近处/远处视觉尺寸自然协调。
     *
     * @return 真正写入的灯数
     */
    private int buildVertices(List<IrisPointLightCollector.PointLight> lights, Matrix4fc projection,
                              Matrix4f viewMatrix, int width, int height, ClairHdrApiV2.Lens lens,
                              List<ClairHdrApiV2.Source> sources) {
        int floatCount = lights.size() * VERTICES_PER_LIGHT * FLOATS_PER_VERTEX;
        if (vertices.length < floatCount) {
            vertices = new float[floatCount];
        }
        float maxRadius = MAX_RADIUS_FRACTION * height;
        float halfWidthPx = width * 0.5F;
        float halfHeightPx = height * 0.5F;
        boolean starburstEnabled = lens != null || sources != null || IrisAddonConfig.starburstEnabled();
        boolean worldBlockLights = IrisAddonConfig.bloomWorldBlockHaloEnabled();
        boolean flymeLights = IrisAddonConfig.flymeEnabled()
                && IrisAddonConfig.flymeFlareIntensity() > 0.0F;
        float starLength = lens == null ? IrisAddonConfig.starburstLength() : lens.length();
        int index = 0;
        int drawn = 0;
        int worldCount = 0;
        Vector4f view4 = new Vector4f();
        Vector4f clip = new Vector4f();
        for (IrisPointLightCollector.PointLight light : lights) {
            boolean starOnly = light.starburstOnly();
            boolean worldBlock = !starOnly && light.applySizeThreshold();
            boolean allowStar = starburstEnabled && light.starburstWeight() > 0.0F;
            if (light.firework() && !IrisAddonConfig.fireworkHaloEnabled() && !allowStar && sources == null) continue;
            if (starOnly) {
                // BlockDisplay starbursts only exist while the starburst feature is on.
                if (!allowStar) {
                    continue;
                }
            } else if (worldBlock) {
                if (!worldBlockLights && !allowStar) {
                    continue;
                }
            } else if (!flymeLights && !light.firework()) {
                continue;
            }
            view4.set(light.x(), light.y(), light.z(), 1.0F);
            viewMatrix.transform(view4);
            float viewDepth = -view4.z;
            if (!(viewDepth > 0.05F)) {
                continue; // behind the camera
            }
            clip.set(view4.x, view4.y, view4.z, 1.0F);
            projection.transform(clip);
            if (!(clip.w > 1.0E-5F)) {
                continue;
            }
            float ndcX = clip.x / clip.w;
            float ndcY = clip.y / clip.w;
            float pixelsPerUnit = halfHeightPx * projection.m11() / viewDepth;
            if (!Float.isFinite(pixelsPerUnit) || pixelsPerUnit <= 0.0F) {
                continue;
            }
            // Reduce only the artificial radius floors; projected geometry already
            // scales with perspective. Keep a few pixels for sub-pixel emitters.
            float distanceGain = 1f;
            float distanceSize = 1f;
            if (worldBlock) {
                double range = Math.sqrt(view4.x * view4.x + view4.y * view4.y + view4.z * view4.z);
                distanceGain = WorldLightFalloff.gain(range);
                distanceSize = (float) Math.sqrt(distanceGain);
            }
            float worldHalf = Math.max(light.halfWidth(), light.halfHeight());
            // 按 1080p 基准归一化屏幕直径，保证 1080p / 2K / 4K 屏的「最大屏幕尺寸」门槛一致！
            float screenDiameter1080 = 2.0F * worldHalf * pixelsPerUnit * (1080.0F / Math.max(1.0F, height));
            // A verified emitter becomes point-like at distance, even for full cube lamps.
            float pointWeight = worldBlock ? clamp((10f-screenDiameter1080)/5f,0f,1f) : 0f;
            // A resolved lamp face already has its own texture and shader-pack bloom.
            // Zoom changes the projection, not the world distance. Fade the artificial
            // PSF (including its white core) before it becomes a dot on the texture.
            float opticalGain = 1f;
            if (worldBlock && sources == null) {
                float end = worldHalf >= .5f ? 32f : 64f;
                float fade = clamp((screenDiameter1080 / end - .40f) / .60f, 0f, 1f);
                opticalGain = 1f - fade * fade * (3f - 2f * fade);
                if (opticalGain <= 0f) continue;
            }
            if (worldBlock) opticalGain *= distanceGain;
            if (sources == null && light.applySizeThreshold() && !(screenDiameter1080 <= IrisAddonConfig.starburstMaxScreenPx()
                    && (pointWeight > 0 || worldHalf <= IrisAddonConfig.starburstMaxWorldRadius()))) {
                if (!worldBlock || !worldBlockLights) continue;
                allowStar = false;
            }
            boolean areaLamp = !starOnly && !worldBlock && light.areaLamp();
            float haloMult = worldBlock ? 0.90F : (areaLamp ? GROUND_HALO_RADIUS_SCALE : HALO_RADIUS_SCALE);
            float baseRadiusX = clamp(light.halfWidth() * pixelsPerUnit * haloMult,
                    MIN_RADIUS_PX, maxRadius);
            float baseRadiusY = clamp(light.halfHeight() * pixelsPerUnit * haloMult,
                    MIN_RADIUS_PX, maxRadius);
            if (worldBlock) {
                float floor = Math.max(3f, clamp(height / 90f, 8f, 22f) * distanceSize);
                baseRadiusX = Math.max(baseRadiusX,floor);
                baseRadiusY = Math.max(baseRadiusY,floor);
            } else if (light.firework()) {
                float scale = Math.clamp(height / 1080f, .65f, 2f);
                boolean flash = worldHalf >= 1;
                baseRadiusX = baseRadiusY = clamp(worldHalf * pixelsPerUnit * (flash ? 1.6f : 2.2f),
                        (flash ? 28f : 13f) * scale, (flash ? 180f : 36f) * scale);
            }
            float bulb;
            if (starOnly) {
                bulb = clamp(worldHalf * pixelsPerUnit, MIN_BULB_PX, MAX_BULB_PX);
            } else if (areaLamp) {
                bulb = clamp(Math.min(baseRadiusX, baseRadiusY) * 0.46F, 2.0F, MAX_AREA_BULB_PX);
            } else {
                bulb = clamp(Math.min(baseRadiusX, baseRadiusY) * 0.32F, MIN_BULB_PX, MAX_BULB_PX);
            }
            float radiusX = baseRadiusX;
            float radiusY = baseRadiusY;
            if (allowStar) {
                // Keep a visible diffraction star even when the physical source is only a few px.
                float minStarRadius = (starOnly || worldBlock)
                        ? STARBURST_MIN_RADIUS_PX : STARBURST_MIN_FLYME_RADIUS_PX;
                if (worldBlock) minStarRadius *= distanceSize;
                radiusX = Math.max(radiusX, minStarRadius);
                radiusY = Math.max(radiusY, minStarRadius);
            }
            // Enlarge the quad so the spike tips are never clipped at its edge. The halo keeps
            // its physical size in the shader: haloR = r * (quadRadius / baseRadius) >= 1 outside
            // the original halo radius, so windowH reaches 0 well before the quad edge.
            float expansion = allowStar ? Math.max(1.0F, 1.45F * starLength) : 1.0F;
            float quadRadiusX = Math.min(radiusX * expansion, maxRadius * expansion);
            float quadRadiusY = Math.min(radiusY * expansion, maxRadius * expansion);
            float haloScale = Math.max(
                    quadRadiusX / Math.max(baseRadiusX, 1.0E-4F),
                    quadRadiusY / Math.max(baseRadiusY, 1.0E-4F));
            float rawStarWeight = allowStar ? light.starburstWeight() : 0.0F;
            if (worldBlock) rawStarWeight *= distanceGain;
            if (worldBlock && worldHalf > IrisAddonConfig.starburstMaxWorldRadius()) rawStarWeight *= pointWeight;
            if (allowStar && !starOnly && !worldBlock && !light.firework()) {
                // Directional flare attenuation can make a perfectly visible nav light very
                // dim (e.g. intensity 0.045 at a grazing angle). Keep its diffraction star
                // legible without boosting the physical halo: the star has its own config.
                rawStarWeight *= clamp(0.60F / Math.max(light.intensity(), 0.02F), 1.0F, 10.0F);
            }
            float centerU = ndcX * 0.5F + 0.5F;
            float centerV = ndcY * 0.5F + 0.5F;
            if (sources != null) {
                if (!(centerU >= 0 && centerU < 1 && centerV >= 0 && centerV < 1)) continue;
                sources.add(new ClairHdrApiV2.Source(light.kind(), light.sourceId(), centerU, centerV, viewDepth,
                        light.r()*light.intensity()*distanceGain, light.g()*light.intensity()*distanceGain,
                        light.b()*light.intensity()*distanceGain, worldHalf*pixelsPerUnit*distanceSize));
            }
            if (worldBlock) worldOffsets[worldCount++] = index;
            // 6 vertices in NDC directly (screen-space quad, no perspective division needed).
            index = putQuad(index, ndcX, ndcY, quadRadiusX / halfWidthPx, quadRadiusY / halfHeightPx,
                    light, opticalGain, bulb, viewDepth, centerU, centerV, worldHalf,
                    rawStarWeight, starOnly || (worldBlock && !worldBlockLights) ? 1.0F : 0.0F, haloScale,
                    light.firework() ? (IrisAddonConfig.fireworkHaloEnabled() ? -1f : -2f) : areaLamp ? 1.0F : 0.0F);
            drawn++;
        }
        balanceWorldLights(worldCount, width, height);
        return drawn;
    }

    private static final float[][] CORNERS = {
            {-1.0F, -1.0F}, {1.0F, -1.0F}, {1.0F, 1.0F},
            {-1.0F, -1.0F}, {1.0F, 1.0F}, {-1.0F, 1.0F}
    };

    private int putQuad(int index, float ndcX, float ndcY, float ndcRadiusX, float ndcRadiusY,
                        IrisPointLightCollector.PointLight light, float opticalGain, float bulb, float viewDepth,
                        float centerU, float centerV, float worldHalf,
                         float starburstWeight, float starburstOnly, float quadScale, float areaLamp) {
        for (float[] corner : CORNERS) {
            int i = index;
            vertices[i] = ndcX + corner[0] * ndcRadiusX;
            vertices[i + 1] = ndcY + corner[1] * ndcRadiusY;
            vertices[i + 2] = corner[0];
            vertices[i + 3] = corner[1];
            vertices[i + 4] = light.r();
            vertices[i + 5] = light.g();
            vertices[i + 6] = light.b();
            vertices[i + 7] = light.intensity() * opticalGain;
            vertices[i + 8] = bulb;
            vertices[i + 9] = viewDepth;
            vertices[i + 10] = centerU;
            vertices[i + 11] = centerV;
            vertices[i + 12] = worldHalf;
            vertices[i + 13] = starburstWeight;
            vertices[i + 14] = starburstOnly;
            vertices[i + 15] = quadScale;
            vertices[i + 16] = areaLamp;
            index += FLOATS_PER_VERTEX;
        }
        return index;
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

    private static float clamp(float value, float min, float max) {
        if (!Float.isFinite(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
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

    public void destroy() {
        if (program != -1) {
            try {
                GlStateManager.glDeleteProgram(program);
            } catch (Throwable ignored) {
                // GL 上下文可能已经销毁
            }
            program = -1;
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
        uniformSceneDepth = -1;
        uniformInvProj = -1;
        uniformResolution = -1;
        uniformReverseZ = -1;
        uniformBias = -1;
        uniformStarburstEnabled = -1;
        uniformSpikeCount = -1;
        uniformStarburstIntensity = -1;
        uniformStarburstLength = -1;
        initialized = false;
        failed = false;
        loggedFirstDraw = false;
        loggedDepthUnavailable = false;
        loggedFallbackProjection = false;
        loggedGlError = false;
        uploadBuffer = BufferUtils.createFloatBuffer(0);
        IrisPointLightCollector.clear();
    }
}
