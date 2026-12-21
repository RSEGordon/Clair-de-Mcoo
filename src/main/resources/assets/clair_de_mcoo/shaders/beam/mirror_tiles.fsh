#version 330 core
uniform sampler2D uMirrorData;
layout(location = 0) out float occupied;

// Reject a whole tile only if every texel would be rejected by volume.fsh.
// Use a slightly looser normal cutoff to cover floating-point roundoff.
void main() {
    ivec2 origin = ivec2(gl_FragCoord.xy) * 16;
    ivec2 end = min(origin + 16, textureSize(uMirrorData, 0));
    occupied = 0.0;
    for (int y = origin.y; y < end.y; ++y) {
        for (int x = origin.x; x < end.x; ++x) {
            vec4 m = texelFetch(uMirrorData, ivec2(x, y), 0);
            if (m.a >= 0.025 && m.a < 1.0 && dot(m.rgb, m.rgb) >= 0.799) {
                occupied = 1.0;
                return;
            }
        }
    }
}
