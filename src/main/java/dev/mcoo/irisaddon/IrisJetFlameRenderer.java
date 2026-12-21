package dev.mcoo.irisaddon;

import dev.mcoo.irisaddon.graphics.ShaderSource;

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
    private static final Logger LOGGER = LoggerFactory.getLogger("Clair de Mcoo");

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

    private static final String VERTEX_SHADER = ShaderSource.load("effects/jet_flame.vsh");

    private static final String FRAGMENT_SHADER = ShaderSource.load("effects/jet_flame.fsh");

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
    private int uBackground, uEnvironment;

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
            uBackground = GL20.glGetUniformLocation(program, "uBackground");
            uEnvironment = GL20.glGetUniformLocation(program, "uEnvironment");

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
            LOGGER.info("[clair_de_mcoo] IrisJetFlameRenderer: 3D 体积喷口尾焰与马赫环程序编译完成 (program={})",
                    program);
            return true;
        } catch (Throwable throwable) {
            failed = true;
            LOGGER.error("[clair_de_mcoo] IrisJetFlameRenderer 初始化失败，喷口尾焰停用", throwable);
            destroy();
            return false;
        }
    }

    public void render(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets, GpuVoxelGrid voxelGrid) {
        if (pipeline == null || renderTargets == null) {
            return;
        }
        try {
            renderCandidates(pipeline, renderTargets, voxelGrid);
        } finally {
            IrisJetFlameCollector.clear();
        }
    }

    void renderCandidates(IrisRenderingPipeline pipeline, IrisRenderTargets renderTargets, GpuVoxelGrid voxelGrid) {
        if (IrisJetFlameCollector.isEmpty()) return;
        if (!IrisAddonConfig.flymeEnabled() || !IrisAddonConfig.flymeJetFlameEnabled() || !ensureInitialized()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gameRenderer == null) {
            return;
        }
        RenderTarget mainTarget = mc.gameRenderer.mainRenderTarget();
        Camera camera = mc.gameRenderer.mainCamera();
        if (mainTarget == null || camera == null || mainTarget.width <= 0 || mainTarget.height <= 0) {
            return;
        }
        RenderTargets irisTargets = IrisPipelineAccess.renderTargets(pipeline);
        if (irisTargets == null) {
            return;
        }
        GpuTexture opaqueDepthTex = irisTargets.getDepthTextureNoTranslucents();
        if (opaqueDepthTex == null || opaqueDepthTex.isClosed()) {
            opaqueDepthTex = irisTargets.getDepthTexture();
        }
        if (!(opaqueDepthTex instanceof GlTexture glOpaque) || glOpaque.glId() <= 0) {
            return;
        }
        GpuTexture fullDepthTex = irisTargets.getDepthTexture();
        int opaqueDepthId = glOpaque.glId();
        int fullDepthId = (fullDepthTex instanceof GlTexture glFull && !fullDepthTex.isClosed() && glFull.glId() > 0)
                ? glFull.glId() : opaqueDepthId;

        GlFramebuffer screenTarget = renderTargets.screenFramebuffer();
        if (screenTarget == null) {
            return;
        }

        Matrix4fc proj = IrisPipelineAccess.projection();
        boolean reverseZ = IrisPipelineAccess.reverseZ(pipeline);
        if (proj == null || !finite(proj)) {
            return;
        }
        Matrix4f viewMat = IrisPipelineAccess.viewMatrix(camera);
        Matrix4f invProj;
        Matrix4f invView;
        try {
            invProj = new Matrix4f(proj).invert();
            invView = new Matrix4f(viewMat).invert();
        } catch (Throwable ignored) {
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
            boolean copied = renderTargets.ensureSceneColorCopy(width, height) && renderTargets.copySceneColor(width, height);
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
            GL20.glUniform1i(uBackground, 4);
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
            for (int pass = copied ? 0 : 1; pass <= 1; pass++) {
            for (IrisJetFlameCollector.JetFlame f : flames) {
                if (pass == 1 && f.heatOnly()) continue;
                float avgR = 0.5F * (f.rx() + f.ry());
                float throatDepth = Math.max(0.20F, avgR * 0.72F);
                float padRx = f.rx() * 1.46F;
                float padRy = f.ry() * 1.46F;
                float zMax = f.length();
                float zMin = -throatDepth;
                GL20.glUniform1i(uEnvironment, pass == 1 ? 0 : f.heatOnly() ? 2 : 1);
                if (pass == 0) {
                    if (f.throttle() <= 0.01F) continue;
                    float reach = f.heatOnly() ? 0 : Math.min(5.5f, avgR * 13f);
                    padRx = Math.max(reach, f.rx() * 2.4f);
                    padRy = Math.max(reach, f.ry() * 2.4f);
                    zMin = -reach;
                    zMax = Math.max(zMax + avgR * 6f, zMax * .55f + reach);
                }

                float distSq = f.camX() * f.camX() + f.camY() * f.camY() + f.camZ() * f.camZ();
                int steps = distSq > 48.0F * 48.0F ? Math.max(12, baseSteps - 8)
                        : (distSq > 24.0F * 24.0F ? Math.max(14, baseSteps - 4) : baseSteps);

                GL20.glUniform3f(uOrigin, f.camX(), f.camY(), f.camZ());
                GL20.glUniform3f(uRight, f.rightX(), f.rightY(), f.rightZ());
                GL20.glUniform3f(uUp, f.upX(), f.upY(), f.upZ());
                GL20.glUniform3f(uAxis, f.axisX(), f.axisY(), f.axisZ());
                GL20.glUniform4f(uDims, f.rx(), f.ry(), throatDepth, f.length());
                GL20.glUniform4f(uBoxBounds, padRx, padRy, zMin, zMax);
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
                if (pass == 1 || f.heatOnly()) drawn++;
            }
            }

            if (!loggedFirstDraw && drawn > 0) {
                loggedFirstDraw = true;
                IrisJetFlameCollector.JetFlame first = flames.get(0);
                LOGGER.info("[clair_de_mcoo] IrisJetFlameRenderer 首次绘制：nozzles={} rx={} ry={} len={} "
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
                LOGGER.warn("[clair_de_mcoo] IrisJetFlameRenderer GL error=0x{}",
                        Integer.toHexString(err));
            }
        } finally {
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glUseProgram(0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE4);
            GlStateManager._bindTexture(0);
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
