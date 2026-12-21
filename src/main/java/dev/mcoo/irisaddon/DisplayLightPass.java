package dev.mcoo.irisaddon;

import dev.mcoo.irisaddon.graphics.ShaderSource;

import com.mojang.blaze3d.opengl.GlStateManager;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.lwjgl.opengl.*;

/** One projected rectangle per display. The scene copy is shared by all batches. */
final class DisplayLightPass {
    private static final String VS = ShaderSource.load("lighting/display.vsh");
    private static final String FS = ShaderSource.load("lighting/display.fsh");
    private final float[] data = new float[64*8], lamp = new float[7], matrix = new float[16];
    private int program, vao, lamps, photo;
    private boolean failed;

    void render(IrisRenderTargets targets, int w, int h, int depth, Matrix4f vp, Vec3 eye,
                GpuVoxelGrid grid, boolean reverse) {
        if (failed || targets.screenFramebuffer() == null) return;
        int previous = GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        int count = 0;
        boolean active = false;
        try {
            for (var candidate : IrisBloomCollector.candidates()) {
                if (!(candidate.intensity()>0) || !IrisBloomCollector.sampleCandidateLight(candidate,lamp)) continue;
                float x=lamp[0], y=lamp[1], z=lamp[2];
                float fade=Math.clamp((48f-(float)Math.sqrt(x*x+y*y+z*z))/12f,0f,1f);
                float radius=lamp[3];
                if (!(radius>0) || !(fade>0) || !grid.coversForBake(eye.x+x,eye.y+y,eye.z+z)) continue;
                if (!active) {
                    if (program==0) {
                        program=GlShaders.link("display_light",GlShaders.compile(GL20.GL_VERTEX_SHADER,"display.vsh",VS),
                                GlShaders.compile(GL20.GL_FRAGMENT_SHADER,"display.fsh",FS));
                        vao=GlStateManager._glGenVertexArrays();
                        lamps=uniform("lamps[0]");
                        photo=uniform("photo");
                    }
                    IrisPipelineAccess.forceBindFramebuffer(targets.screenFramebuffer());
                    active=true;
                    if (!targets.ensureSceneColorCopy(w,h) || !targets.copySceneColor(w,h)) return;
                    GlStateManager._activeTexture(GL13.GL_TEXTURE0);
                    GlStateManager._bindTexture(depth);
                    GlStateManager._activeTexture(GL13.GL_TEXTURE5);
                    GL11.glBindTexture(GL12.GL_TEXTURE_3D,grid.textureId());
                    GlStateManager._viewport(0,0,w,h);
                    GlStateManager._disableScissorTest();
                    GlStateManager._disableDepthTest();
                    GlStateManager._disableCull();
                    GlStateManager._enableBlend(0);
                    GlStateManager._blendFuncSeparate(GL11.GL_ONE,GL11.GL_ONE_MINUS_SRC_COLOR,GL11.GL_ZERO,GL11.GL_ONE);
                    GlStateManager._glUseProgram(program);
                    GlStateManager._glBindVertexArray(vao);
                    GL20.glUniform1i(uniform("depthMap"),0);
                    GL20.glUniform1i(uniform("scene"),4);
                    GL20.glUniform1i(uniform("grid"),5);
                    GL20.glUniform1i(uniform("reverseZ"),reverse?1:0);
                    GL20.glUniform2f(uniform("size"),w,h);
                    GL20.glUniform3f(uniform("origin"),(float)(eye.x-grid.minBlockX()),(float)(eye.y-grid.minBlockY()),(float)(eye.z-grid.minBlockZ()));
                    GL20.glUniform3i(uniform("base"),grid.texelBaseX(),grid.texelBaseY(),grid.texelBaseZ());
                    GL20.glUniformMatrix4fv(uniform("vp"),false,vp.get(matrix));
                    GL20.glUniformMatrix4fv(uniform("inverseVP"),false,new Matrix4f(vp).invert().get(matrix));
                }
                int offset=count*8;
                System.arraycopy(lamp,0,data,offset,7);
                // A small lens should light its immediate surround, not the whole lamp row.
                // Match the original range and output for a full-size cube (radius sqrt(3)/2).
                data[offset+3]=Math.min(5f,Math.min(5.45f*radius,1.25f+4f*radius));
                data[offset+7]=fade*Math.min(1.5f,candidate.intensity())*Math.min(1f,1.16f*radius);
                if (++count==64) { draw(count); count=0; }
            }
            if (count>0) draw(count);
        } catch (RuntimeException e) {
            failed=true;
            McooLightIrisAddon.LOGGER.warn("BlockDisplay 局部照明停用",e);
        } finally {
            if (active) {
                GlStateManager._glBindVertexArray(0);
                GlStateManager._glUseProgram(0);
                GlStateManager._activeTexture(GL13.GL_TEXTURE5);
                GL11.glBindTexture(GL12.GL_TEXTURE_3D,0);
                GlStateManager._activeTexture(GL13.GL_TEXTURE4);
                GlStateManager._bindTexture(0);
                GlStateManager._activeTexture(GL13.GL_TEXTURE0);
                GlStateManager._bindTexture(0);
                GlStateManager._disableBlend(0);
                GlStateManager._enableCull();
                GlStateManager._enableDepthTest();
                GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER,previous);
            }
        }
    }

    private int uniform(String name) { return GL20.glGetUniformLocation(program,name); }
    private void draw(int count) {
        GL20.glUniform4fv(lamps,data);
        GL31.glDrawArraysInstanced(GL11.GL_TRIANGLE_STRIP,0,4,count);
        var scene = HdrPhotoFrame.scene();
        if (scene != null) scene.draw(photo, 1, 4, count);
    }
    void destroy() {
        if (program!=0) GL20.glDeleteProgram(program);
        if (vao!=0) GL30.glDeleteVertexArrays(vao);
        program=vao=0;
        failed=false;
    }
}
