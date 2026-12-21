package dev.mcoo.irisaddon;

import dev.mcoo.irisaddon.graphics.ShaderSource;

import com.mojang.blaze3d.opengl.GlStateManager;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import org.lwjgl.opengl.*;
import java.nio.ByteBuffer;

/** Premultiplied volume layer, used only for large, nearby contrails. */
final class ContrailTarget {
    private static final String VS = ShaderSource.load("effects/contrail.vsh");
    private static final String FS = ShaderSource.load("effects/contrail.fsh");
    private int fbo,texture,program,w,h;
    private int uCloud,uDepth,uReverse;
    private boolean failed;

    boolean begin(int width,int height) {
        if (failed) return false;
        int old=GlStateManager._getInteger(GL30.GL_FRAMEBUFFER_BINDING);
        try {
            if (program==0) {
                program=GlShaders.link("trail resolve",GlShaders.compile(GL20.GL_VERTEX_SHADER,"trail vs",VS),
                        GlShaders.compile(GL20.GL_FRAGMENT_SHADER,"trail fs",FS));
                uCloud=GL20.glGetUniformLocation(program,"cloud");
                uDepth=GL20.glGetUniformLocation(program,"depth");
                uReverse=GL20.glGetUniformLocation(program,"reverseZ");
            }
            if (w!=width || h!=height) {
                freeTarget();
                w=width; h=height;
                texture=GlStateManager._genTexture();
                GlStateManager._activeTexture(GL13.GL_TEXTURE1);
                GlStateManager._bindTexture(texture);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D,GL11.GL_TEXTURE_MIN_FILTER,GL11.GL_NEAREST);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D,GL11.GL_TEXTURE_MAG_FILTER,GL11.GL_NEAREST);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D,GL11.GL_TEXTURE_WRAP_S,GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D,GL11.GL_TEXTURE_WRAP_T,GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D,0,GL30.GL_RGBA16F,w,h,0,GL11.GL_RGBA,GL11.GL_FLOAT,(ByteBuffer)null);
                GlStateManager._bindTexture(0);
                GlStateManager._activeTexture(GL13.GL_TEXTURE0);
                fbo=GlStateManager.glGenFramebuffers();
                GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER,fbo);
                GlStateManager._glFramebufferTexture2D(GL30.GL_FRAMEBUFFER,GL30.GL_COLOR_ATTACHMENT0,GL11.GL_TEXTURE_2D,texture,0);
                if (GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER)!=GL30.GL_FRAMEBUFFER_COMPLETE)
                    throw new IllegalStateException("Incomplete cloud framebuffer");
            }
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER,fbo);
            GlStateManager._viewport(0,0,w,h);
            GlStateManager._colorMask(0,0xF);
            GL30.glClearBufferfv(GL11.GL_COLOR,0,CLEAR);
            return true;
        } catch (RuntimeException e) {
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER,old);
            failed=true;
            McooLightIrisAddon.LOGGER.warn("Using full resolution for contrails",e);
            return false;
        }
    }
    private static final float[] CLEAR = {0,0,0,0};

    void composite(GlFramebuffer target,int width,int height,boolean reverseZ) {
        IrisPipelineAccess.forceBindFramebuffer(target);
        GlStateManager._viewport(0,0,width,height);
        GlStateManager._colorMask(0,0x7);
        GlStateManager._disableCull();
        GlStateManager._glUseProgram(program);
        GL20.glUniform1i(uCloud,1);
        GL20.glUniform1i(uDepth,6);
        GL20.glUniform1i(uReverse,reverseZ?1:0);
        GlStateManager._activeTexture(GL13.GL_TEXTURE1);
        GlStateManager._bindTexture(texture);
        GlStateManager._drawArrays(GL11.GL_TRIANGLES,0,3);
        GlStateManager._bindTexture(0);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
    }
    private void freeTarget() {
        if(fbo>0) GlStateManager._glDeleteFramebuffers(fbo);
        if(texture>0) GlStateManager._deleteTexture(texture);
        fbo=texture=w=h=0;
    }
    void destroy() {
        freeTarget();
        if(program>0) GlStateManager.glDeleteProgram(program);
        program=0;
        failed=false;
    }
}
