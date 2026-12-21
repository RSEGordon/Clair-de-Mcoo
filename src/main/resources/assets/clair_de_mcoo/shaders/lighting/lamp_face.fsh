#version 330 core

in vec3 vColor;
in float vLinearZ;
out vec4 fragColor;

uniform sampler2D uSceneDepth;
uniform mat4 uInvProj;
uniform vec2 uResolution;
uniform int uReverseZ;
uniform float uTolerance;
uniform float uGain;
uniform int uPhoto;

float linearViewZ(vec2 ndcXY, float ndcZ) {
    vec4 view = uInvProj * vec4(ndcXY, ndcZ, 1.0);
    if (abs(view.w) < 1.0e-6) {
        return -1.0;
    }
    return -(view.z / view.w);
}

void main() {
    vec2 screenUv = gl_FragCoord.xy / uResolution;
    float sceneDepth = texture(uSceneDepth, screenUv).r;
    float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
    if (abs(sceneDepth - farValue) > 1.0e-7) {
        vec2 ndcXY = screenUv * 2.0 - 1.0;
        float sceneNdcZ = (uReverseZ != 0)
                ? (1.0 - sceneDepth) * 2.0 - 1.0
                : sceneDepth * 2.0 - 1.0;
        float sceneLinearZ = linearViewZ(ndcXY, sceneNdcZ);
        // 按距离自适应收紧贴合容差（近距 0.006~0.012 格），既防露面 Z-fighting 又杜绝薄翼子板透出内部尾灯
        float tol = clamp(vLinearZ * 0.0025, 0.006, uTolerance);
        if (sceneLinearZ > 0.0 && vLinearZ > sceneLinearZ + tol) {
            discard;
        }
    }

    vec3 col = vColor * uGain;
    if (uPhoto != 0) {
        fragColor = vec4(max(col * 1.35, vec3(0.0)), 0.0);
        return;
    }
    col = 1.0 - exp(-col * 1.35);
    col = min(col, vec3(0.94));
    if (max(max(col.r, col.g), col.b) < 1.0e-4) {
        discard;
    }
    fragColor = vec4(col, 0.0);
}
