#version 330 core
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aColor;

uniform mat4 uViewProj;

out vec3 vColor;
out float vLinearZ;

void main() {
    vColor = aColor;
    vec4 clip = uViewProj * vec4(aPos, 1.0);
    vLinearZ = clip.w;
    gl_Position = clip;
}
