#version 330 core

in vec2 vUV;
out vec4 fragColor;

uniform sampler2D uBloom0;
uniform sampler2D uBloom1;
uniform sampler2D uBloom2;
uniform int uPhoto;

void main() {
    vec3 bloom = texture(uBloom0, vUV).rgb * 0.32
            + texture(uBloom1, vUV).rgb * 0.40
            + texture(uBloom2, vUV).rgb * 0.28;
    if (uPhoto != 0) {
        fragColor = vec4(max(bloom * 0.74, vec3(0.0)), 0.0);
        return;
    }
    // 柔和 HDR 软肩：再亮也不会超过 0.74，保留原材质细节并避免死白与色带。
    vec3 outColor = (1.0 - exp(-bloom)) * 0.74;
    if (max(max(outColor.r, outColor.g), outColor.b) < 1.0e-4) {
        discard;
    }
    fragColor = vec4(outColor, 0.0);
}
