#version 330 core

in vec3 vColor;
in float vLinearZ;
out vec4 fragColor;

uniform sampler2D uSceneDepth;
uniform mat4 uInvProj;
uniform vec2 uMaskResolution;
uniform int uReverseZ;
uniform float uDepthTolerance;
uniform float uHdrGain;

float linearViewZ(vec2 ndcXY, float ndcZ) {
    vec4 view = uInvProj * vec4(ndcXY, ndcZ, 1.0);
    if (abs(view.w) < 1.0e-6) {
        return -1.0;
    }
    return -view.z / view.w;
}

void main() {
    vec2 screenUv = gl_FragCoord.xy / uMaskResolution;
    float sceneDepth = texture(uSceneDepth, screenUv).r;
    float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
    bool skyOrFar = abs(sceneDepth - farValue) < 1.0e-7;
    if (!skyOrFar) {
        vec2 ndcXY = screenUv * 2.0 - 1.0;
        float sceneNdcZ = (uReverseZ != 0)
                ? (1.0 - sceneDepth) * 2.0 - 1.0
                : sceneDepth * 2.0 - 1.0;
        float sceneLinearZ = linearViewZ(ndcXY, sceneNdcZ);
        float tol = min(uDepthTolerance, clamp(vLinearZ * 0.004, 0.012, 0.06));
        if (sceneLinearZ > 0.0 && vLinearZ > sceneLinearZ + tol) {
            discard;
        }
    }
    fragColor = vec4(vColor * uHdrGain, 1.0);
}
