#version 330 core
in vec3 vCamRelPos;
flat in vec4 vP0R0;
flat in vec4 vP1R1;
flat in vec4 vN0Age0;
flat in vec4 vN1Age1;
flat in vec4 vMeta;
flat in vec3 vExtra;
flat in vec4 vColorMode;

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
uniform vec2 uSkyPhase;
uniform int uHasSceneColor;
uniform vec3 uCamWorldPos;
uniform vec3 uSunDir;
uniform vec3 uSunColor;
uniform vec3 uShadowColor;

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
            if (vCode < 2 || vCode >= 20) {
                tScene = tFull;
            }
        }
    }
    return tScene;
}

/** 与 Pass 1 同口径的光影体积云层遮挡估算：云层挡住尾迹，云缝蓝天完整透出。 */
float estimateCloudCover(vec3 rd, vec2 screenUv) {
    if (uHasSceneColor == 0) {
        return 0.0;
    }
    vec3 sc = texture(uSceneColor, screenUv).rgb;
    float luma = dot(sc, vec3(0.2126, 0.7152, 0.0722));
    float maxC = max(max(sc.r, sc.g), sc.b);
    float minC = min(min(sc.r, sc.g), sc.b);
    float sat = (maxC - minC) / max(maxC, 1.0e-4);
    float sunset = uSkyPhase.x;
    float night = uSkyPhase.y;
    if (rd.y >= 0.0) {
        float blueSky = smoothstep(0.04, 0.16, sc.b - sc.r);
        float brightEnough = smoothstep(mix(0.24, 0.08, night), mix(0.52, 0.22, night), luma);
        float horizonGuard = mix(1.0, smoothstep(0.04, 0.24, rd.y), sunset * 0.65);
        return clamp((1.0 - blueSky) * brightEnough * horizonGuard, 0.0, 1.0);
    } else {
        float greenGround = smoothstep(0.02, 0.10, sc.g - max(sc.r, sc.b));
        float brightCloud = smoothstep(mix(0.40, 0.14, night), mix(0.68, 0.30, night), luma);
        float lowSat = mix(smoothstep(0.32, 0.12, sat), 1.0, sunset * 0.75);
        return clamp(brightCloud * lowSat * (1.0 - greenGround), 0.0, 1.0);
    }
}

float cloudSlabLength(vec3 ro, vec3 rd, float tPoint) {
    if (abs(rd.y) < 1.0e-4) {
        return (ro.y >= uCloudBottomRelY && ro.y <= uCloudTopRelY) ? tPoint : 0.0;
    }
    float t0 = (uCloudBottomRelY - ro.y) / rd.y;
    float t1 = (uCloudTopRelY - ro.y) / rd.y;
    float tEnter = max(0.0, min(t0, t1));
    float tExit = min(tPoint, max(t0, t1));
    return max(0.0, tExit - tEnter);
}

float quintic(float x) {
    float t = clamp(x, 0.0, 1.0);
    return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
}

float hash31(vec3 p) {
    p = fract(p * vec3(0.1031, 0.1030, 0.0973));
    p += dot(p, p.yxz + 33.33);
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

/** 3 阶平滑 3D 积云 FBM（柔软自然蓬松，绝不出现生硬块面）。 */
float cloudFbm3D(vec3 p) {
    float v = 0.0;
    float amp = 0.56;
    float norm = 0.0;
    for (int i = 0; i < 3; i++) {
        float n = noise3D(p);
        // 柔化 Billow：既有圆润蓬松云包，又保留光影体积云的绵软边缘
        float puff = mix(n, 1.0 - abs(n * 2.0 - 1.0), 0.55);
        v += amp * puff;
        norm += amp;
        p = p * 2.08 + vec3(17.1, -11.3, 9.7);
        amp *= 0.48;
    }
    return v / norm;
}

float cloudShadowSample(vec3 p) {
    float n0 = noise3D(p);
    float n1 = noise3D(p * 2.08 + vec3(17.1, -11.3, 9.7));
    return n0 * 0.65 + n1 * 0.35;
}

float hgPhase(float cosTheta, float g) {
    float g2 = g * g;
    float denom = max(1.0 + g2 - 2.0 * g * cosTheta, 0.08);
    return (1.0 - g2) / (4.0 * 3.1415926 * pow(denom, 1.5));
}

void main() {
    vec3 P0 = vP0R0.xyz;
    float R0 = vP0R0.w;
    vec3 P1 = vP1R1.xyz;
    float R1 = vP1R1.w;
    vec3 N0 = vN0Age0.xyz;
    float age0 = vN0Age0.w;
    vec3 N1 = vN1Age1.xyz;
    float age1 = vN1Age1.w;
    float contrailAmt = vMeta.z;
    float tailCap = vMeta.w;
    float smokeMode = vColorMode.a;
    if ((smokeMode < 0.5 && max(age0,age1)<0.05) || contrailAmt <= 0.005 || tailCap <= 0.001) {
        discard;
    }

    vec2 screenUv = gl_FragCoord.xy / uResolution;
    vec3 camOrigin = (uInvView * vec4(0.0, 0.0, 0.0, 1.0)).xyz;
    float tScene = effectiveSceneDist(screenUv, camOrigin);

    vec3 rd = normalize(vCamRelPos - camOrigin);
    vec3 ro = camOrigin;

    // ---- 1) 零重叠角平分端面裁剪 ----
    float tEnter = 0.0;
    float tExit = tScene;

    float d0 = dot(ro - P0, N0);
    float v0 = dot(rd, N0);
    if (abs(v0) < 1.0e-6) {
        if (d0 < 0.0) {
            discard;
        }
    } else {
        float tPlane0 = -d0 / v0;
        if (v0 > 0.0) {
            tEnter = max(tEnter, tPlane0);
        } else {
            tExit = min(tExit, tPlane0);
        }
    }

    float d1 = dot(ro - P1, N1);
    float v1 = dot(rd, N1);
    if (abs(v1) < 1.0e-6) {
        if (d1 > 0.0) {
            discard;
        }
    } else {
        float tPlane1 = -d1 / v1;
        if (v1 > 0.0) {
            tExit = min(tExit, tPlane1);
        } else {
            tEnter = max(tEnter, tPlane1);
        }
    }
    if (tExit <= tEnter + 1.0e-3) {
        discard;
    }

    // ---- 2) 宽松外接圆柱求交（留足 1.50 倍空间让云团自由鼓包，彻底告别直管边界！）----
    vec3 segVec = P1 - P0;
    float segLen = max(length(segVec), 1.0e-4);
    vec3 axis = segVec / segLen;
    float rBound = max(R0, R1) * 1.50;

    vec3 oc = ro - P0;
    vec3 rdPerp = rd - axis * dot(rd, axis);
    vec3 ocPerp = oc - axis * dot(oc, axis);
    float a = dot(rdPerp, rdPerp);
    float b = dot(ocPerp, rdPerp);
    float c = dot(ocPerp, ocPerp) - rBound * rBound;

    if (a > 1.0e-7) {
        float disc = b * b - a * c;
        if (disc <= 0.0) {
            discard;
        }
        float sq = sqrt(disc);
        float tCyl0 = (-b - sq) / a;
        float tCyl1 = (-b + sq) / a;
        tEnter = max(tEnter, tCyl0);
        tExit = min(tExit, tCyl1);
    } else if (c > 0.0) {
        discard;
    }
    if (tExit <= tEnter + 1.0e-3) {
        discard;
    }

    // ---- 3) 4~14 步 IGN 抖动 Complementary 风格蓬松 3D 体积云光线步进 ----
    float ign = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
    int STEPS = int(clamp(ceil((tExit-tEnter)*1.25), 4.0, 14.0));
    float dt = (tExit - tEnter) / float(STEPS);

    float cosSun = dot(rd, uSunDir);
    float phaseBoost = 0.90 + 0.30 * clamp(hgPhase(cosSun, 0.45) * 1.8, 0.0, 1.0);
    vec3 windDrift = vec3(uTime * 0.18, uTime * 0.02, uTime * 0.12);
    vec3 seedOffset = vec3(vExtra.x * 1.7, vExtra.x * 0.9, vExtra.x * 2.3);
    float pixelCloudCover = estimateCloudCover(rd, screenUv);

    vec3 accumLight = vec3(0.0);
    float transmittance = 1.0;

    for (int k = 0; k < STEPS; k++) {
        float t = mix(tEnter, tExit, (float(k) + ign) / float(STEPS));
        vec3 pCam = ro + rd * t;
        vec3 rel = pCam - P0;
        float s = clamp(dot(rel, axis) / segLen, 0.0, 1.0);
        float localR = mix(R0, R1, s);
        vec3 radialVec = rel - axis * (s * segLen);
        float rDist = length(radialVec);
        float rNorm = rDist / max(localR, 0.05);
        if (rNorm >= 1.48) {
            continue;
        }

        float age = mix(age0, age1, s);
        float growIn;
        if (smokeMode > 0.5) {
            // 飞机表演拉烟：机尾喷口后方即时凝结成浓密烟柱，仅留极短柔化避免穿模硬切
            growIn = smoothstep(0.0, 0.012, age);
        } else {
            // 真实高空凝结尾迹云三阶段物理：
            // ① 延迟成核起雾（age 0.05..0.36）：先以极淡半透冰晶薄纱在机尾后方逐渐析出，绝不瞬间变浓成实心白管！
            float rawGrow = smoothstep(0.05, 0.36, age);
            growIn = rawGrow * rawGrow * (1.45 - 0.45 * rawGrow);
        }
        if (growIn <= 0.001) {
            continue;
        }

        float localIntensity = mix(vExtra.y, vExtra.z, s);
        vec3 pWorld = pCam + uCamWorldPos;

        // ★ 三尺度 3D 体积云雕塑：
        // 1) 宏尺度云团（~7~9 格大鼓包）直接扭曲 rNorm，把直管彻底变成起伏蓬松的 3D 积云团！
        vec3 macroCoord = pWorld * vec3(0.11, 0.14, 0.11) - windDrift * 0.55 + seedOffset;
        float macroPuff = cloudFbm3D(macroCoord);
        // 2) 中尺度翻涌云涡（~2.8 格）+ 3) 细尺度绵软雾丝（~1.1 格）
        vec3 detailCoord = pWorld * vec3(0.24, 0.30, 0.24) + vec3(macroPuff * 1.35) - windDrift + seedOffset * 1.3;
        float midCloud = tEnter<12.0 ? cloudShadowSample(detailCoord) : cloudFbm3D(detailCoord);
        float fineMist = noise3D(pWorld * 0.58 - windDrift * 1.3 + seedOffset * 0.7);

        // 域扭曲半径：鼓包处向外膨胀 +48%，凹谷处向内雕琢 -42%，彻底消灭“一根香肠”感！
        float puffWarp = (macroPuff - 0.46) * 0.82 + (midCloud - 0.50) * 0.36;
        float rWarped = rNorm - puffWarp;
        if (rWarped >= 1.0) {
            continue;
        }

        // 绵软如真实云雾的二次方柔边衰减（贴脸看是蓬松薄雾，不是硬壳管子！）
        float softProfile = smoothstep(1.0, 0.0, rWarped);
        softProfile = softProfile * softProfile * (1.35 - 0.35 * softProfile);

        float rem = clamp(1.0 - age, 0.0, 1.0);
        float tailFade = quintic(rem) * quintic(tailCap);
        float cloudMatter = macroPuff * 0.45 + midCloud * 0.40 + fineMist * 0.15;
        float erodeLow = 0.22 + 0.42 * pow(age, 1.05);
        float carved = smoothstep(erodeLow, 0.92, cloudMatter + 0.26 * softProfile * rem);

        float density = softProfile * carved * growIn * tailFade * contrailAmt * localIntensity * uIntensityScale;
        if (density < 0.003) {
            continue;
        }

        // 与玩家 / 机身 / 山体的柔和深度羽化 + 光影体积云层遮挡透射（穿入云海时平滑隐没！）
        float depthSoft = smoothstep(0.0, 0.35 + localR * 0.35, tScene - t);
        float cloudVis = (pixelCloudCover > 0.005)
                ? exp(-cloudSlabLength(ro, rd, t) * 0.125 * pixelCloudCover)
                : 1.0;
        // 真实高空冰晶卷云光学密度：轻盈透光、柔和蓬松；飞机表演拉烟密度更高、更浓郁醒目
        float opticalGain = mix(0.48, 1.48, smokeMode);
        float sigma = density * opticalGain * depthSoft * cloudVis;

        // ---- 真 3D 太阳方向自阴影 + 柔和顶部天空散射 ----
        float shadowStep = max(1.1, localR * 0.65);
        vec3 pSunCam = pCam + uSunDir * shadowStep;
        vec3 sunRel = pSunCam - P0;
        float sunS = clamp(dot(sunRel, axis) / segLen, 0.0, 1.0);
        float sunRNorm = length(sunRel - axis * (sunS * segLen)) / max(mix(R0, R1, sunS), 0.05);
        float sunMacro = tEnter<12.0 ? macroPuff :
                cloudShadowSample(macroCoord + uSunDir * (shadowStep * 0.12));
        float sunBase = smoothstep(1.15, 0.05, sunRNorm - (sunMacro - 0.46) * 0.65);
        float shadowOcc = sunBase * smoothstep(erodeLow, 0.90, sunMacro + 0.22 * rem) * contrailAmt;

        float sunTrans = exp(-shadowOcc * 1.25);
        float upLift = clamp(0.5 + 0.5 * (radialVec.y / max(localR, 0.1)), 0.0, 1.0);
        // 云团外缘薄雾轻微透光（Powder / Silver-Lining 绵软质感）
        float edgeAiry = 0.18 * (1.0 - softProfile);
        float lightAmt = clamp(sunTrans * 0.58 + upLift * 0.36 + edgeAiry, 0.0, 1.0);

        vec3 baseCol = mix(uShadowColor, uSunColor * phaseBoost, lightAmt);
        // 表演拉烟略提暗部散射，让彩色烟柱在强日光与阴影面下都保持饱满立体色泽
        vec3 smokeCol = mix(max(uShadowColor, vec3(0.48)), uSunColor * phaseBoost * 1.06, lightAmt) * vColorMode.rgb;
        vec3 litCol = min(mix(baseCol, smokeCol, smokeMode), vec3(1.15));

        float stepAlpha = 1.0 - exp(-sigma * dt);
        accumLight += transmittance * stepAlpha * litCol;
        transmittance *= (1.0 - stepAlpha);
        if (transmittance < 0.02) {
            break;
        }
    }

    float finalAlpha = 1.0 - transmittance;
    if (finalAlpha < 0.002) {
        discard;
    }
    // 高空冰晶卷云保持 0.78 柔透上限；飞机表演拉烟允许 0.92 浓密烟柱
    float maxAlpha = mix(0.78, 0.92, smokeMode);
    fragColor = vec4(accumLight * min(1.0, maxAlpha / finalAlpha), min(finalAlpha, maxAlpha));
}
