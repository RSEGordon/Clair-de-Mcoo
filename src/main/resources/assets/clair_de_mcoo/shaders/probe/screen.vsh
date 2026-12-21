#version 330 core
uniform vec2 uResolution;
out vec2 vScreen;
void main() {
    vec2 p = vec2(gl_VertexID == 1 ? 3.0 : -1.0,
                  gl_VertexID == 2 ? 3.0 : -1.0);
    vScreen = (p * 0.5 + 0.5) * uResolution;
    gl_Position = vec4(p, 0.0, 1.0);
}
