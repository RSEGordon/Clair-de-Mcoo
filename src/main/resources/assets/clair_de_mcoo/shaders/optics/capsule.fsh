#version 330 core

flat in int vIndex;
layout(location = 0) out vec4 fragColor;

uniform sampler2D uSegData;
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
uniform float uWaterScatterBoost;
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

float waterCausticCurtain(vec3 worldPos) {
    vec2 p = worldPos.xz * 0.55;
    float t = uTime * 0.85;
    float a = sin(p.x * 1.7 + sin(p.y * 1.3 + t) * 1.4 + t * 0.9);
    float b = sin(p.y * 1.9 - sin(p.x * 1.1 - t * 0.7) * 1.2 - t * 1.1);
    float c = sin((p.x + p.y) * 1.35 + t * 0.6
            + sin(p.x * 0.8 - p.y * 0.9 + t) * 1.1);
    float curtain = 0.5 + 0.5 * (0.48 * a + 0.32 * b + 0.20 * c);
    return clamp(0.78 + 0.57 * smoothstep(0.15, 0.95, curtain), 0.78, 1.35);
}

// Intersect the current view interval with o + t*d >= 0.
bool clipPlane(float o, float d, inout float tMin, inout float tMax) {
    if (abs(d) < 1.0e-8) return o >= 0.0;
    float t = -o / d;
    if (d > 0.0) tMin = max(tMin, t);
    else tMax = min(tMax, t);
    return tMin <= tMax;
}

void main() {
    int base = vIndex * 4;
    ivec2 tc = ivec2(base & 255, base >> 8);
    vec4 t0 = texelFetch(uSegData, tc, 0);
    vec4 t1 = texelFetch(uSegData, tc + ivec2(1, 0), 0);
    vec4 t2 = texelFetch(uSegData, tc + ivec2(2, 0), 0);
    vec4 t3 = texelFetch(uSegData, tc + ivec2(3, 0), 0);
    vec3 p0 = t0.xyz;
    float r0 = t0.w;
    vec3 p1 = t1.xyz;
    float r1 = t1.w;
    vec3 color = t2.rgb;
    float energy = t2.a;
    float axialStart = t3.x;
    float axialEnd = t3.y;
    int flags = int(floor(t3.z + 0.5));
    float waterDepthStart = t3.w;
    bool inWater = (flags & 1) != 0;
    bool inGlass = (flags & 2) != 0;
    bool freeStart = (flags & 4) != 0;
    bool freeEnd = (flags & 8) != 0;

    // ---- exact Euclidean scene depth (same glass/player fix as cone pass) ----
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
            }
        }
    }
    vec4 farView = uInvProj * vec4(ndcXY, 1.0, 1.0);
    vec3 rayViewDir = farView.xyz / max(farView.w, 1.0e-8);
    vec3 rayDir = normalize((uInvView * vec4(rayViewDir, 0.0)).xyz);

    // Clip to the tapered segment in local coordinates. A closest-point window
    // is ill-conditioned along the axis and can drop half of the visible chord.
    vec3 segVec = p1 - p0;
    float segLen = length(segVec);
    if (segLen <= 1.0e-5) discard;
    vec3 segDir = segVec / segLen;
    vec3 up = abs(segDir.y) < 0.9 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
    vec3 su = normalize(cross(segDir, up));
    vec3 sv = cross(segDir, su);
    vec3 rel = camOrigin - p0;
    vec3 roL = vec3(dot(rel, su), dot(rel, sv), dot(rel, segDir));
    vec3 rdL = vec3(dot(rayDir, su), dot(rayDir, sv), dot(rayDir, segDir));
    float tEnter = 0.0;
    float tExit = min(tScene, 1.0e6);
    if (!clipPlane(roL.z, rdL.z, tEnter, tExit)) discard;
    if (!clipPlane(segLen - roL.z, -rdL.z, tEnter, tExit)) discard;
    // |x(t)| and |y(t)| must both be inside 1.44 times the local radius.
    float slope = (r1 - r0) / segLen;
    float width = 1.44 * (r0 + slope * roL.z);
    float growth = 1.44 * slope * rdL.z;
    if (!clipPlane(width + roL.x, growth + rdL.x, tEnter, tExit)) discard;
    if (!clipPlane(width - roL.x, growth - rdL.x, tEnter, tExit)) discard;
    if (!clipPlane(width + roL.y, growth + rdL.y, tEnter, tExit)) discard;
    if (!clipPlane(width - roL.y, growth - rdL.y, tEnter, tExit)) discard;
    if (tExit <= tEnter + 1.0e-5) discard;

    // Stable midpoints keep adjacent sky pixels on the same sampling pattern.
    float winLen = tExit - tEnter;
    int steps = (winLen < 1.8) ? 4 : 8;
    float dt = winLen / float(steps);
    // Tint is constant along a segment. Only extinction/caustics vary per sample.
    if (inGlass) color = mix(color, color * vec3(0.88, 0.97, 1.05), 0.25);
    if (inWater) color = mix(color, color * vec3(0.62, 0.94, 1.00), 0.42);
    float accum = 0.0;
    for (int i = 0; i < 8; i++) {
        if (i >= steps) {
            break;
        }
        float t = tEnter + (float(i) + 0.5) * dt;
        vec3 local = roL + rdL * t;
        float s = clamp(local.z / segLen, 0.0, 1.0);
        float r = mix(r0, r1, s);
        float dNorm = length(local.xy) / max(r, 1.0e-4);
        float edgeFade = 1.0 - smoothstep(0.55, 1.44, dNorm);
        if (edgeFade <= 0.0) {
            continue;
        }
        float kernel = exp(-2.2 * dNorm * dNorm) * edgeFade;
        float feather = 1.0;
        if (freeStart) {
            feather *= smoothstep(0.0, max(0.15, r0 * 0.5), s * segLen);
        }
        if (freeEnd) {
            feather *= smoothstep(0.0, max(1.5, r1 * 1.8), (1.0 - s) * segLen);
        }
        float axial = clamp(mix(axialStart, axialEnd, s), 0.0, 1.0);
        float axialFalloff = pow(max(0.0, 1.0 - axial), 1.55)
                * smoothstep(0.0, 0.025, axial);
        if ((flags & 16) != 0)
            axialFalloff = (1.0 - smoothstep(0.72, 1.0, axial)) / (1.0 + 3.0*axial*axial);
        float depthSoft = smoothstep(0.0, 0.35, tScene - t);
        float contribution = kernel * feather * axialFalloff * depthSoft;
        if (inWater) {
            vec3 p = camOrigin + rayDir * t;
            float waterDepth = waterDepthStart + s * segLen;
            float waterExtinction = exp(-0.032 * waterDepth);
            contribution *= waterExtinction * waterCausticCurtain(p + uCamWorld)
                    * uWaterScatterBoost;
        }
        accum += contribution;
    }
    vec3 result = color * (energy * accum * dt);
    if (max(max(result.r, result.g), result.b) < 1.0e-6) discard;
    fragColor = vec4(result, 1.0);
}
