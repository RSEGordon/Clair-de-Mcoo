#version 330

uniform sampler2D Sampler0;
uniform sampler2D Sampler1;
in vec2 texCoord0;
in vec4 vertexColor;
out vec4 fragColor;

void main() {
    // The HUD follows the curved mesh. Screen-space glass must stay registered to the world.
    vec4 hud = texture(Sampler0, texCoord0) * vertexColor;
    if (hud.a <= 0.30 || hud.a >= 0.999) {
        fragColor = hud;
        return;
    }
    vec2 screenUv = gl_FragCoord.xy / vec2(textureSize(Sampler0, 0));
    vec4 backdrop = textureLod(Sampler1, screenUv, 0.0);
    float light = dot(backdrop.rgb, vec3(0.2126, 0.7152, 0.0722));
    vec3 tint = mix(vec3(light), backdrop.rgb, 0.91);
    // Lift the floor in caves and roll off snow / bright skies beneath white labels.
    tint *= 1.05 / (1.0 + 0.60 * light * light);
    tint += 0.058 * (1.0 - light) * (1.0 - light);
    // Premultiplied source-over. Only the unoccupied coverage receives the filtered world.
    float coverage = smoothstep(0.30, 0.48, hud.a) * backdrop.a * (1.0 - hud.a);
    fragColor = hud + vec4(clamp(tint, 0.0, 1.0), 1.0) * coverage;
}
