#version 330 core
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aUv;
layout(location = 2) in vec4 aColor;

uniform mat4 uViewProj;

out vec2 vUv;
out float vSlip;
out vec4 vColor;
out float vLinearZ;

void main() {
    vUv = aUv.xy;
    vSlip = aUv.z;
    vColor = aColor;
    vec4 clip = uViewProj * vec4(aPos, 1.0);
    vLinearZ = clip.w;
    gl_Position = clip;
}
