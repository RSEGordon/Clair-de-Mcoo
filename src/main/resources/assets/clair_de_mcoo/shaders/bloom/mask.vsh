#version 330 core
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec2 aUV;
layout(location = 2) in vec3 aTint;
layout(location = 3) in float aIntensity;

uniform mat4 uViewProj;

out vec2 vUV;
out vec3 vTint;
out float vIntensity;
out float vLinearZ;

void main() {
    vUV = aUV;
    vTint = aTint;
    vIntensity = aIntensity;
    vec4 clip = uViewProj * vec4(aPos, 1.0);
    // 对任何透视投影矩阵，clip.w 恒等于精确线性视图深度 (-viewPos.z)，不受 Reverse-Z/ClipControl 影响。
    vLinearZ = clip.w;
    gl_Position = clip;
}
