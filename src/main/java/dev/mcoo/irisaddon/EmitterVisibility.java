package dev.mcoo.irisaddon;

import dev.mcoo.irisaddon.graphics.ShaderSource;
import org.joml.Vector3f;
import static org.lwjgl.opengl.GL33C.*;
import static dev.mcoo.irisaddon.VolumetricBeamRenderer.compileShader;
import static dev.mcoo.irisaddon.VolumetricBeamRenderer.linkProgram;

/** Clair's directional shadow map. Reuse one target across emitters, without
 * rendering a second scene or exposing the light buffer to Vector3. */
final class EmitterVisibility {
    private static final String[] VOXELS = {"VoxelTags","VoxelBits","VoxelPages","VoxelShapes","VoxelBoxes"};
    private final int[] views = new int[VOXELS.length];
    private int program, target, texture, size;
    private int origin, axis, side, up, reach, spread, shape, kind, drop, dims, min, wrap, clip;
    private boolean failed;

    boolean ready() {
        if (program != 0) return true;
        if (failed) return false;
        try {
            String source = EditorOptics.decoder.get();
            int vertex = compileShader(GL_VERTEX_SHADER, "visibility vertex", ShaderSource.load("optics/composite.vsh"));
            int fragment;
            try {
                fragment = compileShader(GL_FRAGMENT_SHADER, "visibility fragment", source);
            } catch (RuntimeException error) {
                glDeleteShader(vertex);
                throw error;
            }
            program = linkProgram("Clair emitter visibility", vertex, fragment);
            origin = uniform("uOrigin");
            axis = uniform("uAxis");
            side = uniform("uRight");
            up = uniform("uUp");
            reach = uniform("uReach");
            spread = uniform("uSpread");
            shape = uniform("uHalfSize");
            kind = uniform("uKind");
            drop = uniform("uDrop");
            clip = uniform("uClip");
            dims = uniform("VoxelDims");
            min = uniform("VoxelMin");
            wrap = uniform("VoxelWrap");
            int previous = glGetInteger(GL_CURRENT_PROGRAM);
            try {
                glUseProgram(program);
                for (int i=0; i<views.length; i++) glUniform1i(uniform(VOXELS[i]), i);
            } finally { glUseProgram(previous); }
            glGenTextures(views);
            target = glGenFramebuffers();
            texture = glGenTextures();
            return true;
        } catch (RuntimeException | LinkageError error) {
            destroy();
            failed = true;
            McooLightIrisAddon.LOGGER.error("Clair visibility unavailable, keeping Vector3 lighting",error);
            return false;
        }
    }

    private int uniform(String name) {
        int id = glGetUniformLocation(program, name);
        if (id < 0) throw new IllegalStateException("Missing emitter uniform " + name);
        return id;
    }

    private void allocate(int width) {
        if (size == width) return;
        int old = glGetInteger(GL_TEXTURE_BINDING_2D);
        int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        try {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            glBindTexture(GL_TEXTURE_2D, texture);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA32F,width,width,0,GL_RGBA,GL_FLOAT,0L);
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_TEXTURE_2D,texture,0);
            if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
                throw new IllegalStateException("Incomplete Clair emitter target");
            size = width;
        } finally {
            glBindTexture(GL_TEXTURE_2D,old);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER,unpack);
        }
    }

    // Called inside the beam pass. Restore the exact RGB screen-blend state
    // before returning to the cone shader, including the alpha write mask.
    int bake(EditorOptics.Grid grid, EditorOptics.Emitter e, int width, int height, boolean clipTransmission) {
        int previous = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int active = glGetInteger(GL_ACTIVE_TEXTURE);
        int shader = glGetInteger(GL_CURRENT_PROGRAM);
        int[] bindings = new int[views.length];
        int count = 0;
        try {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER,target);
            allocate(e.samples() > 4 ? 512 : 256);
            glUseProgram(program);
            glViewport(0,0,size,size);
            glDisable(GL_CULL_FACE);
            glDisablei(GL_BLEND,0);
            glColorMaski(0,true,true,true,true);
            for (int i=0; i<views.length; ++i) {
                glActiveTexture(GL_TEXTURE0+i);
                bindings[i]=glGetInteger(GL_TEXTURE_BINDING_BUFFER);
                count++;
                glBindTexture(GL_TEXTURE_BUFFER,views[i]);
                glTexBuffer(GL_TEXTURE_BUFFER,i == 4 ? GL_RGBA32F : GL_R32UI,grid.buffers()[i]);
            }
            glUniform4i(dims,grid.nx(),grid.ny(),grid.nz(),grid.entities());
            glUniform4i(min,grid.x(),grid.y(),grid.z(),0);
            glUniform4i(wrap,Math.floorMod(grid.x(),grid.nx()),Math.floorMod(grid.y(),grid.ny()),
                    Math.floorMod(grid.z(),grid.nz()),0);
            var beam = e.beam();
            glUniform3f(origin,(float)(beam.originX()-16.0*grid.x()),(float)(beam.originY()-16.0*grid.y()),
                    (float)(beam.originZ()-16.0*grid.z()));
            var basis = beam.basis();
            vector(axis,beam.axis());
            vector(side,basis[0]);
            vector(up,basis[1]);
            glUniform2f(shape,e.width()*.5f,e.height()*.5f);
            glUniform1i(kind,e.kind().ordinal()+1);
            glUniform1f(spread,beam.tanHalf());
            glUniform1f(drop,e.waterDrop());
            glUniform1i(clip,clipTransmission ? (e.directGlass() ? 2 : 1) : 0);
            glUniform1f(reach,beam.range());
            glDrawArrays(GL_TRIANGLES,0,3);
            return texture;
        } finally {
            for (int i=0; i<count; ++i) {
                glActiveTexture(GL_TEXTURE0+i);
                glBindTexture(GL_TEXTURE_BUFFER,bindings[i]);
            }
            glActiveTexture(active);
            glColorMaski(0,true,true,true,false);
            glEnablei(GL_BLEND,0);
            glEnable(GL_CULL_FACE);
            glUseProgram(shader);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER,previous);
            glViewport(0,0,width,height);
        }
    }

    private static void vector(int uniform, Vector3f v) { glUniform3f(uniform,v.x,v.y,v.z); }

    void destroy() {
        glDeleteTextures(views);
        java.util.Arrays.fill(views,0);
        if (target != 0) glDeleteFramebuffers(target);
        if (texture != 0) glDeleteTextures(texture);
        if (program != 0) glDeleteProgram(program);
        program = target = texture = size = 0;
        failed = false;
    }
}
