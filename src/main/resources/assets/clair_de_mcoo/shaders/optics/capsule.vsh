#version 330 core
layout(location = 0) in vec3 aPos;

uniform sampler2D uSegData;
uniform mat4 uViewProj;

flat out int vIndex;

void main() {
    int base = gl_InstanceID * 4;
    ivec2 tc = ivec2(base & 255, base >> 8);
    vec4 t0 = texelFetch(uSegData, tc, 0);
    vec4 t1 = texelFetch(uSegData, tc + ivec2(1, 0), 0);
    vec3 p0 = t0.xyz;
    float r0 = t0.w;
    vec3 p1 = t1.xyz;
    float r1 = t1.w;
    vec3 seg = p1 - p0;
    float len = length(seg);
    vec3 dir = len > 1.0e-5 ? seg / len : vec3(0.0, 1.0, 0.0);
    vec3 up = abs(dir.y) < 0.9 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
    vec3 u = normalize(cross(dir, up));
    vec3 v = cross(dir, u);
    // Bound each end separately, especially for long rays starting near the eye.
    float margin = 1.45 * (aPos.z < 0.0 ? r0 : r1);
    vec3 p = (aPos.z < 0.0 ? p0 : p1) + (u * aPos.x + v * aPos.y) * margin;
    vIndex = gl_InstanceID;
    gl_Position = uViewProj * vec4(p, 1.0);
}
