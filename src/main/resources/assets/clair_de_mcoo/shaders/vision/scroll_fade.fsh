#version 330

uniform sampler2D Sampler0;
in vec2 texCoord0;
in vec4 vertexColor;
out vec4 fragColor;

void main() {
    // R runs from the interior towards the clip edge. G eases to zero at the scroll limit.
    float fade = smoothstep(0.0, 1.0, vertexColor.r) * vertexColor.g;
    // Destination and source share pixel coordinates, including any animated transforms.
    // Fade all four channels so the foreground remains premultiplied over the glass.
    vec4 content = texelFetch(Sampler0, ivec2(gl_FragCoord.xy), 0);
    fragColor = content * (1.0 - fade);
}
