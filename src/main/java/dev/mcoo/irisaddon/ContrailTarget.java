package dev.mcoo.irisaddon;

import com.mojang.blaze3d.opengl.GlStateManager;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import org.lwjgl.opengl.*;
import java.nio.ByteBuffer;

/** Premultiplied volume layer, used only for large, nearby contrails. */
final class ContrailTarget {
    private static final String VS = """
            #version 330 core
            out vec2 uv;
            void main(){
                uv=vec2((gl_VertexID<<1)&2,gl_VertexID&2);
                gl_Position=vec4(uv*2.-1.,0.,1.);
            }
            """;
    private static final String FS = """
            #version 330 core
            uniform sampler2D cloud;
            uniform sampler2D depth;
            uniform int reverseZ;
            in vec2 uv;
            out vec4 color;
            float distanceProxy(vec2 p){
                float d=texture(depth,p).r;
                return max(reverseZ==0 ? 1.-d : d,1.e-6);
            }
            void main(){
                vec2 size=vec2(textureSize(cloud,0));
                vec2 f=uv*size-.5;
                vec2 q=floor(f);
                f=fract(f);
                float center=distanceProxy(uv);
                vec4 c=vec4(0);
                float sum=0.;
                for(int y=0;y<2;y++) for(int x=0;x<2;x++){
                    vec2 p=(q+vec2(x,y)+.5)/size;
                    float w=(x==0?1.-f.x:f.x)*(y==0?1.-f.y:f.y);
                    float delta=abs(distanceProxy(p)-center)/center;
                    w/=1.+64.*delta*delta;
                    c+=texture(cloud,p)*w;
                    sum+=w;
                }
                color=c/max(sum,.025);
            }
            """;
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
