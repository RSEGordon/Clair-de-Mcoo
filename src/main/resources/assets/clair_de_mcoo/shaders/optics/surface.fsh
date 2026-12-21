#version 330 core

flat in int vSplatIndex;
layout(location = 0) out vec4 fragColor;

uniform sampler2D uSplatData;
uniform sampler2D uSceneDepth;
uniform sampler2D uFullDepth;
uniform sampler3D uVoxelTex;
uniform ivec3 uTexelBase;
uniform vec3 uCamMinusVoxelMin;
uniform ivec3 uVoxelSize;
uniform int uHasVoxelGrid;
uniform vec2 uResolution;
uniform int uReverseZ;
uniform mat4 uInvProj;
uniform mat4 uInvView;
uniform float uTime;
uniform vec3 uCamWorld;

const ivec3 VOXEL_MASK = ivec3(255, 255, 255);

int sampleWorldVoxel(vec3 camRelPos) {
    if (uHasVoxelGrid == 0) {
        return 0;
    }
    ivec3 local = ivec3(floor(uCamMinusVoxelMin + camRelPos));
    if (any(lessThan(local, ivec3(0))) || any(greaterThanEqual(local, uVoxelSize))) {
        return 0;
    }
    ivec3 texel = (local + uTexelBase) & VOXEL_MASK;
    vec2 rg = texelFetch(uVoxelTex, texel, 0).rg;
    return int(floor(rg.r * 255.0 + 0.5)) + (int(floor(rg.g * 255.0 + 0.5)) << 8);
}

bool isTransmissiveCode(int c) {
    return c >= 2 && c <= 19;
}

bool nearTransmissiveBlock(vec3 p, vec3 rd) {
    if (isTransmissiveCode(sampleWorldVoxel(p + rd * 0.06))
            || isTransmissiveCode(sampleWorldVoxel(p - rd * 0.06))) {
        return true;
    }
    const float eps = 0.13;
    return isTransmissiveCode(sampleWorldVoxel(p + vec3(eps, 0.0, 0.0)))
            || isTransmissiveCode(sampleWorldVoxel(p - vec3(eps, 0.0, 0.0)))
            || isTransmissiveCode(sampleWorldVoxel(p + vec3(0.0, 0.0, eps)))
            || isTransmissiveCode(sampleWorldVoxel(p - vec3(0.0, 0.0, eps)))
            || isTransmissiveCode(sampleWorldVoxel(p + vec3(0.0, eps, 0.0)))
            || isTransmissiveCode(sampleWorldVoxel(p - vec3(0.0, eps, 0.0)));
}

float waterCaustics(vec3 worldPos) {
    vec2 q = worldPos.xz * 0.75;
    float t = uTime * 0.9;
    q += 0.45 * vec2(
            sin(q.y * 1.6 + t * 0.85 + q.x * 0.3),
            sin(q.x * 1.4 - t * 0.7));
    float a = sin(q.x * 2.6 + sin(q.y * 2.2 + t * 1.1));
    float b = sin(q.y * 2.9 + sin(q.x * 2.4 - t * 0.9));
    float c = sin((q.x + q.y) * 2.2 + t * 0.6);
    float sum = a + b * 0.85 + c * 0.45;
    float ridge = 1.0 - clamp(abs(sum) * 0.55, 0.0, 1.0);
    return clamp(pow(clamp(ridge, 0.0, 1.0), 3.0), 0.0, 1.0);
}

void main() {
    int base = vSplatIndex * 2;
    ivec2 tc = ivec2(base & 255, base >> 8);
    vec4 t0 = texelFetch(uSplatData, tc, 0);
    vec4 t1 = texelFetch(uSplatData, tc + ivec2(1, 0), 0);
    vec3 pHit = t0.xyz;
    float splatRadius = max(t0.w, 0.01);
    vec3 colorEnergy = t1.rgb;
    int enc = int(floor(t1.a + 0.5));
    int normalIdx = enc & 7;
    bool inWater = (enc & 8) != 0;
    vec3 hitNormal;
    if (normalIdx == 0) hitNormal = vec3(1.0, 0.0, 0.0);
    else if (normalIdx == 1) hitNormal = vec3(-1.0, 0.0, 0.0);
    else if (normalIdx == 2) hitNormal = vec3(0.0, 1.0, 0.0);
    else if (normalIdx == 3) hitNormal = vec3(0.0, -1.0, 0.0);
    else if (normalIdx == 4) hitNormal = vec3(0.0, 0.0, 1.0);
    else hitNormal = vec3(0.0, 0.0, -1.0);

    vec2 screenUv = gl_FragCoord.xy / uResolution;
    float dOpaque = texture(uSceneDepth, screenUv).r;
    float dFull = texture(uFullDepth, screenUv).r;
    vec2 ndcXY = screenUv * 2.0 - 1.0;
    float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
    float opNdcZ = (uReverseZ != 0) ? (1.0 - dOpaque) * 2.0 - 1.0 : dOpaque * 2.0 - 1.0;
    vec4 opView = uInvProj * vec4(ndcXY, opNdcZ, 1.0);
    bool opSky = !(opView.w > 1.0e-6 && abs(dOpaque - farValue) > 1.0e-7);
    vec3 sceneViewPos = opSky ? vec3(0.0) : (opView.xyz / opView.w);
    float tScene = opSky ? 1.0e9 : length(sceneViewPos);
    bool isSky = opSky;
    vec3 camOrigin = (uInvView * vec4(0.0, 0.0, 0.0, 1.0)).xyz;
    float fullNdcZ = (uReverseZ != 0) ? (1.0 - dFull) * 2.0 - 1.0 : dFull * 2.0 - 1.0;
    vec4 fullView = uInvProj * vec4(ndcXY, fullNdcZ, 1.0);
    bool fullSky = !(fullView.w > 1.0e-6 && abs(dFull - farValue) > 1.0e-7);
    if (!fullSky) {
        vec3 fullViewPos = fullView.xyz / fullView.w;
        float tFull = length(fullViewPos);
        if (tFull + 0.04 < tScene) {
            vec3 pFull = (uInvView * vec4(fullViewPos, 1.0)).xyz;
            vec3 dirToFull = normalize(pFull - camOrigin);
            if (!nearTransmissiveBlock(pFull, dirToFull)) {
                sceneViewPos = fullViewPos;
                tScene = tFull;
                isSky = false;
            }
        }
    }

    vec3 pSurf = (uInvView * vec4(sceneViewPos, 1.0)).xyz;
    vec3 nRaw = cross(dFdx(pSurf), dFdy(pSurf));
    float nLen = length(nRaw);
    vec3 nSurf = nLen > 1.0e-8 ? nRaw / nLen : vec3(0.0, 1.0, 0.0);
    if (dot(nSurf, camOrigin - pSurf) < 0.0) {
        nSurf = -nSurf;
    }
    float depthJump = max(abs(dFdx(tScene)), abs(dFdy(tScene)));
    bool surfaceOk = !isSky && nLen > 1.0e-8
            && depthJump < 1.0 + tScene * 0.03
            && !any(isnan(nSurf));
    if (!surfaceOk) discard;
    vec3 dp = pSurf - pHit;
    if (abs(dot(dp, hitNormal)) > 0.50) discard;
    if (dot(nSurf, hitNormal) < 0.20) discard;
    float dist = length(dp);
    if (dist > splatRadius * 2.4) discard;
    float g = exp(-2.5 * (dist * dist) / (splatRadius * splatRadius));
    vec3 col = colorEnergy * g;
    if (inWater) {
        col = mix(col, col * vec3(0.74, 0.96, 1.00), 0.42);
        col *= 1.55 * (0.48 + 1.45 * waterCaustics(pSurf + uCamWorld));
    }
    if (max(max(col.r, col.g), col.b) < 1.0e-6) discard;
    fragColor = vec4(col, 1.0);
}
