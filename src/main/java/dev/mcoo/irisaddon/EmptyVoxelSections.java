package dev.mcoo.irisaddon;

import com.mojang.blaze3d.opengl.GlStateManager;
import java.nio.ByteBuffer;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;

/** Empty flags for the physical slots in the main 256³ voxel texture. */
final class EmptyVoxelSections {
    static final int UNIT = 11;
    private final ByteBuffer flags = BufferUtils.createByteBuffer(4096);
    private int texture;
    private boolean dirty, failed;

    void set(int texelX, int texelY, int texelZ, boolean empty) {
        int index = (texelX >> 4) + 16 * ((texelY >> 4) + 16 * (texelZ >> 4));
        byte next = empty ? (byte) 255 : 0;
        if (flags.get(index) == next) return;
        flags.put(index, next);
        dirty = true;
    }

    int texture() {
        return dirty || failed ? 0 : texture;
    }

    void sync() {
        if (!dirty || failed) return;
        GlStateManager._activeTexture(GL13.GL_TEXTURE0 + UNIT);
        int previous = GL11.glGetInteger(GL12.GL_TEXTURE_BINDING_3D);
        int pbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        try {
            IrisPipelineAccess.drainGlErrors();
            GpuVoxelGrid.resetUnpackState();
            if (texture == 0) {
                texture = GlStateManager._genTexture();
                GL11.glBindTexture(GL12.GL_TEXTURE_3D, texture);
                GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
                GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
                GL12.glTexImage3D(GL12.GL_TEXTURE_3D, 0, GL30.GL_R8, 16, 16, 16,
                        0, GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, flags);
            } else {
                GL11.glBindTexture(GL12.GL_TEXTURE_3D, texture);
                GL12.glTexSubImage3D(GL12.GL_TEXTURE_3D, 0, 0, 0, 0, 16, 16, 16,
                        GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, flags);
            }
            if (texture <= 0 || GL11.glGetError() != GL11.GL_NO_ERROR) throw new IllegalStateException("Empty section texture");
            dirty = false;
        } catch (RuntimeException failure) {
            failed = true;
            McooLightIrisAddon.LOGGER.warn("空区块段纹理上传失败，光束遮挡保留逐格 DDA", failure);
        } finally {
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, previous);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            if (pbo != 0) GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, pbo);
        }
    }

    void destroy() {
        if (texture > 0) GlStateManager._deleteTexture(texture);
        texture = 0;
        failed = dirty = false;
        for (int i = 0; i < flags.capacity(); i++) flags.put(i, (byte) 0);
    }
}
