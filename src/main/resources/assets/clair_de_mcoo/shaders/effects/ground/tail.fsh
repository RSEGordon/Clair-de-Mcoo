#version 330 core
in vec3 vCamRelPos;
in vec3 vColor;
in vec4 vMeta;
layout(location = 0) out vec4 fragColor;

uniform sampler2D uFullDepth;
uniform mat4 uInvProj;
uniform vec2 uResolution;
uniform int uReverseZ;
uniform float uTime;
uniform float uAmbient;

float linearSceneDist(vec2 uv) {
    float d = texture(uFullDepth, uv).r;
    float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
    if (abs(d - farValue) <= 1.0e-7) {
        return 1.0e6;
    }
    vec2 ndcXY = uv * 2.0 - 1.0;
    float ndcZ = (uReverseZ != 0) ? (1.0 - d) * 2.0 - 1.0 : d * 2.0 - 1.0;
    vec4 viewPos = uInvProj * vec4(ndcXY, ndcZ, 1.0);
    if (viewPos.w <= 1.0e-6) {
        return 1.0e6;
    }
    return length(viewPos.xyz / viewPos.w);
}

void main() {
    vec2 uv = gl_FragCoord.xy / uResolution;
    float tScene = linearSceneDist(uv);
    float tFrag = length(vCamRelPos);
    // 严格被车体/墙壁遮挡，同时在紧贴尾灯罩处留自然过渡（绝不在灯后削出断隙）
    float depthSoft = smoothstep(-0.12, 0.08, tScene - tFrag);
    if (depthSoft <= 0.002) {
        discard;
    }

    float side = vMeta.x;
    float age = clamp(vMeta.y, 0.0, 1.0);
    float intensity = vMeta.z;
    float arcLen = vMeta.w;

    // 长曝光流光截面：纯白炽热纤芯 + 鲜亮原色霓虹外晕（兼容红尾灯与任意航天器离子色温）
    float s2 = side * side;
    float core = exp(-14.0 * s2);
    float aura = exp(-3.2 * s2) * (1.0 - smoothstep(0.18, 1.0, abs(side)));
    float tailFade = pow(max(0.0, 1.0 - age), 1.45);
    float flow = 0.91 + 0.09 * sin(arcLen * 2.2 - uTime * 24.0);
    float nightBoost = mix(1.32, 0.80, uAmbient);

    vec3 hotCore = mix(vColor, vec3(max(vColor.r, max(vColor.g, vColor.b))), 0.45);
    vec3 energy = (vColor * aura * 1.20 + hotCore * core * 1.12)
            * (intensity * tailFade * flow * nightBoost * depthSoft);
    vec3 outRgb = 1.0 - exp(-energy);
    if (max(outRgb.r, max(outRgb.g, outRgb.b)) < 0.003) {
        discard;
    }
    fragColor = vec4(outRgb, 0.0);
}
