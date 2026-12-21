#version 330 core
uniform sampler2D uOpaque;
uniform int uCopy;
void main() {
    gl_FragDepth = uCopy != 0 ? texelFetch(uOpaque, ivec2(gl_FragCoord.xy), 0).r : gl_FragCoord.z;
}
