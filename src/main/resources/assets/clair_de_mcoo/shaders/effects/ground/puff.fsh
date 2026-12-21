#version 330 core

in vec3 vCenter;
in vec4 vColor;
in float vRadius;
in float vAgeNorm;
in float vSeed;
in float vSpin;
in float vIsDust;
in float vBlockLight;
flat in int vLightMask;
flat in int vBeamMask;
flat in vec3 vSpan;
layout(location = 0) out vec4 fragColor;

uniform sampler2D uFullDepth;
uniform mat4 uInvProj;
uniform mat4 uInvView;
uniform vec2 uResolution;
uniform int uReverseZ;
uniform float uAmbient;
uniform vec3 uFogColor;
// 实时联动：尾灯/刹车灯/转向灯/大灯/航行灯（最多 16 颗）+ 探照灯/车灯光束（最多 8 束）
uniform int uPointCount;
uniform vec4 uPointPos[16];   // xyz=camRel pos, w=range
uniform vec4 uPointCol[16];   // rgb=color*intensity, w=directionalFlag
uniform vec4 uPointAxis[16];  // xyz=unit axis
uniform int uBeamCount;
uniform vec4 uBeamApex[8];    // xyz=camRel apex, w=tanHalf
uniform vec4 uBeamAxis[8];    // xyz=unit axis, w=coneLen
uniform vec4 uBeamCol[8];     // rgb=color*brightness, w=axialStart

float hash31(vec3 p) {
    p = fract(p * 0.1031);
    p += dot(p, p.yzx + 33.33);
    return fract((p.x + p.y) * p.z);
}

float noise3D(vec3 p) {
    vec3 i = floor(p);
    vec3 f = fract(p);
    vec3 u = f * f * (3.0 - 2.0 * f);
    float n000 = hash31(i + vec3(0.0, 0.0, 0.0));
    float n100 = hash31(i + vec3(1.0, 0.0, 0.0));
    float n010 = hash31(i + vec3(0.0, 1.0, 0.0));
    float n110 = hash31(i + vec3(1.0, 1.0, 0.0));
    float n001 = hash31(i + vec3(0.0, 0.0, 1.0));
    float n101 = hash31(i + vec3(1.0, 0.0, 1.0));
    float n011 = hash31(i + vec3(0.0, 1.0, 1.0));
    float n111 = hash31(i + vec3(1.0, 1.0, 1.0));
    float nx00 = mix(n000, n100, u.x);
    float nx10 = mix(n010, n110, u.x);
    float nx01 = mix(n001, n101, u.x);
    float nx11 = mix(n011, n111, u.x);
    float nxy0 = mix(nx00, nx10, u.y);
    float nxy1 = mix(nx01, nx11, u.y);
    return mix(nxy0, nxy1, u.z);
}

// 轻量 2 阶烟团局部 3D FBM（半分辨率 FBO + 4 步步进，极速丝滑）
float fbm3D(vec3 p) {
    float v = 0.62 * noise3D(p);
    v += 0.38 * noise3D(p * 2.13 + vec3(13.1, 7.7, 5.3));
    return v;
}

// 1. 点光源（尾灯/刹车灯/转向灯/跑道灯）与发光 Block Display 光晕在烟尘中产生的体积散射
vec3 evalPointScatter(vec3 pCamRel, vec3 rayDir) {
    vec3 scatter = vec3(0.0);
    for (int i = 0; i < 16; i++) {
        if (i >= uPointCount) break;
        if ((vLightMask & (1 << i)) == 0) continue;
        vec3 toP = pCamRel - uPointPos[i].xyz;
        float d2 = dot(toP, toP);
        float maxR = uPointPos[i].w;
        if (d2 > maxR * maxR) continue;
        float d = sqrt(max(d2, 1.0e-5));
        vec3 dirFromLight = toP / d;
        // Vehicle lenses only illuminate the outward hemisphere.
        bool lens = uPointCol[i].w > 1.5;
        float mu = dot(uPointAxis[i].xyz, dirFromLight);
        float dirWeight = lens ? smoothstep(0.0, 0.73, mu)
                : (uPointCol[i].w > 0.5 ? smoothstep(-0.24, 0.55, mu) : 1.0);
        float rangeFade = 1.0 - smoothstep(maxR * 0.30, maxR, d);
        float atten = 1.0 / (1.0 + (lens ? 2.8 : 0.55) * d2);
        // Scattered light travels toward the eye, opposite the camera ray.
        float g = mix(0.33, 0.46, vIsDust);
        float q = 1.0 + g*g - 2.0*g*dot(dirFromLight, -rayDir);
        float phase = (1.0 - g*g) * inversesqrt(q) / q;
        scatter += uPointCol[i].rgb * (atten * rangeFade * dirWeight * phase * 0.78);
    }
    // 保色软肩压缩：绝不把红尾灯冲白成“核弹白球”！
    float maxP = max(scatter.r, max(scatter.g, scatter.b));
    if (maxP > 1.0e-4) {
        scatter *= (0.72 * (maxP / (0.75 + maxP))) / maxP;
    }
    return scatter;
}

// 2. 探照灯 / 汽车大灯 / 飞机着陆灯体积光锥在烟雾 3D 步进采样点上的真实丁达尔切割散射！
vec3 evalBeamScatter(vec3 pCamRel, vec3 rayDir) {
    vec3 scatter = vec3(0.0);
    for (int j = 0; j < 8; j++) {
        if (j >= uBeamCount) break;
        if ((vBeamMask & (1 << j)) == 0) continue;
        vec3 rel = pCamRel - uBeamApex[j].xyz;
        vec3 axis = uBeamAxis[j].xyz;
        float axial = dot(rel, axis);
        float axialStart = uBeamCol[j].w;
        float coneLen = uBeamAxis[j].w;
        if (axial < axialStart || axial > coneLen) continue;
        vec3 perp = rel - axis * axial;
        float coneR = max(uBeamApex[j].w * axial, 0.16);
        float rNorm = length(perp) / coneR;
        if (rNorm >= 1.15) continue;
        float radial = 1.0 - smoothstep(0.35, 1.15, rNorm);
        float u = clamp((axial - axialStart) / max(coneLen - axialStart, 1.0), 0.0, 1.0);
        float falloff = pow(1.0 - u, 1.35) / (1.0 + 0.004 * axial * axial);
        // 前向丁达尔散射相函数（柔和照亮光柱穿过烟雾的区域，绝不过曝冲白）
        float cosT = dot(axis, -rayDir);
        float hg = 0.55 + 0.65 * pow(max(0.0, cosT * 0.5 + 0.5), 2.4);
        scatter += uBeamCol[j].rgb * (radial * falloff * hg * 0.42);
    }
    float maxB = max(scatter.r, max(scatter.g, scatter.b));
    if (maxB > 1.0e-4) {
        scatter *= (0.58 * (maxB / (0.70 + maxB))) / maxB;
    }
    return scatter;
}

void main() {
    vec2 screenUv = gl_FragCoord.xy / uResolution;
    vec2 ndcXY = screenUv * 2.0 - 1.0;

    vec3 camOrigin = (uInvView * vec4(0.0, 0.0, 0.0, 1.0)).xyz;
    vec4 farView = uInvProj * vec4(ndcXY, 1.0, 1.0);
    vec3 rayViewDir = farView.xyz / max(farView.w, 1.0e-8);
    vec3 rayDir = normalize((uInvView * vec4(rayViewDir, 0.0)).xyz);

    float dFull = texture(uFullDepth, screenUv).r;
    float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
    float tScene = 1.0e6;
    if (abs(dFull - farValue) > 1.0e-7) {
        float ndcZ = (uReverseZ != 0) ? (1.0 - dFull) * 2.0 - 1.0 : dFull * 2.0 - 1.0;
        vec4 viewPos = uInvProj * vec4(ndcXY, ndcZ, 1.0);
        if (viewPos.w > 1.0e-6) {
            tScene = length(viewPos.xyz / viewPos.w);
        }
    }

    // The wake rolls upward as the plume detaches from the tire.
    float rise = smoothstep(0.0, 0.32, vAgeNorm);
    float yScale = mix(0.78 + 0.36 * rise, 0.61 + 0.34 * rise, vIsDust);
    vec3 eScale = vec3(1.10, yScale, 1.10) * max(vRadius, 0.05);
    vec3 invScale = 1.0 / eScale;
    vec3 ocS = (camOrigin - vCenter) * invScale;
    vec3 rdS = rayDir * invScale;
    // Stretch only along this wheel's path. The same transform is applied
    // to the view ray and density samples, including end-on views.
    vec3 span = vSpan * invScale;
    float halfLength = length(span);
    vec3 along = span / max(halfLength, 1e-5);
    vec3 shrink = along * (halfLength / (1.0 + halfLength));
    ocS -= shrink * dot(ocS, along);
    rdS -= shrink * dot(rdS, along);
    float a = dot(rdS, rdS);
    float b = dot(ocS, rdS);
    float c = dot(ocS, ocS) - 1.0;
    float disc = b * b - a * c;
    if (disc <= 0.0) {
        discard;
    }
    float sq = sqrt(disc);
    float tEnter = max((-b - sq) / a, 0.05);
    float tExit = min((-b + sq) / a, tScene);
    if (tExit <= tEnter + 1.0e-4) {
        discard;
    }

    float ign = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
    int steps = (length(vCenter) > 55.0 || vAgeNorm > 0.68) ? 2 : 4;
    float dt = (tExit - tEnter) / float(steps);
    // 抬高侵蚀阈值，让每一团烟都有清晰的卷曲絮状空隙与纹理层次，绝不糊成实心蛋！
    float erosion = 0.32 + 0.45 * smoothstep(0.04, 1.0, vAgeNorm);

    float baseLight = mix(0.43, 1.04, uAmbient) + vBlockLight * (0.28 * (1.0 - 0.75 * uAmbient));
    vec3 baseTop = vColor.rgb * (1.04 * baseLight);
    vec3 baseBot = vColor.rgb * (0.58 * baseLight);
    baseTop = mix(baseTop, max(baseTop, uFogColor * 0.65), 0.10 * (1.0 - uAmbient));
    baseBot = mix(baseBot, max(baseBot, uFogColor * 0.45), 0.14 * (1.0 - uAmbient));

    float transmittance = 1.0;
    vec3 scattered = vec3(0.0);
    // Advect noise with each puff. Scaling absolute world coordinates caused crawling.
    vec3 drift = vec3(vSpin, -1.65, -vSpin) * vAgeNorm;
    vec3 seedOff = vec3(vSeed * 1.13, vSeed * 0.71, vSeed * 1.49);
    float freq = 1.66 / max(0.55, pow(vRadius, 0.34));

    for (int i = 0; i < 4; i++) {
        if (i >= steps) break;
        float t = tEnter + (float(i) + ign) * dt;
        vec3 p = camOrigin + rayDir * t;
        vec3 local = ocS + rdS * t;
        float r2 = dot(local, local);
        if (r2 >= 1.0) {
            continue;
        }
        float radial = pow(1.0 - r2, 1.35);
        vec3 pNoise = (p - vCenter) * freq + drift + seedOff;
        pNoise.xz += local.y * vec2(vSpin, -vSpin) * rise * 0.65;
        float w = noise3D(pNoise * 0.65) - 0.5;
        float n = fbm3D(pNoise + vec3(w * 1.5, -w * 1.1, w * 1.3));

        float cloud = smoothstep(erosion, min(0.98, erosion + 0.32), n + radial * 0.14);
        cloud = max(cloud, 0.45 * (1.0 - smoothstep(0.03, 0.24, vAgeNorm)));
        float softWall = smoothstep(0.0, 0.24, tScene - t);
        float sigma = cloud * radial * softWall * vColor.a * (1.42 / max(0.46, vRadius));
        if (sigma <= 1.0e-4) {
            continue;
        }

        // 内部体积自阴影：浓核略暗、迎光边缘略亮，彻底凸显翻滚云团的 3D 凹凸纹理！
        float heightFactor = clamp(local.y * 0.52 + 0.48 + (n - 0.5) * 0.55, 0.0, 1.0);
        float internalShade = mix(1.09, 0.82, cloud * 0.62);
        vec3 sampleCol = mix(baseBot, baseTop, heightFactor) * internalShade;
        if (vBeamMask != 0) {
            sampleCol += vColor.rgb * evalBeamScatter(p, rayDir);
        }
        // Bound ambient radiance first. Local in-scatter adds light without
        // multiplying the material color or changing the extinction coefficient.
        sampleCol = sampleCol / (1.0 + 0.34 * sampleCol);
        if (vLightMask != 0) {
            sampleCol += evalPointScatter(p, rayDir);
        }
        float stepTrans = exp(-sigma * dt);
        scattered += transmittance * sampleCol * (1.0 - stepTrans);
        transmittance *= stepTrans;
        if (transmittance < 0.08) {
            break;
        }
    }

    float rawAlpha = 1.0 - transmittance;
    float outAlpha = clamp(rawAlpha, 0.0, 0.52);
    if (outAlpha < 0.004) {
        discard;
    }
    // 严格保持预乘 Alpha 合法（RGB <= outAlpha * 0.90），多层叠加绝不会越叠越亮发光！
    if (rawAlpha > 1.0e-4) {
        scattered *= (outAlpha / rawAlpha);
    }
    scattered = min(scattered, vec3(outAlpha * 0.90));
    fragColor = vec4(scattered, outAlpha);
}
