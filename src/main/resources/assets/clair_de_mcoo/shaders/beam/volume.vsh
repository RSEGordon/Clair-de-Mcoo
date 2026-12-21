#version 330 core
layout(location = 0) in vec3 aPos;

uniform mat4 uViewProj;
uniform vec3 uApex;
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
    if (uMirrorPass != 0) {
        // Clockwise fullscreen triangle, front faces are culled.
        vec2 uv = vec2(gl_VertexID & 2, (gl_VertexID << 1) & 2);
        gl_Position = vec4(uv * 2.0 - 1.0, 0.0, 1.0);
        vCamRelPos = vec3(0.0);
        return;
    }
    // Unit cone (apex at origin, base z=1 radius 1) transformed into
    // camera-relative world space, once per beam.
    vec3 p = uApex + uSideScaled * aPos.x + uSide2Scaled * aPos.y + uAxisScaled * aPos.z;
    vCamRelPos = p;
    gl_Position = uViewProj * vec4(p, 1.0);
}
