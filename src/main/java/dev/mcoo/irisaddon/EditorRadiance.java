package dev.mcoo.irisaddon;

import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import static org.lwjgl.opengl.GL33C.*;

/** Add the two unclamped Vector3 light buffers to the v2 SCENE texture before delivery. */
public final class EditorRadiance {
    private static int program, vao;
    private static final String VERTEX = """
            #version 330 core
            out vec2 uv;
            void main() {
                uv = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
                gl_Position = vec4(uv * 2.0 - 1.0, 0.0, 1.0);
            }
            """;
    private static final String FRAGMENT = """
            #version 330 core
            uniform sampler2D layer;
            in vec2 uv;
            out vec4 result;
            void main() {
                vec2 size = vec2(textureSize(layer, 0));
                vec2 q = uv * size - 0.5;
                ivec2 i = ivec2(floor(q)), hi = ivec2(size) - 1;
                vec2 f = fract(q);
                vec3 a = texelFetch(layer, clamp(i, ivec2(0), hi), 0).rgb;
                vec3 b = texelFetch(layer, clamp(i+ivec2(1,0), ivec2(0), hi), 0).rgb;
                vec3 c = texelFetch(layer, clamp(i+ivec2(0,1), ivec2(0), hi), 0).rgb;
                vec3 d = texelFetch(layer, clamp(i+ivec2(1), ivec2(0), hi), 0).rgb;
                result = vec4(max(vec3(0), mix(mix(a,b,f.x), mix(c,d,f.x), f.y)), 0.0);
            }
            """;

    public static boolean deferred() { return HdrPhotoFrame.deferred(); }

    /** Publish the linear layer once, with the same light buffers as the preview. */
    public static void deliver(RenderTarget surface, RenderTarget fog) {
        try {
            add(surface, fog);
        } finally {
            if (deferred()) HdrPhotoFrame.finish();
        }
    }

    public static void add(RenderTarget surface, RenderTarget fog) {
        var scene = HdrPhotoFrame.scene();
        if (scene == null || scene.framebuffer() == 0 || surface == null) return;
        if (program == 0) {
            program = GlShaders.link("clair_editor_hdr",
                    GlShaders.compile(GL_VERTEX_SHADER,"editor_hdr.vsh",VERTEX),
                    GlShaders.compile(GL_FRAGMENT_SHADER,"editor_hdr.fsh",FRAGMENT));
            vao = glGenVertexArrays();
        }
        int previous = glGetInteger(GL_CURRENT_PROGRAM), array = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        int fbo = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), unit = glGetInteger(GL_ACTIVE_TEXTURE);
        int[] rect = new int[4];
        glGetIntegerv(GL_VIEWPORT, rect);
        int src = glGetInteger(GL_BLEND_SRC_RGB), dst = glGetInteger(GL_BLEND_DST_RGB);
        int srcA = glGetInteger(GL_BLEND_SRC_ALPHA), dstA = glGetInteger(GL_BLEND_DST_ALPHA);
        int eq = glGetInteger(GL_BLEND_EQUATION_RGB), eqA = glGetInteger(GL_BLEND_EQUATION_ALPHA);
        boolean blend = glIsEnabledi(GL_BLEND,0), depth = glIsEnabled(GL_DEPTH_TEST);
        boolean cull = glIsEnabled(GL_CULL_FACE), scissor = glIsEnabled(GL_SCISSOR_TEST);
        try (var stack = org.lwjgl.system.MemoryStack.stackPush()) {
            var mask = stack.malloc(4);
            glGetBooleani_v(GL_COLOR_WRITEMASK,0,mask);
            glActiveTexture(GL_TEXTURE0);
            int bound = glGetInteger(GL_TEXTURE_BINDING_2D), sampler = glGetInteger(GL_SAMPLER_BINDING);
            try {
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, scene.framebuffer());
                glViewport(0,0,surface.width,surface.height);
                glDisable(GL_DEPTH_TEST);
                glDisable(GL_CULL_FACE);
                glDisable(GL_SCISSOR_TEST);
                glEnablei(GL_BLEND,0);
                glColorMaski(0,true,true,true,false);
                glBlendEquation(GL_FUNC_ADD);
                glBlendFunc(GL_ONE,GL_ONE);
                glUseProgram(program);
                glBindVertexArray(vao);
                glBindSampler(0,0);
                draw(surface);
                draw(fog);
            } finally {
                glBindTexture(GL_TEXTURE_2D,bound);
                glBindSampler(0,sampler);
                glActiveTexture(unit);
                glBindVertexArray(array);
                glUseProgram(previous);
                glColorMaski(0,mask.get(0)!=0,mask.get(1)!=0,mask.get(2)!=0,mask.get(3)!=0);
                glBlendEquationSeparate(eq,eqA);
                glBlendFuncSeparate(src,dst,srcA,dstA);
                if (!blend) glDisablei(GL_BLEND,0);
                if (depth) glEnable(GL_DEPTH_TEST);
                if (cull) glEnable(GL_CULL_FACE);
                if (scissor) glEnable(GL_SCISSOR_TEST);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER,fbo);
                glViewport(rect[0],rect[1],rect[2],rect[3]);
            }
        }
    }

    private static void draw(RenderTarget target) {
        if (target == null || !(target.getColorTexture() instanceof GlTexture texture)) return;
        glBindTexture(GL_TEXTURE_2D,texture.glId());
        glDrawArrays(GL_TRIANGLES,0,3);
    }

    static void destroy() {
        if (vao != 0) glDeleteVertexArrays(vao);
        if (program != 0) glDeleteProgram(program);
        vao = program = 0;
    }

    private EditorRadiance() {}
}
