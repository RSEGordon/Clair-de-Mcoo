#version 330 core

in vec2 vUv;
in float vSlip;
in vec4 vColor;
in float vLinearZ;
layout(location = 0) out vec4 fragColor;

uniform sampler2D uFullDepth;
uniform sampler2D uOpaqueDepth;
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
    float opaqueZ = linearViewZ(uOpaqueDepth, screenUv);
    vec2 footprint = fwidth(vUv);

    // 被车轮、车身、玩家或前景方块挡住的刹车印直接丢弃（绝不穿模透出车底！）
    if (fullZ + 0.05 < vLinearZ) {
        discard;
    }
    // Do not compare against opaqueZ here. Shaderpacks can reconstruct that
    // depth with small per-tile differences, which alternately discards
    // neighboring skid quads and produces dashed marks on flat ground. The
    // full-depth occlusion test above still hides marks behind the vehicle and
    // foreground geometry.

    // 程序化真实橡胶胎纹：左右羽化 + 中央双排水槽纹理 + 细微橡胶颗粒感
    float u = vUv.x; // -1..+1 across tire width
    float edge = 1.0 - smoothstep(0.58, 1.0, abs(u));
    float detail = 1.0 - smoothstep(0.08, 0.38, footprint.x);
    float channel = (abs(u) - 0.30) * 11.0;
    float groove1 = 1.0 - detail * 0.32 * exp(-channel * channel);
    float groove2 = 1.0 - detail * 0.20 * exp(-u * u * 256.0);
    // Do not modulate opacity along vUv.y: at the short tessellation scale it
    // becomes visible as a row of repeated dashes instead of a tire mark.
    float grain = 1.0;
    // Keep the longitudinal mark continuous. The former periodic cosine cut
    // made every ribbon look like separated dashes, especially on curved
    // tracks where vUv.y changes with each tessellated segment.
    float alpha = vColor.a * edge * mix(groove1 * groove2, 1.0, vSlip) * grain;
    if (alpha < 0.008) {
        discard;
    }
    // 夜晚略压暗、白天保持真实深炭黑/泥沙压痕
    vec3 col = vColor.rgb * mix(0.45, 1.0, uAmbient);
    fragColor = vec4(col, clamp(alpha, 0.0, 0.88));
}
