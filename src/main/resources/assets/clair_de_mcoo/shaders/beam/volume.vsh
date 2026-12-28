#version 330 core
layout(location = 0) in vec3 aPos;

uniform mat4 uViewProj;
uniform vec3 uApex;
uniform float uTanHalf;
#ifdef MCOO_FIXTURE
const vec4 uEmitter = vec4(0.0);
#else
uniform vec4 uEmitter;
#endif

// A closed box bounds the parallel beam. The fragment shader clips to the exact cylinder.
const int boxIndices[36] = int[36](
    0,2,3, 0,3,1, 4,5,7, 4,7,6,
    0,1,5, 0,5,4, 2,6,7, 2,7,3,
    0,4,6, 0,6,2, 1,3,7, 1,7,5);
uniform vec3 uSideScaled;
uniform vec3 uSide2Scaled;
uniform vec3 uAxisScaled;

uniform int uMirrorPass;
uniform sampler2D uMirrorTiles;
uniform vec2 uResolution;
out vec3 vCamRelPos;

void main() {
    if (uMirrorPass == 2) {
        int columns = textureSize(uMirrorTiles, 0).x;
        ivec2 tile = ivec2(gl_InstanceID % columns, gl_InstanceID / columns);
        vCamRelPos = vec3(0.0);
        gl_Position = vec4(2.0, 2.0, 0.0, 1.0);
        if (texelFetch(uMirrorTiles, tile, 0).r > 0.0) {
            // Clockwise triangle strip. Clip the final partial tile at the viewport.
            ivec2 corner = ivec2(gl_VertexID >> 1, gl_VertexID & 1);
            gl_Position.xy = vec2((tile + corner) * 16) * 2.0 / uResolution - 1.0;
        }
        return;
    }
    if (uMirrorPass != 0 || uEmitter.x > 0.5) {
        // Clockwise fullscreen triangle, front faces are culled.
        vec2 uv = vec2(gl_VertexID & 2, (gl_VertexID << 1) & 2);
        gl_Position = vec4(uv * 2.0 - 1.0, 0.0, 1.0);
        vCamRelPos = vec3(0.0);
        return;
    }
    // Unit cone (apex at origin, base z=1 radius 1) transformed into
    // camera-relative world space, once per beam.
    vec3 local = aPos;
    if (uTanHalf == 0.0) {
        int i = boxIndices[gl_VertexID];
        local = vec3((i & 1) * 2 - 1, (i & 2) - 1, i >> 2);
    }
    vec3 p = uApex + uSideScaled * local.x + uSide2Scaled * local.y + uAxisScaled * local.z;
    vCamRelPos = p;
    gl_Position = uViewProj * vec4(p, 1.0);
}
