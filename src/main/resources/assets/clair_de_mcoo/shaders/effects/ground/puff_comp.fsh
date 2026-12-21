#version 330 core
in vec2 vUv;
layout(location = 0) out vec4 fragColor;
uniform sampler2D uPuffTex;
void main() {
    vec4 c = texture(uPuffTex, vUv);
    if (c.a < 0.003) {
        discard;
    }
    // 还原真实烟雾色并强制物理上限 + 柔和最大不透明度封顶（保留半透层次，绝不变成不透明实心白块！）
    vec3 rgb = c.rgb / max(c.a, 1.0e-4);
    float maxR = max(rgb.r, max(rgb.g, rgb.b));
    if (maxR > 0.88) {
        rgb *= 0.88 / maxR;
    }
    float finalA = 0.82 * (1.0 - exp(-c.a * 1.55));
    fragColor = vec4(rgb * finalA, finalA);
}
