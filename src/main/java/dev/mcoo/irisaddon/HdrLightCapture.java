package dev.mcoo.irisaddon;

import java.util.ArrayList;
import org.slf4j.LoggerFactory;
import static org.lwjgl.opengl.GL33C.*;

/** One private accumulation target per shutter frame. No GL resources survive the callback. */
final class HdrLightCapture {
    private static HdrLightCapture current;
    private final ArrayList<ClairHdrApi.Listener> consumers = new ArrayList<>();
    private final int width, height;
    private int texture, framebuffer;
    private boolean failed;

    HdrLightCapture(int width, int height) {
        this.width = width;
        this.height = height;
    }

    static void begin(int width, int height) {
        if (width <= 0 || height <= 0) return;
        HdrLightCapture frame = HdrPhotoFrame.scene();
        for (var listener : ClairHdrApi.listeners) {
            try {
                if (!listener.wantsCapture(width, height)) continue;
                if (frame == null) frame = new HdrLightCapture(width, height);
                frame.consumers.add(listener);
            } catch (Throwable error) { report(error); }
        }
        if (frame == null) return;
        if (frame.texture != 0) {
            current = frame;
            return;
        }
        try {
            frame.allocate();
            current = frame;
        } catch (Throwable error) {
            frame.release();
            report(error);
        }
    }

    static boolean active() { return current != null; }

    int framebuffer() { return failed ? 0 : framebuffer; }
    int texture() { return failed ? 0 : texture; }

    void allocate() {
        int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int bound = glGetInteger(GL_TEXTURE_BINDING_2D);
        int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
        byte[] mask = new byte[4];
        try (var stack = org.lwjgl.system.MemoryStack.stackPush()) {
            var values = stack.malloc(4);
            glGetBooleani_v(GL_COLOR_WRITEMASK, 0, values);
            values.get(mask);
        }
        try {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            texture = glGenTextures();
            framebuffer = glGenFramebuffers();
            if (texture == 0 || framebuffer == 0) throw new IllegalStateException("HDR allocation failed");
            glBindTexture(GL_TEXTURE_2D, texture);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA32F, width, height, 0, GL_RGBA, GL_FLOAT, 0L);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
            if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
                throw new IllegalStateException("Incomplete Clair HDR target");
            glDisable(GL_SCISSOR_TEST);
            glColorMaski(0, true, true, true, true);
            glClearBufferfv(GL_COLOR, 0, new float[4]);
        } finally {
            glColorMaski(0, mask[0]!=0, mask[1]!=0, mask[2]!=0, mask[3]!=0);
            if (scissor) glEnable(GL_SCISSOR_TEST);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
            glBindTexture(GL_TEXTURE_2D, bound);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
        }
    }

    // Both call sites already have RGB-only screen blending, the correct viewport,
    // geometry, culling, program and samplers. Replay before the next light rebakes them.
    static void replay(int hdrUniform, int vertices) {
        HdrLightCapture frame = current;
        if (frame == null || frame.failed) return;
        frame.draw(hdrUniform, 1, vertices);
    }

    void draw(int hdrUniform, int mode, int vertices) {
        draw(hdrUniform, mode, vertices, 0);
    }

    void draw(int hdrUniform, int mode, int vertices, int instances) {
        if (failed || vertices == 0) return;
        int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int equationRgb = glGetInteger(GL_BLEND_EQUATION_RGB);
        int equationAlpha = glGetInteger(GL_BLEND_EQUATION_ALPHA);
        try {
            if (hdrUniform < 0) throw new IllegalStateException("Missing HDR uniform");
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
            glBlendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD);
            glBlendFuncSeparate(GL_ONE, GL_ONE, GL_ZERO, GL_ONE);
            glUniform1i(hdrUniform, mode);
            if (instances > 0) glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, vertices, instances);
            else glDrawArrays(GL_TRIANGLES, 0, vertices);
        } catch (Throwable error) {
            failed = true;
            report(error);
        } finally {
            glUniform1i(hdrUniform, 0);
            glBlendEquationSeparate(equationRgb, equationAlpha);
            if (instances > 0) glBlendFuncSeparate(GL_ONE, GL_ONE_MINUS_SRC_COLOR, GL_ZERO, GL_ONE);
            else glBlendFuncSeparate(GL_ONE, GL_ONE_MINUS_SRC_COLOR, GL_ONE, GL_ONE_MINUS_SRC_COLOR);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
        }
    }

    static void invalidate() {
        if (current != null) current.failed = true;
    }

    static void finish(boolean success) {
        HdrLightCapture frame = current;
        current = null;
        if (frame == null) return;
        try {
            if (!success) frame.failed = true;
            if (frame.failed) return;
            for (var listener : frame.consumers) {
                try { listener.onLightTexture(frame.texture, frame.width, frame.height); }
                catch (Throwable error) { report(error); }
            }
        } finally {
            // v1 borrows the beam-only texture before v2 adds lamp faces and point cores.
            if (frame != HdrPhotoFrame.scene()) frame.release();
        }
    }

    void release() {
        if (framebuffer != 0) glDeleteFramebuffers(framebuffer);
        if (texture != 0) glDeleteTextures(texture);
    }

    static void report(Throwable error) {
        if (error instanceof VirtualMachineError fatal) throw fatal;
        LoggerFactory.getLogger("Clair de Mcoo").warn("HDR photography callback or pass failed", error);
    }
}
