#version 330 core
layout(location=0) in vec3 aPosition;
uniform mat4 uViewProj;
uniform int uCopy;
uniform int uReverse;
void main() {
    if (uCopy != 0) {
        vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
        gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
    } else {
        gl_Position = uViewProj * vec4(aPosition, 1.0);
        if (uReverse != 0) gl_Position.z = -gl_Position.z;
    }
}
