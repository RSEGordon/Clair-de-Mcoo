#version 330 core

in vec2 vUv;
in vec3 vColor;
in float vIntensity;
in float vBulb;
in float vLightDepth;
in vec2 vCenterUv;
in float vWorldHalf;
in float vStarburstWeight;
in float vStarburstOnly;
in float vQuadScale;
in float vAreaLamp;

out vec4 fragColor;

uniform sampler2D uSceneDepth;
uniform sampler2D uOpaqueDepth;
uniform sampler3D uPhotoGrid;
uniform bool uGlassCheck;
uniform mat4 uInvView;
uniform vec3 uGridOrigin;
uniform ivec3 uGridBase;
uniform mat4 uInvProj;
uniform vec2 uResolution;
uniform int uReverseZ;
uniform float uBias;
uniform int uStarburstEnabled;
uniform int uSpikeCount;
uniform float uStarburstIntensity;
uniform float uStarburstLength;
uniform int uPhoto;

const vec2 DISK[9] = vec2[9](
    vec2(0.0, 0.0),
    vec2(1.0, 0.0), vec2(0.70711, 0.70711), vec2(0.0, 1.0), vec2(-0.70711, 0.70711),
    vec2(-1.0, 0.0), vec2(-0.70711, -0.70711), vec2(0.0, -1.0), vec2(0.70711, -0.70711)
);

/** depthtex0 的 [0,1] 深度 -> 视图空间线性深度（负 z 取正）。天空返回极大值。 */
float sceneViewDepth(vec2 uv) {
    float d = texture(uSceneDepth, uv).r;
    float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
    if (abs(d - farValue) < 1.0e-7) {
        return 1.0e6;
    }
    vec2 ndcXY = uv * 2.0 - 1.0;
    float ndcZ = (uReverseZ != 0) ? (1.0 - d) * 2.0 - 1.0 : d * 2.0 - 1.0;
    vec4 view = uInvProj * vec4(ndcXY, ndcZ, 1.0);
    if (abs(view.w) < 1.0e-6) {
        return 1.0e6;
    }
    vec3 hit = view.xyz / view.w;
    // A glass pane in depthtex0 is not an opaque wall. Only consult depthtex1
    // for verified transmissive voxels; never bypass a vehicle hull or player.
    if (uGlassCheck && -hit.z < vLightDepth - uBias) {
        vec3 p = (uInvView * vec4(hit,1)).xyz;
        ivec3 cell = ivec3(floor(uGridOrigin + p + normalize(mat3(uInvView)*hit)*0.04));
        if (all(greaterThanEqual(cell,ivec3(0))) && all(lessThan(cell,ivec3(256)))) {
            ivec2 code = ivec2(round(texelFetch(uPhotoGrid,(cell+uGridBase)&ivec3(255),0).rg*255.0));
            if (code.y == 0 && code.x >= 2 && code.x <= 19) {
                float opaque = texture(uOpaqueDepth,uv).r;
                if (abs(opaque-farValue) <= 1.0e-7) return 1.0e6;
                float z = (uReverseZ != 0 ? 1.0-opaque : opaque)*2.0-1.0;
                vec4 surface = uInvProj * vec4(ndcXY,z,1);
                if (surface.w > 1.0e-6) return -surface.z / surface.w;
            }
        }
    }
    return -hit.z;
}

void main() {
    float r2 = dot(vUv, vUv);
    if (r2 > 1.0) {
        discard;
    }
    float r = sqrt(r2);

    // ---- 9-point tiny bulb-disc visibility (the anti-hard-cut core) ----
    // BlockDisplay lamps are centred inside their own model: add a depth tolerance
    // equal to the model's world radius so the lamp body never occludes its own star.
    vec2 bulbOffset = vec2(vBulb) / uResolution;
    float bias = uBias;
    if (vStarburstOnly > 0.5) {
        bias += vWorldHalf * 1.05 + 0.12;
    } else if (vAreaLamp > 0.5) {
        // Subtle recess tolerance only; keep tight so taillights never bleed through fenders.
        bias += 0.03;
    }
    float centerZ = sceneViewDepth(vCenterUv);
    float visible = 0.0;
    for (int i = 0; i < 9; i++) {
        float sceneZ = (i == 0) ? centerZ : sceneViewDepth(vCenterUv + DISK[i] * bulbOffset);
        if (sceneZ + bias >= vLightDepth) {
            visible += 1.0;
        }
    }
    visible /= 9.0;
    // If a foreground player/wall clearly covers the exact bulb centre (> 0.30 blocks
    // in front of the light), suppress edge-tap peeking so the light source never
    // shines through the occluder's body.
    float centerClear = smoothstep(vLightDepth - 0.85, vLightDepth - 0.25, centerZ + bias);
    visible *= centerClear;
    if (uPhoto == 3) {
        fragColor = vec4(visible, 0, 0, 0);
        return;
    }
    if (visible <= 0.001) {
        discard;
    }
    // The source centre is still depth-tested above. The optical PSF itself is a
    // camera effect: once the emitter is visible, its halo and diffraction rays may
    // spill across a foreground silhouette instead of forming a hard half-star.
    float pixelZ = sceneViewDepth(gl_FragCoord.xy / uResolution);
    // Ground vehicle lamp housings retain tight clipping so their own fenders remain solid.
    float fgMask = (vAreaLamp > 0.5)
            ? smoothstep(vLightDepth - 0.28, vLightDepth - 0.06, pixelZ)
            : 1.0;
    if (fgMask <= 0.001) {
        discard;
    }

    // ---- Round 4: perceptual chroma compensation for coloured aircraft lights ----
    // Rec.709 luminance of pure red/green is far below white, so an equal vIntensity
    // made red/green nav lights look much dimmer than white landing lights.
    float cMax = max(max(vColor.r, vColor.g), vColor.b);
    float cMin = min(min(vColor.r, vColor.g), vColor.b);
    float sat = (cMax - cMin) / max(cMax, 1.0e-4);
    float lum = dot(vColor, vec3(0.2126, 0.7152, 0.0722));
    vec3 vividColor = mix(vColor, vColor / max(cMax, 1.0e-4), 0.75 * sat);
    float chromaBoost = mix(1.0, clamp(0.76 / max(lum, 0.18), 1.0, 2.35), sat);

    // ---- continuous optical PSF (Lorentzian + Gaussian, zero step ring & zero disc cutoff) ----
    // The quad may be enlarged for the starburst; the halo keeps its physical size by
    // evaluating it at the un-expanded radius.
    float haloR2 = r2 * vQuadScale * vQuadScale;
    float windowS = pow(max(0.0, 1.0 - r2), 2.5);
    float windowH = pow(max(0.0, 1.0 - haloR2), 2.5);
    float core = exp(-haloR2 * 48.0) * windowH;
    float lorentz = 1.0 / (1.0 + haloR2 * 28.0);
    float outerGlow = exp(-haloR2 * 5.5) * windowH;

    vec3 col;
    if (vAreaLamp < -1.5) {
        col = vec3(0.0); // Firework diffraction only; no core or halo in SCENE.
    } else if (vAreaLamp < -0.5) {
        // Continuous flash and spark profiles, with no square sprite edge.
        float flash = step(1.0, vWorldHalf);
        // Keep a coloured shoulder outside the bright vanilla spark sprite.
        float flare = exp(-haloR2 * mix(5.0, 3.8, flash)) * windowH;
        col = vividColor * flare * mix(0.90, 0.36, flash)
            + mix(vividColor, vec3(1), mix(0.12, 0.48, flash)) * core * mix(1.15, 0.75, flash);
    } else if (vStarburstOnly > 0.5) {
        // Bloom already draws the lamp's halo. The starburst quad is inflated for
        // the spike tips, so the tiny point core must use its own fixed falloff
        // (not the halo radius) or it would fill the whole quad with a soft disc.
        col = vividColor * (exp(-r2 * 240.0) * 0.40);
    } else if (vAreaLamp > 0.5) {
        // Automotive area-lamp lens profile (headlights, taillights, brake, turn, reverse):
        // fills the full physical housing smoothly instead of shrinking into a tiny bead!
        float haloR = sqrt(haloR2);
        float lensBody = (1.0 - smoothstep(0.14, 0.56, haloR)) * windowH;
        float lensCore = (1.0 - smoothstep(0.0, 0.32, haloR)) * windowH;
        float lensBloom = exp(-haloR2 * 2.9) * windowH;
        float wideHaze = exp(-haloR2 * 1.15) * windowH;
        vec3 lensCenterTint = mix(vividColor, vec3(1.0), 0.44 * (1.0 - 0.35 * sat));
        col = lensCenterTint * (lensCore * 0.85)
             + vividColor * chromaBoost * (lensBody * 0.92)
             + vividColor * chromaBoost * (lensBloom * 0.55)
             + vividColor * chromaBoost * (wideHaze * 0.24);
    } else {
        vec3 whiteHot = mix(vividColor, vec3(1.0), 0.72);
        col = whiteHot * (core * 1.45)
             + vividColor * chromaBoost * (lorentz * lorentz * 0.85 * windowH)
             + vividColor * chromaBoost * (outerGlow * 0.22);

        // Subtle horizontal anamorphic lens streak only for large external lights
        // (landing / strobe lights; hull half-extents >= 0.45 blocks). Disabled while
        // the analytic starburst is on so the two diffraction patterns never fight.
        float big = smoothstep(0.45, 0.90, vWorldHalf);
        if (big > 0.0 && uStarburstEnabled == 0) {
            float streak = exp(-abs(vUv.y) * 26.0) * exp(-abs(vUv.x) * 2.8) * windowH;
            col += mix(vividColor, vec3(1.0), 0.25) * (streak * (0.14 * big));
        }

        // Cockpit indicators (<= 0.25 blocks): tight, crisp LED glow without washing
        // out gauges. Chroma compensation is capped so tiny indicators stay restrained.
        float small = 1.0 - smoothstep(0.16, 0.28, vWorldHalf);
        if (small > 0.0) {
            float smallBoost = min(chromaBoost, 1.30);
            float ledCore = exp(-haloR2 * 40.0) * 0.65;
            float ledHalo = exp(-haloR2 * 13.0) * 0.20 * windowH;
            vec3 ledCol = mix(vividColor, vec3(1.0), 0.40) * ledCore
                        + vividColor * smallBoost * ledHalo;
            col = mix(col, ledCol, small);
        }
    }

    // ---- Round 4: analytic aperture starburst ----
    if (uPhoto == 1) {
        // Display geometry is already in the Iris base. Exclude diffraction cores.
        if (vStarburstOnly > 0.5) discard;
        fragColor = vec4(max(col * (visible * fgMask * vIntensity), vec3(0)), 0);
        return;
    }
    if (uPhoto == 2) col = vec3(0);
    // |cos(spikes/2 * theta)| has exactly `spikes` sharp peaks over 2*PI: 4 -> 4,
    // 6 -> 6, 10 -> 10 (mathematically exact for the even spike counts we feed in).
    if (uStarburstEnabled != 0 && vStarburstWeight > 0.0) {
        float theta = atan(vUv.y, vUv.x) + 0.2618;
        float spikes = float(uSpikeCount);
        float ang = cos(spikes * 0.5 * theta);
        float sharpness = mix(18.0, 42.0, clamp((spikes - 4.0) / 14.0, 0.0, 1.0));
        float spikeBeam = pow(abs(ang), sharpness)
                * exp(-r * (3.6 / max(uStarburstLength, 0.35))) * windowS;
        // Very restrained prism dispersion: warm/cool micro-modulation along r,
        // the dominant hue remains the light source's own colour.
        vec3 spikeTint = mix(vividColor, vec3(1.0), 0.22 * exp(-r * 4.0));
        col += spikeTint * (spikeBeam * uStarburstIntensity * chromaBoost * vStarburstWeight);
    }

    col *= visible * fgMask * vIntensity;
    if (uPhoto == 2) {
        fragColor = vec4(max(col, vec3(0)), 0);
        return;
    }

    // Soft shoulder then screen blend; no black fringe, no blow-out.
    col = 1.0 - exp(-col);
    col = min(col, vec3(0.95));
    if (max(max(col.r, col.g), col.b) < 1.0e-4) {
        discard;
    }
    fragColor = vec4(col, 0.0);
}
