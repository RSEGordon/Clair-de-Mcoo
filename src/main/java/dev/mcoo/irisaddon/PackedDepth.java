package dev.mcoo.irisaddon;

import com.mojang.blaze3d.opengl.GlTexture;
import java.nio.ByteBuffer;

import static org.lwjgl.opengl.GL33C.*;

/** Expand the lower-left half viewport for consumers that expect a full-screen
 * depth sampler. Preserve the source format, nearest texels and Z convention.
 * Resources exist only when a packed depth attachment is actually sampled. */
final class PackedDepth {
    private int read, draw, expanded, source, width, height;
    private boolean copied, failed;

    void begin() {
        copied = false;
    }

    int resolve(GlTexture texture) {
        int id = texture.glId(), w = texture.getWidth(0), h = texture.getHeight(0);
        if (id <= 0 || w < 2 || h < 2 || failed) return id;
        if (copied && id == source && width == w && height == h) return expanded;
        int previousRead = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        int previousDraw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
        try {
            if (source != id || width != w || height != h) allocate(id,w,h);
            glBindFramebuffer(GL_READ_FRAMEBUFFER,read);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER,draw);
            if (scissor) glDisable(GL_SCISSOR_TEST);
            // Exact 2:1 mapping even with odd framebuffer dimensions.
            int x = (w+1)/2, y = (h+1)/2;
            glBlitFramebuffer(0,0,x,y,0,0,2*x,2*y,GL_DEPTH_BUFFER_BIT,GL_NEAREST);
            copied = true;
            return expanded;
        } catch (RuntimeException ex) {
            destroy();
            failed = true;
            McooLightIrisAddon.LOGGER.warn("Packed depth resolve unavailable",ex);
            return id;
        } finally {
            if (scissor) glEnable(GL_SCISSOR_TEST);
            glBindFramebuffer(GL_READ_FRAMEBUFFER,previousRead);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER,previousDraw);
        }
    }

    private void allocate(int id, int w, int h) {
        destroy();
        int texture = glGetInteger(GL_TEXTURE_BINDING_2D);
        int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        try {
            glBindTexture(GL_TEXTURE_2D,id);
            int format = glGetTexLevelParameteri(GL_TEXTURE_2D,0,GL_TEXTURE_INTERNAL_FORMAT);
            boolean stencil = format == GL_DEPTH24_STENCIL8 || format == GL_DEPTH32F_STENCIL8;
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER,0);
            expanded = glGenTextures();
            glBindTexture(GL_TEXTURE_2D,expanded);
            glTexImage2D(GL_TEXTURE_2D,0,format,w,h,0,stencil ? GL_DEPTH_STENCIL : GL_DEPTH_COMPONENT,
                    stencil ? GL_UNSIGNED_INT_24_8 : GL_FLOAT,(ByteBuffer)null);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
            attach(read=glGenFramebuffers(),id);
            attach(draw=glGenFramebuffers(),expanded);
            width=w;
            height=h;
            source=id;
            McooLightIrisAddon.LOGGER.info("Iris depth viewport 1/2: {}x{} texture={}",w,h,id);
        } finally {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER,unpack);
            glBindTexture(GL_TEXTURE_2D,texture);
        }
    }

    private static void attach(int target, int texture) {
        glBindFramebuffer(GL_FRAMEBUFFER,target);
        glFramebufferTexture2D(GL_FRAMEBUFFER,GL_DEPTH_ATTACHMENT,GL_TEXTURE_2D,texture,0);
        glReadBuffer(GL_NONE);
        glDrawBuffer(GL_NONE);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
            throw new IllegalStateException("Incomplete packed depth framebuffer");
    }

    void destroy() {
        if (read != 0) glDeleteFramebuffers(read);
        if (draw != 0) glDeleteFramebuffers(draw);
        if (expanded != 0) glDeleteTextures(expanded);
        read = draw = expanded = source = width = height = 0;
        copied = failed = false;
    }
}
