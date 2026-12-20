package dev.mcoo.irisaddon;

import com.mojang.blaze3d.opengl.GlStateManager;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.lwjgl.opengl.*;

/** One projected rectangle per display. The scene copy is shared by all batches. */
final class DisplayLightPass {
    private static final String VS = """
            #version 330 core
            uniform vec4 lamps[128];
            uniform mat4 vp;
            flat out vec4 source;
            flat out vec4 power;
            void main() {
                source = lamps[2*gl_InstanceID];
                power = lamps[2*gl_InstanceID+1];
                vec2 corner = vec2(gl_VertexID & 1, gl_VertexID >> 1)*2.0-1.0;
                vec4 c = vp * vec4(source.xyz,1);
                vec2 bound = vec2(length(vec3(vp[0].x,vp[1].x,vp[2].x)),
                                  length(vec3(vp[0].y,vp[1].y,vp[2].y)))*source.w;
                vec2 pos = corner;
                if(c.w > source.w) {
                    vec2 edge = c.xy + bound*corner;
                    pos = edge / (c.w - sign(edge*corner)*source.w);
                } else if(c.w < -source.w) pos = vec2(2);
                gl_Position = vec4(pos,0,1);
            }
            """;
    private static final String FS = """
            #version 330 core
            flat in vec4 source;
            flat in vec4 power;
            uniform sampler2D depthMap, scene;
            uniform sampler3D grid;
            uniform mat4 inverseVP;
            uniform vec3 origin;
            uniform ivec3 base;
            uniform int reverseZ;
            uniform int photo;
            uniform vec2 size;
            out vec4 color;
            bool blocked(vec3 p, vec3 dir, float dist) {
                vec3 start = p + origin + dir*0.035;
                ivec3 cell = ivec3(floor(start));
                ivec3 stepDir = ivec3(sign(dir));
                vec3 stride = 1.0/max(abs(dir),vec3(0.000001));
                vec3 next = mix(fract(start),1.0-fract(start),step(vec3(0),dir))*stride;
                for(int i=0;i<12;i++) {
                    vec2 code = texelFetch(grid,(cell+base)&ivec3(255),0).rg;
                    if(int(round(code.r*255.0))==1 && code.g==0.0) return true;
                    float t = min(next.x,min(next.y,next.z));
                    if(t >= dist-0.06) break;
                    ivec3 mask = ivec3(lessThanEqual(next,vec3(t)));
                    cell += mask*stepDir;
                    next += stride*vec3(mask);
                }
                return false;
            }
            void main() {
                vec2 uv = gl_FragCoord.xy/size;
                float d = texture(depthMap,uv).r;
                if(reverseZ!=0) d=1.0-d;
                vec4 h = inverseVP * vec4(uv*2.0-1.0,d*2.0-1.0,1);
                vec3 p = h.xyz/max(h.w,0.000001);
                vec3 n = cross(dFdx(p),dFdy(p));
                vec3 delta = source.xyz-p;
                float dist = length(delta);
                if(d>=1.0 || dist>=source.w || dist<0.001 || dot(n,n)<1e-16) discard;
                n=normalize(n);
                if(dot(n,p)>0.0) n=-n;
                vec3 dir=delta/dist;
                float facing=max(dot(n,dir),0.0);
                if(facing<=0.0 || blocked(p+n*0.015,dir,dist)) discard;
                float t=dist/source.w;
                float falloff=(1.0-smoothstep(0.25,1.0,t))/(1.0+7.0*t*t);
                vec3 albedo=texture(scene,uv).rgb;
                vec3 lit=power.rgb*power.a*falloff*sqrt(facing)*(0.07+1.4*sqrt(max(albedo,vec3(0))));
                if (photo != 0) { color=vec4(max(lit,vec3(0)),0); return; }
                color=vec4(lit/(1.0+max(lit.r,max(lit.g,lit.b))),0);
            }
            """;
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
