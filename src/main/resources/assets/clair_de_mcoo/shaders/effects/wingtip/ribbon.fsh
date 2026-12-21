#version 330 core
in vec3 vCamRelPos;
in float vArcLen;
in float vSide;
in float vAge;
in float vIntensity;
in float vTipDist;
in float vSeed;
in float vHalfW;
in float vContrail;
in float vTailCap;

out vec4 fragColor;

uniform sampler2D uSceneDepth;
uniform sampler2D uFullDepth;
uniform sampler2D uSceneColor;
uniform sampler3D uVoxelTex;
uniform int uHasVoxelGrid;
uniform vec3 uCamMinusVoxelMin;
uniform ivec3 uVoxelSize;
uniform ivec3 uTexelBase;
uniform mat4 uInvProj;
uniform mat4 uInvView;
uniform vec2 uResolution;
uniform int uReverseZ;
uniform float uTime;
uniform float uIntensityScale;
uniform float uCloudBottomRelY;
uniform float uCloudTopRelY;
uniform vec2 uSkyPhase; // x = sunset, y = night
uniform int uHasSceneColor;
uniform vec3 uVaporColor;
uniform vec3 uCoreTint;

const ivec3 VOXEL_MASK = ivec3(255, 255, 255);

int sampleWorldVoxel(vec3 camRelPos) {
    if (uHasVoxelGrid == 0) {
        return 0;
    }
    ivec3 local = ivec3(floor(camRelPos + uCamMinusVoxelMin));
    if (any(lessThan(local, ivec3(0))) || any(greaterThanEqual(local, uVoxelSize))) {
        return 0;
    }
    ivec3 texel = (local + uTexelBase) & VOXEL_MASK;
    vec2 rg = texelFetch(uVoxelTex, texel, 0).rg;
    return int(floor(rg.r * 255.0 + 0.5)) + (int(floor(rg.g * 255.0 + 0.5)) << 8);
}

float effectiveSceneDist(vec2 screenUv, vec3 camOrigin) {
    vec2 ndcXY = screenUv * 2.0 - 1.0;
    float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
    float dOpaque = texture(uSceneDepth, screenUv).r;
    float opNdcZ = (uReverseZ != 0) ? (1.0 - dOpaque) * 2.0 - 1.0 : dOpaque * 2.0 - 1.0;
    vec4 opView = uInvProj * vec4(ndcXY, opNdcZ, 1.0);
    bool opSky = !(opView.w > 1.0e-6 && abs(dOpaque - farValue) > 1.0e-7);
    float tScene = opSky ? 1.0e9 : length(opView.xyz / opView.w);

    float dFull = texture(uFullDepth, screenUv).r;
    float fullNdcZ = (uReverseZ != 0) ? (1.0 - dFull) * 2.0 - 1.0 : dFull * 2.0 - 1.0;
    vec4 fullView = uInvProj * vec4(ndcXY, fullNdcZ, 1.0);
    bool fullSky = !(fullView.w > 1.0e-6 && abs(dFull - farValue) > 1.0e-7);
    if (!fullSky) {
        vec3 fullViewPos = fullView.xyz / fullView.w;
        float tFull = length(fullViewPos);
        if (tFull + 0.04 < tScene) {
            vec3 pFull = (uInvView * vec4(fullViewPos, 1.0)).xyz;
            int vCode = sampleWorldVoxel(pFull + normalize(pFull - camOrigin) * 0.04);
            // 玻璃/水（code 2..18）透视，第三人称玩家/实体（code < 2 || >= 20）严格遮挡！
            if (vCode < 2 || vCode >= 20) {
                tScene = tFull;
            }
        }
    }
    return tScene;
}

/**
 * 光影体积云层遮挡透射率（0 = 被云层完全遮挡，1 = 穿过晴空/云缝完全可见）：
 * 仅当视线从相机到目标点在三维空间中真正穿过光影云层 [uCloudBottomRelY, uCloudTopRelY] 时才介入，
 * 并结合场景画面 uSceneColor 判别该像素是否为云朵（蓝天/森林空隙保持 100% 透出）。
 */
float shaderCloudOcclusion(vec3 ro, vec3 rd, float tPoint, vec2 screenUv) {
    if (uHasSceneColor == 0) {
        return 1.0;
    }
    float slabLen = 0.0;
    if (abs(rd.y) < 1.0e-4) {
        if (ro.y >= uCloudBottomRelY && ro.y <= uCloudTopRelY) {
            slabLen = tPoint;
        }
    } else {
        float t0 = (uCloudBottomRelY - ro.y) / rd.y;
        float t1 = (uCloudTopRelY - ro.y) / rd.y;
        float tEnter = max(0.0, min(t0, t1));
        float tExit = min(tPoint, max(t0, t1));
        slabLen = max(0.0, tExit - tEnter);
    }
    if (slabLen <= 0.05) {
        return 1.0;
    }
    vec3 sc = texture(uSceneColor, screenUv).rgb;
    float luma = dot(sc, vec3(0.2126, 0.7152, 0.0722));
    float maxC = max(max(sc.r, sc.g), sc.b);
    float minC = min(min(sc.r, sc.g), sc.b);
    float sat = (maxC - minC) / max(maxC, 1.0e-4);
    float sunset = uSkyPhase.x;
    float night = uSkyPhase.y;

    float cloudCover;
    if (rd.y >= 0.0) {
        // 从云下仰望高空尾迹云：蓝天高蓝差（b - r > 0.12），云朵呈明亮中性/暖白
        float blueSky = smoothstep(0.04, 0.16, sc.b - sc.r);
        float brightEnough = smoothstep(mix(0.24, 0.08, night), mix(0.52, 0.22, night), luma);
        // 黄昏地平线附近天空本身偏暖金，仅仰角 > 8° 时保留强遮挡，避免误挡地平线霞光中的尾迹
        float horizonGuard = mix(1.0, smoothstep(0.04, 0.24, rd.y), sunset * 0.65);
        cloudCover = (1.0 - blueSky) * brightEnough * horizonGuard;
    } else {
        // 从云上俯看沉入云海的尾迹：云海呈明亮低饱和白/黄昏金云，地面森林偏绿偏暗
        float greenGround = smoothstep(0.02, 0.10, sc.g - max(sc.r, sc.b));
        float brightCloud = smoothstep(mix(0.40, 0.14, night), mix(0.68, 0.30, night), luma);
        float lowSat = mix(smoothstep(0.32, 0.12, sat), 1.0, sunset * 0.75);
        cloudCover = brightCloud * lowSat * (1.0 - greenGround);
    }
    return exp(-slabLen * 0.125 * clamp(cloudCover, 0.0, 1.0));
}

float hash21(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

float vnoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash21(i);
    float b = hash21(i + vec2(1.0, 0.0));
    float c = hash21(i + vec2(0.0, 1.0));
    float d = hash21(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float fbm3(vec2 p) {
    float v = 0.0;
    float amp = 0.54;
    for (int i = 0; i < 3; i++) {
        v += amp * vnoise(p);
        p = p * 2.05 + vec2(13.7, 7.3);
        amp *= 0.5;
    }
    return v;
}

float quintic(float x) {
    float t = clamp(x, 0.0, 1.0);
    return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
}

void main() {
    float age = clamp(vAge, 0.0, 1.0);
    float absSide = abs(vSide);
    if (absSide >= 1.0 || vTailCap <= 0.001) {
        discard;
    }

    // 高空有尾迹云时：扰流细丝在 age 0.04..0.16 柔滑消散，自然融入刚起雾的冰晶薄纱，零穿丝零断档！
    float handoff = (vContrail > 0.01) ? (1.0 - smoothstep(0.04, 0.16, age)) : 1.0;
    if (handoff <= 0.002) {
        discard;
    }

    vec2 screenUv = gl_FragCoord.xy / uResolution;
    vec3 camOrigin = (uInvView * vec4(0.0, 0.0, 0.0, 1.0)).xyz;
    float tScene = effectiveSceneDist(screenUv, camOrigin);
    float tFrag = length(vCamRelPos - camOrigin);
    if (tFrag > tScene + 0.01) {
        discard;
    }
    float depthSoft = smoothstep(0.0, 0.30 + vHalfW * 0.50, tScene - tFrag);
    vec3 rayDir = (vCamRelPos - camOrigin) / max(tFrag, 1.0e-4);
    float cloudVis = shaderCloudOcclusion(camOrigin, rayDir, tFrag, screenUv);
    if (cloudVis < 0.005) {
        discard;
    }

    float spiralOffset = sin(vArcLen * 1.50 - uTime * 3.2 + vSeed) * (0.08 + 0.14 * age);
    float coreDist = abs(vSide - spiralOffset);
    float stream = fbm3(vec2(vArcLen * 0.20 - uTime * 0.26 + vSeed, vSide * 4.4 + vSeed * 0.37));
    float fine = vnoise(vec2(vArcLen * 0.62 - uTime * 0.16 + vSeed * 1.9, vSide * 7.8));
    float wispField = stream * 0.72 + fine * 0.28;

    float rem = 1.0 - age;
    float fadeCurve = quintic(rem) * (0.35 + 0.65 * rem);
    float evapRadius = mix(1.0, 0.38, smoothstep(0.30, 1.0, age));
    float rNorm = absSide / max(evapRadius, 0.1);

    float coreSharp = mix(14.0, 4.0, pow(age, 0.62));
    float core = exp(-coreDist * coreDist * coreSharp)
            * mix(1.0, 0.25 + 0.75 * stream, smoothstep(0.20, 0.85, age));
    float sheath = smoothstep(1.0, 0.04, rNorm)
            * smoothstep(0.14 + 0.62 * pow(age, 1.10), 0.88, wispField + 0.34 * rem);

    float headFade = smoothstep(0.0, 0.42, vTipDist);
    float tailSafe = quintic(vTailCap);
    float density = (core * 0.86 + sheath * 0.64) * fadeCurve * handoff * headFade * tailSafe
            * vIntensity * uIntensityScale;

    float alpha = clamp(density * 0.78, 0.0, 0.88) * depthSoft * cloudVis;
    if (alpha < 0.002) {
        discard;
    }
    vec3 col = mix(uVaporColor, uCoreTint, clamp(core * 0.85 + 0.12, 0.0, 1.0));
    col *= (0.93 + 0.12 * stream);
    fragColor = vec4(col, alpha);
}
