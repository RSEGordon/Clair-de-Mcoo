package dev.mcoo.irisaddon;

import com.mojang.blaze3d.opengl.GlStateManager;
import org.lwjgl.opengl.GL20;

/** 极小的 GLSL 编译 / 链接工具（供 GPU DDA Pass 与体积光锥共用）。 */
public final class GlShaders {
    private GlShaders() {
    }

    public static int compile(int type, String label, String source) {
        int shader = GlStateManager.glCreateShader(type);
        GlStateManager.glShaderSource(shader, source);
        GlStateManager.glCompileShader(shader);
        if (GlStateManager.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) == 0) {
            String log = GlStateManager.glGetShaderInfoLog(shader, 8192);
            GlStateManager.glDeleteShader(shader);
            throw new IllegalStateException(label + " compile failed: " + log);
        }
        return shader;
    }

    public static int link(String label, int vertexShader, int fragmentShader) {
        int linked = GlStateManager.glCreateProgram();
        GlStateManager.glAttachShader(linked, vertexShader);
        GlStateManager.glAttachShader(linked, fragmentShader);
        GlStateManager.glLinkProgram(linked);
        GlStateManager.glDeleteShader(vertexShader);
        GlStateManager.glDeleteShader(fragmentShader);
        if (GlStateManager.glGetProgrami(linked, GL20.GL_LINK_STATUS) == 0) {
            String log = GlStateManager.glGetProgramInfoLog(linked, 8192);
            GlStateManager.glDeleteProgram(linked);
            throw new IllegalStateException(label + " link failed: " + log);
        }
        return linked;
    }
}
