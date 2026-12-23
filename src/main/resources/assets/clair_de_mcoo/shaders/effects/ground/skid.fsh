#version 330 core

in float vSide;
in float vSlip;
in vec4 vColor;
in float vLinearZ;
layout(location = 0) out vec4 fragColor;

uniform sampler2D uFullDepth;
uniform mat4 uInvProj;
uniform vec2 uResolution;
uniform int uReverseZ;
uniform float uAmbient;

float linearViewZ(sampler2D depthTex, vec2 uv) {
    float d = texture(depthTex, uv).r;
    float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
    if (abs(d - farValue) <= 1.0e-7) {
        return 1.0e6;
    }
    float ndcZ = (uReverseZ != 0) ? (1.0 - d) * 2.0 - 1.0 : d * 2.0 - 1.0;
    vec4 view = uInvProj * vec4(uv * 2.0 - 1.0, ndcZ, 1.0);
    if (abs(view.w) < 1.0e-6) {
        return 1.0e6;
    }
    return -(view.z / view.w);
}

void main() {
    vec2 screenUv = gl_FragCoord.xy / uResolution;
    float fullZ = linearViewZ(uFullDepth, screenUv);
    float footprint = fwidth(vSide);

    // Allow up to one pixel of depth mismatch at grazing angles, keeping the
    // tighter cutoff at the wheels and other nearby foreground geometry.
    float bias = clamp(fwidth(vLinearZ), 0.05, 0.20);
    if (fullZ + bias < vLinearZ) {
        discard;
    }

    // 胎纹只沿宽度变化，纵向由接触点之间的滑移和压力插值。
    float u = vSide; // -1..+1 across tire width
    float edge = 1.0 - smoothstep(0.58, 1.0, abs(u));
    float detail = 1.0 - smoothstep(0.08, 0.38, footprint);
    float channel = (abs(u) - 0.30) * 11.0;
    float groove1 = 1.0 - detail * 0.32 * exp(-channel * channel);
    float groove2 = 1.0 - detail * 0.20 * exp(-u * u * 256.0);
    float alpha = vColor.a * edge * mix(groove1 * groove2, 1.0, vSlip);
    if (alpha < 0.008) {
        discard;
    }
    // 夜晚略压暗、白天保持真实深炭黑/泥沙压痕
    vec3 col = vColor.rgb * mix(0.45, 1.0, uAmbient);
    fragColor = vec4(col, clamp(alpha, 0.0, 0.88));
}
