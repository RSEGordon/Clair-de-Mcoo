package dev.mcoo.irisaddon;

import dev.mcoo.irisaddon.graphics.ShaderSource;

import com.mojang.blaze3d.opengl.GlStateManager;
import org.joml.Matrix4f;
import org.lwjgl.opengl.*;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;

/** Private copy of opaque depth with the camera-facing entity silhouettes added once per frame. */
final class BeamSceneDepth {
    private static final String VERTEX = ShaderSource.load("beam/depth.vsh");
    private static final String FRAGMENT = ShaderSource.load("beam/depth.fsh");
    private int program, fbo, depth, width, height, uCopy, uReverse, uViewProj;
    private boolean failed;
    private final float[] matrix = new float[16];

    int merge(int opaque, int w, int h, boolean reverse, Matrix4f transform,
              int vao, int vbo, FloatBuffer vertices) {
        if (failed || !vertices.hasRemaining()) return opaque;
        int previous = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        int depthFunc = GlStateManager._getInteger(GL11.GL_DEPTH_FUNC);
        try {
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            if (program == 0) {
                program = GlShaders.link("beam_scene_depth",
                        GlShaders.compile(GL20.GL_VERTEX_SHADER, "beam_scene_depth.vsh", VERTEX),
                        GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "beam_scene_depth.fsh", FRAGMENT));
                uCopy = GL20.glGetUniformLocation(program, "uCopy");
                uReverse = GL20.glGetUniformLocation(program, "uReverse");
                uViewProj = GL20.glGetUniformLocation(program, "uViewProj");
                fbo = GlStateManager.glGenFramebuffers();
                depth = GlStateManager._genTexture();
            }
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
            if (width != w || height != h) {
                GlStateManager._bindTexture(depth);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_DEPTH_COMPONENT32F, w, h, 0,
                        GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, (ByteBuffer) null);
                GlStateManager._glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT,
                        GL11.GL_TEXTURE_2D, depth, 0);
                GL11.glDrawBuffer(GL11.GL_NONE);
                GL11.glReadBuffer(GL11.GL_NONE);
                if (GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER) != GL30.GL_FRAMEBUFFER_COMPLETE)
                    throw new IllegalStateException("Incomplete beam depth framebuffer");
                width = w;
                height = h;
            }
            GlStateManager._bindTexture(0);
            GlStateManager._bindTexture(opaque);
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, vertices, GL15.GL_STREAM_DRAW);
            GlStateManager._glUseProgram(program);
            GlStateManager._viewport(0, 0, w, h);
            GlStateManager._disableScissorTest();
            GlStateManager._disableCull();
            GlStateManager._enableDepthTest();
            GlStateManager._depthMask(true);
            GL11.glDepthFunc(GL11.GL_ALWAYS);
            GL20.glUniform1i(uCopy, 1);
            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);
            GL11.glDepthFunc(reverse ? GL11.GL_GREATER : GL11.GL_LESS);
            GL20.glUniform1i(uCopy, 0);
            GL20.glUniform1i(uReverse, reverse ? 1 : 0);
            GL20.glUniformMatrix4fv(uViewProj, false, transform.get(matrix));
            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, vertices.remaining() / 3);
            return depth;
        } catch (RuntimeException ex) {
            failed = true;
            McooLightIrisAddon.LOGGER.warn("Beam entity depth unavailable", ex);
            return opaque;
        } finally {
            GL11.glDepthFunc(depthFunc);
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            GlStateManager._glUseProgram(0);
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, previous);
            GlStateManager._enableCull();
        }
    }

    void destroy() {
        if (program > 0) GlStateManager.glDeleteProgram(program);
        if (fbo > 0) GlStateManager._glDeleteFramebuffers(fbo);
        if (depth > 0) GlStateManager._deleteTexture(depth);
        program = fbo = depth = width = height = 0;
        failed = false;
    }
}
