#version 330 core
out vec2 vUV;

void main() {
    // 无 VBO 全屏三角形：顶点 0/1/2 -> (-1,-1) / (3,-1) / (-1,3)
    vec2 pos = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    vUV = pos;
    gl_Position = vec4(pos * 2.0 - 1.0, 0.0, 1.0);
}
