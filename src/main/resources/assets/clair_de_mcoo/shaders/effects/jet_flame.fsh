#version 330 core
in vec3 vCamRelPos;
out vec4 fragColor;

uniform sampler2D uSceneDepth;
uniform sampler2D uFullDepth;
uniform sampler3D uVoxelTex;
uniform int uHasVoxelGrid;
uniform vec3 uCamMinusVoxelMin;
uniform ivec3 uVoxelSize;
uniform ivec3 uTexelBase;
uniform mat4 uInvProj;
uniform mat4 uInvView;
uniform vec2 uResolution;
uniform int uReverseZ;

uniform vec3 uOrigin;
uniform vec3 uRight;
uniform vec3 uUp;
uniform vec3 uAxis;
uniform vec4 uDims;      // x=rx, y=ry, z=throatDepth, w=plumeLen
uniform vec4 uBoxBounds; // x=padRx, y=padRy, z=zMin, w=zMax
uniform vec4 uParams;    // x=throttle, y=afterburner, z=intensity, w=seed
uniform float uTime;
uniform float uSpeedMps;
uniform float uDarkness;
uniform int uSteps;
uniform int uSpaceship;
uniform vec3 uTintColor;
uniform sampler2D uBackground;
uniform int uEnvironment; // 1 = lit exhaust, 2 = dry jet distortion only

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

float hash31(vec3 p) {
    p = fract(p * vec3(0.1031, 0.1030, 0.0973));
    p += dot(p, p.yxz + 33.33);
    return fract((p.x + p.y) * p.z);
}

float vnoise3(vec3 p) {
    vec3 i = floor(p);
    vec3 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    float n000 = hash31(i + vec3(0.0, 0.0, 0.0));
    float n100 = hash31(i + vec3(1.0, 0.0, 0.0));
    float n010 = hash31(i + vec3(0.0, 1.0, 0.0));
    float n110 = hash31(i + vec3(1.0, 1.0, 0.0));
    float n001 = hash31(i + vec3(0.0, 0.0, 1.0));
    float n101 = hash31(i + vec3(1.0, 0.0, 1.0));
    float n011 = hash31(i + vec3(0.0, 1.0, 1.0));
    float n111 = hash31(i + vec3(1.0, 1.0, 1.0));
    float nx00 = mix(n000, n100, f.x);
    float nx10 = mix(n010, n110, f.x);
    float nx01 = mix(n001, n101, f.x);
    float nx11 = mix(n011, n111, f.x);
    float nxy0 = mix(nx00, nx10, f.y);
    float nxy1 = mix(nx01, nx11, f.y);
    return mix(nxy0, nxy1, f.z);
}

float fbm2(vec3 p) {
    return 0.65 * vnoise3(p) + 0.35 * vnoise3(p * 2.13 + vec3(11.7, 5.3, 19.1));
}

float bell(float x) {
    return exp(-x*x);
}

void main() {
    vec2 screenUv = gl_FragCoord.xy / uResolution;
    vec3 camOrigin = (uInvView * vec4(0.0, 0.0, 0.0, 1.0)).xyz;
    vec3 rd = normalize(vCamRelPos - camOrigin);

    // 变换相机射线到喷口局部右手正交系 (right, up, axis)
    vec3 rel = camOrigin - uOrigin;
    vec3 roL = vec3(dot(rel, uRight), dot(rel, uUp), dot(rel, uAxis));
    vec3 rdL = vec3(dot(rd, uRight), dot(rd, uUp), dot(rd, uAxis));

    vec3 bMin = vec3(-uBoxBounds.x, -uBoxBounds.y, uBoxBounds.z);
    vec3 bMax = vec3( uBoxBounds.x,  uBoxBounds.y, uBoxBounds.w);
    vec3 safeRd = mix(rdL, vec3(1.0e-6), lessThan(abs(rdL), vec3(1.0e-6)));
    vec3 t0 = (bMin - roL) / safeRd;
    vec3 t1 = (bMax - roL) / safeRd;
    vec3 tMinV = min(t0, t1);
    vec3 tMaxV = max(t0, t1);
    float tNear = max(max(tMinV.x, tMinV.y), tMinV.z);
    float tFar  = min(min(tMaxV.x, tMaxV.y), tMaxV.z);

    float tScene = effectiveSceneDist(screenUv, camOrigin);
    float tStart = max(0.0, tNear);
    float tEnd = min(tFar, tScene);
    if (tEnd <= tStart + 1.0e-4) {
        discard;
    }

    float rx = uDims.x;
    float ry = uDims.y;
    float throatDepth = uDims.z;
    float plumeLen = max(uDims.w, 0.12);
    float avgR = 0.5 * (rx + ry);

    float throttle = uParams.x;
    float ab = uParams.y;
    float intensity = uParams.z;
    float seed = uParams.w;

    if (uEnvironment != 0) {
        float power = throttle * (0.58 + 0.42 * throttle);
        float reach = plumeLen + 6.0 * avgR * power;
        // Closest visible point on the ray to the exhaust axis.
        float lateral = dot(rdL.xy, rdL.xy);
        float t = lateral > 0.0001 ? -dot(roL.xy, rdL.xy) / lateral : (tStart + tEnd) * 0.5;
        t = clamp(t, tStart, tEnd);
        vec3 q = roL + t * rdL;
        float u = clamp(q.z / reach, 0.0, 1.0);
        float radial = length(q.xy / vec2(rx, ry));
        float heat = smoothstep(0.0, 0.12, u) * (1.0 - smoothstep(0.48, 1.0, u))
                * (1.0 - smoothstep(0.32, 1.35 + u, radial)) * power;
        vec3 light = vec3(0.0);
        if (uEnvironment == 1 && tScene < tFar) {
            vec3 surface = roL + rdL * tScene;
            vec3 delta = surface - vec3(0, 0, clamp(surface.z, 0.0, plumeLen * 0.55));
            float reachLight = min(5.5, avgR * (6.0 + 4.0 * power + 3.0 * ab));
            float distanceRatio = length(delta) / reachLight;
            float attenuation = (1.0 - smoothstep(0.36, 1.0, distanceRatio))
                    / (1.0 + 4.0 * distanceRatio * distanceRatio);
            float cooling = 1.0 - 0.62 * smoothstep(0.0, plumeLen, surface.z);
            vec3 color = uSpaceship != 0 ? uTintColor : vec3(1.0, 0.32, 0.055);
            light = color * attenuation * cooling * (0.36 + 0.58 * ab) * power
                    * intensity * mix(0.5, 1.0, uDarkness);
        }
        if (heat < 0.001 && max(light.r,max(light.g,light.b)) < 0.001) discard;
        vec3 original = textureLod(uBackground, screenUv, 0.0).rgb;
        vec3 shifted = original;
        if (heat > 0.001) {
            vec3 field = vec3(q.xy / avgR * 2.8, q.z / avgR * 0.78 - uTime * 6.0 + seed);
            vec2 jitter = vec2(vnoise3(field), vnoise3(field + 17.4)) - 0.5;
            vec2 offset = jitter * heat * (6.0 + 5.0 * ab) * min(1.0, 12.0 / max(t, 0.1)) / uResolution;
            vec2 uv = clamp(screenUv + offset, vec2(0.0), vec2(1.0));
            if (effectiveSceneDist(uv, camOrigin) > t) {
                shifted = textureLod(uBackground, uv, 0.0).rgb;
                if (uSpaceship != 0) {
                    shifted.r = textureLod(uBackground, mix(screenUv,uv,0.68), 0.0).r;
                    shifted.b = textureLod(uBackground, mix(screenUv,uv,0.85), 0.0).b;
                }
            }
        }
        // Premultiplied difference preserves previous nozzles on uniform backgrounds.
        vec3 delta = shifted - original;
        vec3 loss = -delta / max(original, vec3(0.004));
        float alpha = clamp(max(loss.r, max(loss.g, loss.b)), 0.0, 1.0);
        vec3 bounce = light * (0.08 + 1.35 * sqrt(max(original, vec3(0.0))));
        bounce *= (1.0 - original) / (1.0 + max(bounce.r, max(bounce.g, bounce.b)));
        fragColor = vec4(max(vec3(0), delta + alpha * original) + bounce, alpha);
        return;
    }

    float dry = smoothstep(0.08, 0.90, throttle);
    float throatVis = max(0.72 * smoothstep(0.06, 0.35, throttle), smoothstep(0.0, 0.28, ab));
    float plumeVis = max(0.86 * dry, smoothstep(0.0, 0.68, ab));
    float shock = smoothstep(0.0, 1.0, ab);
    float exposure = intensity * mix(1.0, 0.84, uDarkness);

    // Oblique rays cross several shock fronts. Keep the sample spacing below
    // their thickness even when the nozzle is only a few pixels across.
    float axialSpan = abs(rdL.z) * (tEnd - tStart) / plumeLen;
    // A hovering ship has only a recessed ring, no axial shock cells.
    float detail = uSpaceship != 0 ? 24.0 * throttle : 42.0;
    int steps = clamp(max(uSteps, int(ceil(detail * axialSpan))), 12, 48);
    float stepLen = (tEnd - tStart) / float(steps);

    // 声学高频脉动（每台发动机独立相位，模拟奥林匹斯 593 加力轰鸣）
    float acoustic = 0.985 + 0.015 * sin(uTime * 42.0 + seed * 29.0);
    float flow = uTime * 5.0 + seed * 17.3;
    float stretch = 0.52 / (1.0 + 0.45 * ab + 0.004 * uSpeedMps);
    vec2 invRadii = 1.0 / vec2(rx, ry);

    vec3 throat = vec3(0.0);
    vec3 plume = vec3(0.0);

    if (uSpaceship != 0) {
        // ---------------------------------------------------------
        // 航天器离子 / 强互作用力推进器：纯净等离子射流 + 磁约束谐振环
        // ---------------------------------------------------------
        float pwr = throttle * (0.45 + 0.55 * throttle);
        float boost = smoothstep(0.0, 1.0, ab);
        float speedN = throttle;
        float plasmaAcoustic = 0.985 + 0.015 * sin(uTime * 34.0 + seed * 19.0);
        // Avoid a phase discontinuity when boost changes after a long flight.
        float plasmaFlow = uTime * 8.0 + seed * 13.7;
        float plasmaStretch = 0.58 / (1.0 + 0.35 * boost + 0.004 * uSpeedMps);

        vec3 baseTint = max(uTintColor, vec3(0.04));
        vec3 colCore = mix(baseTint, vec3(1.0), 0.88);
        vec3 colMid  = mix(baseTint, vec3(1.0), 0.22);
        vec3 colOuter = pow(baseTint, vec3(1.55)) * vec3(0.76, 0.86, 1.08);

        for (int i = 0; i < 48; i++) {
            if (i >= steps) {
                break;
            }
            float t = tStart + (float(i) + 0.5) * stepLen;
            vec3 p = roL + rdL * t;
            float depthFade = smoothstep(0.0, 0.075, tScene - t);
            if (depthFade <= 0.001) {
                continue;
            }
            vec2 crossSection = p.xy * invRadii;
            float radius = length(crossSection);
            float axialIn = smoothstep(-0.14 * avgR, 0.08 * avgR, p.z);
            if (axialIn < 1.0 && radius < 1.04) {
                float cavity = smoothstep(-throatDepth, -0.30 * throatDepth, p.z) * (1.0 - axialIn);
                float disc = 1.0 - smoothstep(0.36, 0.90, radius);
                // Two opposed highlights travel around the lip without an angular seam.
                float angle = uTime * 2.2 + seed;
                float sweep = dot(crossSection, vec2(cos(angle), sin(angle)));
                float glint = bell(sweep * 5.0);
                float ring = bell((radius - 0.84) * 18.0);
                float inner = bell((radius - 0.56) * 21.0);
                throat += (colCore * disc * (0.07 + 0.42 * pwr + 0.20 * boost)
                        + colMid * ring * (3.6 + 2.4 * glint)
                        + colOuter * inner * (2.7 - 1.5 * glint))
                        * cavity * (0.55 + 1.10 * throttle) * depthFade;
            }
            if (axialIn <= 0.001 || pwr <= 0.001) {
                continue;
            }
            float u = clamp(p.z / plumeLen, 0.0, 1.0);
            // 水滴形流线收束包络：喷口饱满，往后收成锐利高速等离子尾锥
            float width = 0.94 - 0.46 * pow(u, 0.72) - 0.30 * u * u
                    - 0.09 * bell((u - 0.27) * 9.0) * pwr;
            float r = radius / max(width, 0.06);
            if (r >= 1.50) {
                continue;
            }
            float noise = fbm2(vec3(crossSection * 1.65, p.z / avgR * plasmaStretch - plasmaFlow)) - 0.5;
            r *= 1.0 + (0.04 + 0.11 * u) * noise;

            // 紧致白炽等离子束芯 + 柔和饱和电离外鞘
            float spine = bell(2.35 * r) * exp(-1.55 * u) * (1.0 - smoothstep(0.75, 1.0, u));
            float sheath = bell(1.18 * r) * (1.0 - smoothstep(0.80, 1.32, r))
                    * exp(-u * (1.35 + 1.75 * u)) * (1.0 - smoothstep(0.82, 1.0, u));

            // 磁约束驻波能量环（加力/高速下显现精致的科幻等离激波纹理）
            float phase = u * (3.6 + 1.4 * boost) - 0.16;
            float cell = abs(fract(phase) - 0.5);
            float pinch = bell(6.5 * (cell - 0.18 * r)) * exp(-2.4 * u)
                    * (0.28 * speedN + 0.72 * boost);

            float coreMix = clamp(
                    (1.0 - smoothstep(0.03, 0.26 + 0.22 * boost, u)) * (1.0 - smoothstep(0.32, 0.82, r))
                            + 0.45 * pinch * (1.0 - smoothstep(0.25, 0.75, r)),
                    0.0, 1.0);
            float midMix = (1.0 - smoothstep(0.15, 0.72, u)) * (1.0 - smoothstep(0.45, 1.15, r));
            vec3 col = mix(colOuter, colMid, midMix);
            col = mix(col, colCore, coreMix);

            float jacket = bell((r - 0.81) * 6.5) * (1.0 - smoothstep(0.0, 0.74, u));
            vec3 plasma = col * (spine * (1.16 + 0.60 * boost) + sheath * 0.68)
                    + colOuter * jacket * (0.65 + 0.3 * noise);
            float pulse = bell(12.0 * (fract(2.4 * u - uTime * 2.0 + seed) - 0.5));
            plasma += colMid * jacket * pulse * (0.85 + boost);
            plasma += colCore * bell(6.0 * r) * (1.0 - smoothstep(0.45, 1.0, u)) * (0.7 + boost);
            plume += plasma * (1.0 + 0.52 * pinch + 0.08 * noise) * (1.2 + speedN + 1.25 * boost)
                    * pwr * axialIn * plasmaAcoustic * depthFade;
        }
    } else {
        for (int i = 0; i < 48; i++) {
            if (i >= steps) {
                break;
            }
            float t = tStart + (float(i) + 0.5) * stepLen;
            vec3 p = roL + rdL * t;

            // 场景遮挡交界柔化（消除尾喷罩/机身切口锯齿）
            float depthFade = smoothstep(0.0, 0.075, tScene - t);
            if (depthFade <= 0.001) {
                continue;
            }

            vec2 crossSection = p.xy * invRadii;
            float radius = length(crossSection);
            float axialIn = smoothstep(-0.12 * avgR, 0.10 * avgR, p.z);
            if (axialIn < 1.0 && radius < 1.0) {
                float cavity = smoothstep(-throatDepth, -0.35 * throatDepth, p.z) * (1.0 - axialIn);
                float disc = 1.0 - smoothstep(0.58, 0.95, radius);
                float rim = bell((radius - 0.74) * 10.0);
                vec3 hot = mix(vec3(1.0, 0.30, 0.045), vec3(1.0, 0.93, 0.74), shock);
                throat += (hot * disc + vec3(1.0, 0.53, 0.12) * rim)
                        * cavity * throatVis * (0.5 + 1.7 * throttle) * depthFade;
            }
            if (axialIn == 0.0 || plumeVis <= 0.001) continue;

            // A continuous elliptical column. Low-frequency, advected noise only
            // perturbs its boundary, so it cannot produce detached sparks or puffs.
            float u = clamp(p.z / plumeLen, 0.0, 1.0);
            float width = 0.94 - 0.31 * sqrt(u) - 0.11 * u * u;
            width *= 1.0 + 0.085 * shock * sin(27.0 * u) * exp(-1.6 * u);
            float r = radius / width;
            if (r >= 1.55) continue;
            float noise = fbm2(vec3(crossSection * 3.8, p.z / avgR * stretch - flow)) - 0.5;
            r *= 1.0 + (0.09 + 0.38 * u) * noise;
            float body = bell(1.22 * r) * (1.0 - smoothstep(0.85, 1.34, r));
            float falloff = exp(-u * (1.70 + 2.15 * u)) * (1.0 - smoothstep(0.84, 1.0, u));

            // Only the first nozzle diameter reaches cream white under reheat.
            // Dry thrust keeps a shorter, softer copper-orange flame without a white core.
            float hotCore = (1.0 - smoothstep(0.026, 0.11, u))
                    * (1.0 - smoothstep(0.53, 1.05, r)) * shock;
            float gold = (1.0 - smoothstep(0.13, 0.56, u))
                    * (1.0 - smoothstep(0.4, 1.1, r)) * (0.45 + 0.55 * shock);
            vec3 outerCol = mix(vec3(1.0, 0.34, 0.065), vec3(1.0, 0.42, 0.10), shock);
            vec3 tint = mix(outerCol, vec3(1.0, 0.61, 0.095), gold);
            tint = mix(tint, vec3(1.0, 0.99, 0.86), hotCore);

            // Subtle stationary compression bands inside the uninterrupted flow.
            float phase = u * (4.7 + u) - 0.22;
            float cell = abs(fract(phase) - 0.5);
            float band = bell(5.0 * (cell - 0.22 * r)) * shock * exp(-3.2 * u);
            float shear = bell((r - 0.86 - 0.14 * noise) * 6.8);
            float ridge = bell((cell - 0.38 * r) * 10.0) * shock * exp(-2.6 * u);
            float knot = bell(7.5 * (cell + 0.18 * r)) * shock * exp(-1.6 * u);
            vec3 emission = tint * body * (0.76 - 0.24 * shock + 0.30 * band + 0.25 * noise)
                    + vec3(1.0, 0.17, 0.015) * shear * (0.31 + 0.40 * noise)
                    + vec3(1.0, 0.70, 0.19) * ridge * body * 1.65
                    + vec3(1.0, 0.87, 0.48) * knot * 2.1;
            plume += emission * falloff * (1.08 * dry + 0.07 * shock + 3.25 * ab)
                    * plumeVis * axialIn * acoustic * depthFade;
        }
    }

    // Compensate for longer rays down the plume without amplifying clipped rays.
    float pathScale = max(length(rdL.xy), min(1.0, avgR / plumeLen));
    vec3 accumEmit = throat + plume * pathScale;
    float maxEmit = max(max(accumEmit.r, accumEmit.g), accumEmit.b);
    if (maxEmit < 1.0e-4) {
        discard;
    }

    // 统一映射整条射线的能量，保持 RGB 比例，避免沿轴观察时三个通道同时饱和。
    float opticalDepth = maxEmit * stepLen * exposure / max(avgR, 0.16);
    float energy = 1.0 - exp(-opticalDepth);
    vec3 tint = accumEmit / maxEmit;
    fragColor = vec4(tint * energy * 0.985, energy * 0.96);
}
