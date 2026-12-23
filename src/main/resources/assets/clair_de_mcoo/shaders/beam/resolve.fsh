#version 330 core

uniform sampler2D uBeams;
out vec4 fragColor;

void main() {
    vec3 light = texelFetch(uBeams, ivec2(gl_FragCoord.xy), 0).rgb;
    if (max(light.r, max(light.g, light.b)) <= 0.0) discard;
    // One stable sub-LSB dither for the entire layer. Preserve unlit channels.
    float noise = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
    fragColor = vec4(floor(light * 255.0 + noise) / 255.0, 0.0);
}
