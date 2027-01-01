#version 330

uniform sampler2D InSampler;
in vec2 texCoord;
out vec4 fragColor;

void main() {
    vec2 pixel = 1.0 / vec2(textureSize(InSampler, 0));
#if ACRYLIC_STEP == 0
    // Four linear taps cover a 4 x 4 footprint before reducing each axis by four.
    vec3 color = texture(InSampler, texCoord - pixel).rgb
               + texture(InSampler, texCoord + pixel).rgb
               + texture(InSampler, texCoord + vec2(-pixel.x, pixel.y)).rgb
               + texture(InSampler, texCoord + vec2(pixel.x, -pixel.y)).rgb;
    fragColor = vec4(color * 0.25, 1.0);
#else
    // Pair adjacent samples of a 17-tap Gaussian. Keep the apparent width on high-DPI screens.
    float spread = clamp(float(textureSize(InSampler, 0).y) / 190.0, 1.15, 2.45);
#if ACRYLIC_STEP == 1
    vec2 axis = vec2(pixel.x * spread, 0.0);
#else
    vec2 axis = vec2(0.0, pixel.y * spread);
#endif
    const vec4 offsets = vec4(1.472635, 3.436431, 5.400891, 7.366364);
    const vec4 weights = vec4(0.2013927, 0.1407063, 0.0737849, 0.0290370);
    vec3 color = texture(InSampler, texCoord).rgb * 0.1101582;
    for (int i = 0; i < 4; ++i) {
        vec2 shift = axis * offsets[i];
        color += (texture(InSampler, texCoord + shift).rgb
               +  texture(InSampler, texCoord - shift).rgb) * weights[i];
    }
    fragColor = vec4(color, 1.0);
#endif
}
