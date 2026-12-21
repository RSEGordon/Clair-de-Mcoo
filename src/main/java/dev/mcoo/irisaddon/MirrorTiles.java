package dev.mcoo.irisaddon;

import com.mojang.blaze3d.opengl.GlStateManager;
import dev.mcoo.irisaddon.graphics.ShaderSource;
import java.nio.ByteBuffer;
import org.lwjgl.opengl.*;

/** One conservative occupancy mask shared by all beams. Never read back to the CPU. */
final class MirrorTiles {
    private int program, fbo, texture, columns, rows;
    private boolean failed;

    // The caller has bound colortex4 on unit 9 and restores the beam draw state afterwards.
    int prepare(int width, int height, int vao) {
        try {
            if (failed) return 0;
            if (program == 0) {
                program = GlShaders.link("mirror tiles",
                        GlShaders.compile(GL20.GL_VERTEX_SHADER, "fullscreen", ShaderSource.load("optics/composite.vsh")),
                        GlShaders.compile(GL20.GL_FRAGMENT_SHADER, "mirror tiles", ShaderSource.load("beam/mirror_tiles.fsh")));
                GlStateManager._glUseProgram(program);
                GL20.glUniform1i(GL20.glGetUniformLocation(program, "uMirrorData"), 9);
                fbo = GlStateManager.glGenFramebuffers();
                texture = GlStateManager._genTexture();
            }
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
            GlStateManager._activeTexture(GL13.GL_TEXTURE10);
            GlStateManager._bindTexture(texture);
            int w = (width + 15) / 16, h = (height + 15) / 16;
            if (columns != w || rows != h) {
                int unpack = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
                try {
                    GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
                    GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_R8, w, h, 0,
                            GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
                } finally {
                    GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, unpack);
                }
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
                GlStateManager._glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                        GL11.GL_TEXTURE_2D, texture, 0);
                if (GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER) != GL30.GL_FRAMEBUFFER_COMPLETE)
                    throw new IllegalStateException("Incomplete mirror mask framebuffer");
                columns = w;
                rows = h;
            }
            GlStateManager._viewport(0, 0, columns, rows);
            GlStateManager._disableBlend(0);
            GlStateManager._disableDepthTest();
            GlStateManager._disableCull();
            GlStateManager._colorMask(0, 0xF);
            GlStateManager._glUseProgram(program);
            GlStateManager._glBindVertexArray(vao);
            GlStateManager._drawArrays(GL11.GL_TRIANGLES, 0, 3);
            return columns * rows;
        } catch (RuntimeException error) {
            failed = true;
            McooLightIrisAddon.LOGGER.warn("Mirror mask unavailable, using full-screen reflections", error);
            return 0;
        } finally {
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        }
    }

    void destroy() {
        if (program != 0) GlStateManager.glDeleteProgram(program);
        if (fbo != 0) GlStateManager._glDeleteFramebuffers(fbo);
        if (texture != 0) GlStateManager._deleteTexture(texture);
        program = fbo = texture = columns = rows = 0;
        failed = false;
    }
}
