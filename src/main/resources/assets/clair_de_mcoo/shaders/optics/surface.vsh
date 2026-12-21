#version 330 core
layout(location = 0) in vec3 aPos;

uniform sampler2D uSplatData;
uniform mat4 uViewProj;

flat out int vSplatIndex;

void main() {
    int base = gl_InstanceID * 2;
    ivec2 tc = ivec2(base & 255, base >> 8);
    vec4 t0 = texelFetch(uSplatData, tc, 0);
    float radius = max(t0.w * 2.4, 0.25);
    vec3 p = t0.xyz + aPos * radius;
    vSplatIndex = gl_InstanceID;
    gl_Position = uViewProj * vec4(p, 1.0);
}
