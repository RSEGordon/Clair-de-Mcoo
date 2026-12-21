#version 330 core

in vec2 vUV;
out vec4 fragColor;

uniform sampler2D uSource;
uniform vec2 uTexelSize;
uniform vec2 uDirection;
uniform float uRadius;

const float W0 = 0.204164;
const float W1 = 0.180174;
const float W2 = 0.123832;
const float W3 = 0.066282;
const float W4 = 0.027630;

void main() {
    vec2 stepUv = uTexelSize * uDirection * uRadius;
    vec4 sum = texture(uSource, vUV) * W0;
    sum += (texture(uSource, vUV + stepUv) + texture(uSource, vUV - stepUv)) * W1;
    sum += (texture(uSource, vUV + stepUv * 2.0) + texture(uSource, vUV - stepUv * 2.0)) * W2;
    sum += (texture(uSource, vUV + stepUv * 3.0) + texture(uSource, vUV - stepUv * 3.0)) * W3;
    sum += (texture(uSource, vUV + stepUv * 4.0) + texture(uSource, vUV - stepUv * 4.0)) * W4;
    fragColor = sum;
}
