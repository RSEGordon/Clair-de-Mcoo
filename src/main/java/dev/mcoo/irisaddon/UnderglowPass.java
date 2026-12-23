package dev.mcoo.irisaddon;

import com.mojang.blaze3d.opengl.GlStateManager;
import dev.mcoo.irisaddon.graphics.ShaderSource;
import java.nio.FloatBuffer;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL31;

/** Screen-space surface lighting from the chassis lamps submitted by FlyMe. */
public final class UnderglowPass {
    private static final int BATCH = 48;
    private static final int FLOATS = 16;
    private static final FloatBuffer lights = BufferUtils.createFloatBuffer(256 * FLOATS);
    private static boolean failed;
    private final Matrix4f inverse = new Matrix4f();
    private int program, view, invView, resolution, reverse, lamps;

    public static boolean add(Matrix4fc pose, float x, float y, float z, float rx, float rz, int rgb, float strength) {
        strength *= IrisAddonConfig.underglowIntensity();
        if (strength <= 0) return true; // also suppress FlyMe's original glow at zero brightness
        if (failed || lights.remaining() < FLOATS || !pose.isFinite()
                || !Float.isFinite(x + y + z + rx + rz + strength) || rx <= 0 || rz <= 0) return false;
        // Adjust lateral spill independently of lamp spacing along the chassis.
        float spread = IrisAddonConfig.underglowSpread();
        rx *= spread;
        rz *= .70f + .30f * spread;
        lights.put(pose.m30() + pose.m00() * x + pose.m10() * y + pose.m20() * z)
                .put(pose.m31() + pose.m01() * x + pose.m11() * y + pose.m21() * z)
                .put(pose.m32() + pose.m02() * x + pose.m12() * y + pose.m22() * z).put(strength);
        lights.put(pose.m00()).put(pose.m01()).put(pose.m02()).put(rx);
        lights.put(pose.m20()).put(pose.m21()).put(pose.m22()).put(rz);
        lights.put(((rgb >> 16) & 255) / 255f).put(((rgb >> 8) & 255) / 255f).put((rgb & 255) / 255f).put(0);
        return true;
    }

    /** Split FlyMe's long side strip into overlapping soft pools. A single
     * long ellipse reads as a rectangular luminous plate from shallow views. */
    public static boolean addStrip(Matrix4fc pose, float minX, float maxX,
                                   float minZ, float maxZ, float y, int rgb, float strength) {
        float length = maxZ - minZ;
        if (!(length > 0.01f)) return false;
        boolean accepted = false;
        final int parts = 4;
        float segment = length / parts;
        float width = Math.max((maxX - minX) * .78f, .42f);
        for (int i = 0; i < parts; i++) {
            float z = minZ + segment * (i + .5f);
            // Adjacent pools overlap by roughly one third at the default range.
            accepted |= add(pose, (minX + maxX) * .5f, y, z,
                    width, segment * .82f, rgb, strength * .34f);
        }
        return accepted;
    }

    static boolean active() { return lights.position() > 0; }
    static void clear() { lights.clear(); }

    // The ground pass supplies depthtex0 on unit 0 and restores GL state afterwards.
    void draw(int vao, Matrix4f viewProj, FloatBuffer matrix, int width, int height, boolean reverseZ) {
        if (program == 0) {
            try {
                program = GlShaders.link("chassis lights",
                        GlShaders.compile(GL20.GL_VERTEX_SHADER, "underglow.vsh", ShaderSource.load("effects/ground/underglow.vsh")),
                        GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "underglow.fsh", ShaderSource.load("effects/ground/underglow.fsh")));
                view = GL20.glGetUniformLocation(program, "uViewProj");
                invView = GL20.glGetUniformLocation(program, "uInvViewProj");
                resolution = GL20.glGetUniformLocation(program, "uResolution");
                reverse = GL20.glGetUniformLocation(program, "uReverseZ");
                lamps = GL20.glGetUniformLocation(program, "uLights[0]");
                McooLightIrisAddon.LOGGER.info("FlyMe 车底灯表面照明已启用，首帧光源数={}", lights.position() / FLOATS);
            } catch (RuntimeException error) {
                failed = true; // Future submissions retain FlyMe's own fallback quads.
                throw error;
            }
        }
        GlStateManager._glBindVertexArray(vao);
        GlStateManager._glUseProgram(program);
        GlStateManager._blendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_COLOR, GL11.GL_ZERO, GL11.GL_ONE);
        matrix.clear();
        GL20.glUniformMatrix4fv(view, false, viewProj.get(matrix));
        GL20.glUniformMatrix4fv(invView, false, viewProj.invert(inverse).get(matrix));
        GL20.glUniform2f(resolution, width, height);
        GL20.glUniform1i(reverse, reverseZ ? 1 : 0);
        int end = lights.position();
        for (int start = 0; start < end; start += BATCH * FLOATS) {
            lights.limit(Math.min(start + BATCH * FLOATS, end)).position(start);
            GL20.glUniform4fv(lamps, lights);
            GL31.glDrawArraysInstanced(GL11.GL_TRIANGLE_STRIP, 0, 4, lights.remaining() / FLOATS);
        }
        clear();
    }

    void destroy() {
        if (program > 0) GlStateManager.glDeleteProgram(program);
        program = 0;
        failed = false;
        clear();
    }
}
