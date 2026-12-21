#version 330 core
in vec2 vScreen;
out vec4 fragColor;
uniform vec4 uRect;    // x, y, width, height (pixels, bottom-left origin)
uniform vec4 uColorA;  // bright cyan
uniform vec4 uColorB;  // dark cyan
void main() {
    vec2 rel = (vScreen - uRect.xy) / uRect.zw;
    if (rel.x < 0.0 || rel.y < 0.0 || rel.x > 1.0 || rel.y > 1.0) {
        discard;
    }
    float border = 0.0;
    if (rel.x < 0.08 || rel.x > 0.92 || rel.y < 0.08 || rel.y > 0.92) {
        border = 1.0;
    }
    vec3 color = mix(uColorB.rgb, uColorA.rgb, rel.y);
    color = mix(color, vec3(1.0), border * 0.85);
    float alpha = mix(uColorA.a, 0.92, border);
    fragColor = vec4(color, alpha);
}
