#version 330 core

in vec2 vUV;
layout(location = 0) out vec4 outCut;
layout(location = 1) out vec4 outCol1;
layout(location = 2) out vec4 outCol2;

uniform sampler3D uVoxelTex;
uniform sampler3D uEmptySections;
uniform int uSkipEmptySections;
uniform sampler2D uShapePalette;
uniform ivec3 uTexelBase;
uniform int uLampTable;
uniform vec3 uBoxMin;
uniform vec3 uBoxMax;
uniform vec3 uWorldOrigin;
uniform vec3 uAxis;
uniform vec3 uSide;
uniform vec3 uSide2;
uniform float uAspectY;
uniform float uTanHalf;
uniform float uParallelRadius;
uniform float uConeLen;
uniform float uAxialOrigin;
uniform int uRefractionEnabled;
uniform int uHasClipPlane;
uniform vec4 uClipPlaneWorld;
uniform int uEntityCount;
uniform vec4 uEntityMin[32];
uniform vec4 uEntityMax[32];
uniform sampler2D uEntityShadowTex;
uniform int uHasEntityShadow;

const float NO_CROSSING = 1.0e6;
const ivec3 VOXEL_MASK = ivec3(255, 255, 255);

// Exact vanilla Minecraft DyeColor.getTextureDiffuseColor() (sRGB 0..1),
// matching BeaconBlockEntity so single & multi-layer stained-glass mixing
// produces authentic Beacon colors (true forest green, royal blue, beacon
// purple, dark smoked black, etc.).
const vec3 DYE_COLORS[16] = vec3[16](
    vec3(0.9765, 1.0000, 0.9961), // 0 white      #F9FFFE
    vec3(0.9765, 0.5020, 0.1137), // 1 orange     #F9801D
    vec3(0.7804, 0.3059, 0.7412), // 2 magenta    #C74EBD
    vec3(0.2275, 0.7020, 0.8549), // 3 light_blue #3AB3DA
    vec3(0.9961, 0.8471, 0.2392), // 4 yellow     #FED83D
    vec3(0.5020, 0.7804, 0.1216), // 5 lime       #80C71F
    vec3(0.9529, 0.5451, 0.6667), // 6 pink       #F38BAA
    vec3(0.2784, 0.3098, 0.3216), // 7 gray       #474F52
    vec3(0.6157, 0.6157, 0.5922), // 8 light_gray #9D9D97
    vec3(0.0863, 0.6118, 0.6118), // 9 cyan       #169C9C
    vec3(0.5373, 0.1961, 0.7216), // 10 purple    #8932B8
    vec3(0.2353, 0.2667, 0.6667), // 11 blue      #3C44AA
    vec3(0.5137, 0.3294, 0.1961), // 12 brown     #835432
    vec3(0.3686, 0.4863, 0.0863), // 13 green     #5E7C16
    vec3(0.6902, 0.1804, 0.1490), // 14 red       #B02E26
    vec3(0.1137, 0.1137, 0.1294)  // 15 black     #1D1D21
);

int readRG16(ivec3 texel) {
    vec2 rg = texelFetch(uVoxelTex, texel, 0).rg;
    return int(floor(rg.r * 255.0 + 0.5)) + (int(floor(rg.g * 255.0 + 0.5)) << 8);
}

// Off-window lamps use a 32-cubed section table in the first 32 slices.
// The CPU publishes the table only after all referenced pages are resident.
int sampleVoxel(ivec3 local, inout ivec3 page, inout int slot) {
    if (uLampTable < 0) {
        ivec3 texel = (local + uTexelBase) & VOXEL_MASK;
        if (uSkipEmptySections != 0) {
            ivec3 section = local >> 4;
            if (any(notEqual(section, page))) {
                page = section;
                slot = texelFetch(uEmptySections, texel >> 4, 0).r > 0.5 ? 0 : -1;
            }
            if (slot == 0) return 0;
        }
        return readRG16(texel);
    }
    // DDA traverses many cells in one section. Look up its page only on entry.
    ivec3 section = local >> 4;
    if (any(notEqual(section, page))) {
        ivec3 table = ivec3(uLampTable & 7, uLampTable >> 3, 0) * 32;
        page = section;
        slot = readRG16(table + section);
    }
    if (slot == 0) return 0;
    ivec3 base = ivec3(slot & 15, (slot >> 4) & 15, slot >> 8) * 16;
    return readRG16(base + (local & 15));
}

// Skip only unit faces strictly inside the known-empty section. The original
// DDA still crosses the exit face and sees glass or water on the other side.
// Keep the same crossing budget and let the fine step handle near ties.
vec3 faceTimes(ivec3 cell, ivec3 faceOffset, vec3 origin, vec3 invDir) {
    return (vec3(cell + faceOffset) - origin) * invDir;
}

int skipAirFaces(inout ivec3 cell, inout float t, inout vec3 tMax,
                 vec3 origin, vec3 invDir, vec3 delta, ivec3 stepDir,
                 ivec3 faceOffset) {
    ivec3 within = cell & 15;
    ivec3 inside = ivec3(stepDir.x > 0 ? 15 - within.x : within.x,
                        stepDir.y > 0 ? 15 - within.y : within.y,
                        stepDir.z > 0 ? 15 - within.z : within.z);
    vec3 tExit = tMax + vec3(inside) * delta;
    float before = min(tExit.x, min(tExit.y, tExit.z)) - 0.006;
    ivec3 steps = ivec3(clamp(floor((vec3(before) - tMax) / delta) + 1.0,
                            vec3(0.0), vec3(inside)));
    int count = steps.x + steps.y + steps.z;
    if (count < 3) return 0;
    cell += steps * stepDir;
    vec3 last = mix(vec3(-1e20), faceTimes(cell - stepDir, faceOffset, origin, invDir),
                    greaterThan(steps, ivec3(0)));
    t = max(last.x, max(last.y, last.z));
    tMax = faceTimes(cell, faceOffset, origin, invDir);
    return count;
}

/**
 * v1.11.0: sample one bit of the 16×16×16 micro-voxel model palette.
 * Texture layout (256×128 GL_RGBA8): column x = block model code,
 * row y = my * 8 + (mz >> 1); each RGBA8 texel stores two 16-bit X rows
 * (R,G = even mz; B,A = odd mz). Pure GL 3.3 normalized sampling, no
 * integer samplers.
 */
bool sampleMicroVoxel(int code, ivec3 m) {
    int row = m.y * 8 + (m.z >> 1);
    vec4 tex = texelFetch(uShapePalette, ivec2(code, row), 0);
    bool oddZ = ((m.z & 1) != 0);
    bool hiX = (m.x >= 8);
    float ch = oddZ ? (hiX ? tex.a : tex.b) : (hiX ? tex.g : tex.r);
    int byteVal = int(floor(ch * 255.0 + 0.5));
    int bit = m.x & 7;
    return ((byteVal >> bit) & 1) != 0;
}

/**
 * Exact 16×16×16 local micro-DDA inside a single non-full block cell.
 * Returns ray distance from ro to the first solid micro-voxel, or -1.0 if
 * the ray passes through the model's hollow gaps / window holes.
 */
float intersectMicroVoxels(int code, ivec3 cell, vec3 ro, vec3 dir,
                           vec3 invDir, float tMaxCell) {
    vec3 local = clamp((ro - vec3(cell)) * 16.0, vec3(0.001), vec3(15.999));
    ivec3 m = clamp(ivec3(floor(local)), ivec3(0), ivec3(15));
    ivec3 mStep = ivec3(dir.x >= 0.0 ? 1 : -1, dir.y >= 0.0 ? 1 : -1,
                        dir.z >= 0.0 ? 1 : -1);
    vec3 microInv = invDir / 16.0;
    vec3 microDelta = abs(microInv);
    vec3 boundary = vec3(
        dir.x >= 0.0 ? float(m.x + 1) : float(m.x),
        dir.y >= 0.0 ? float(m.y + 1) : float(m.y),
        dir.z >= 0.0 ? float(m.z + 1) : float(m.z));
    vec3 tMaxMicro = (boundary - local) * microInv;
    float t = 0.0;
    for (int s = 0; s < 48; s++) {
        if (any(lessThan(m, ivec3(0))) || any(greaterThan(m, ivec3(15)))) {
            break;
        }
        if (sampleMicroVoxel(code, m)) {
            return t;
        }
        float tHit = min(tMaxMicro.x, min(tMaxMicro.y, tMaxMicro.z));
        if (t + tHit >= tMaxCell - 1.0e-5) {
            break;
        }
        int axis;
        if (tMaxMicro.x <= tMaxMicro.y && tMaxMicro.x <= tMaxMicro.z) {
            axis = 0;
        } else if (tMaxMicro.y <= tMaxMicro.z) {
            axis = 1;
        } else {
            axis = 2;
        }
        if (axis == 0) {
            m.x += mStep.x;
        } else if (axis == 1) {
            m.y += mStep.y;
        } else {
            m.z += mStep.z;
        }
        t += tHit;
        tMaxMicro -= vec3(tHit);
        if (axis == 0) {
            tMaxMicro.x += microDelta.x;
        } else if (axis == 1) {
            tMaxMicro.y += microDelta.y;
        } else {
            tMaxMicro.z += microDelta.z;
        }
    }
    return -1.0;
}

/**
 * Exact vanilla Minecraft Beacon-style color mixing (ARGB.average in raw
 * DyeColor space): (current + next) * 0.5 with zero premature normalization.
 */
vec3 beaconMix(vec3 current, vec3 nextGlass) {
    return 0.5 * (current + nextGlass);
}

/**
 * Gentle output luminance lift applied ONCE after all beacon layers are mixed:
 * keeps rich hues (green, blue, purple) vivid on dark walls while preserving
 * exact vanilla hue ratios and keeping black/gray smoked glass genuinely dim.
 */
vec3 liftBeaconColor(vec3 c) {
    float peak = max(max(c.r, c.g), c.b);
    float scale = peak > 0.20 ? mix(1.0, 1.0 / peak, 0.45) : 1.0;
    return clamp(c * scale, vec3(0.0), vec3(1.0));
}

void writeDefault() {
    outCut = vec4(uConeLen, NO_CROSSING, NO_CROSSING, 1.0);
    outCol1 = vec4(1.0);
    outCol2 = vec4(1.0);
}

vec3 safeDirection(vec3 d) {
    return vec3(
        abs(d.x) < 1.0e-8 ? (d.x < 0.0 ? -1.0e-8 : 1.0e-8) : d.x,
        abs(d.y) < 1.0e-8 ? (d.y < 0.0 ? -1.0e-8 : 1.0e-8) : d.y,
        abs(d.z) < 1.0e-8 ? (d.z < 0.0 ? -1.0e-8 : 1.0e-8) : d.z);
}

vec3 reflectDir(vec3 incident, vec3 normal) {
    return incident - 2.0 * dot(incident, normal) * normal;
}

void main() {
    vec2 disk = vUV * 2.0 - 1.0;
    float radius = length(disk);
    if (radius > 1.04) {
        disk *= 1.04 / radius;
    }

    vec3 mouthVec = disk.x * uSide + (disk.y * max(uAspectY, 0.25)) * uSide2;
    vec3 rayOriginWorld = uWorldOrigin + (uParallelRadius + uTanHalf * uAxialOrigin) * mouthVec;
    vec3 initialDir = normalize(uAxis + uTanHalf * mouthVec);
    vec3 dir = initialDir;
    float initialAxisCos = max(dot(initialDir, uAxis), 1.0e-4);
    float maxRayDist = (uConeLen - uAxialOrigin) / initialAxisCos;
    if (maxRayDist <= 1.0e-4) {
        writeDefault();
        return;
    }

    vec3 safeDir = safeDirection(dir);
    vec3 invDir = 1.0 / safeDir;
    vec3 near3 = (uBoxMin - rayOriginWorld) * invDir;
    vec3 far3 = (uBoxMax - rayOriginWorld) * invDir;
    vec3 tNear = min(near3, far3);
    vec3 tFar = max(near3, far3);
    float tEnter = max(max(tNear.x, tNear.y), tNear.z);
    float tExit = min(min(tFar.x, tFar.y), tFar.z);
    tEnter = max(tEnter, 0.0);
    tExit = min(tExit, maxRayDist);
    if (uHasClipPlane != 0) {
        float f0 = dot(rayOriginWorld, uClipPlaneWorld.xyz) + uClipPlaneWorld.w;
        float fd = dot(dir, uClipPlaneWorld.xyz);
        if (f0 < 0.0 && fd > 1.0e-5) {
            float tClip = -f0 / fd;
            tEnter = max(tEnter, tClip + 0.02);
        }
    }
    if (tExit <= tEnter + 1.0e-4) {
        writeDefault();
        return;
    }

    ivec3 boxMin = ivec3(floor(uBoxMin + vec3(1.0e-3)));
    ivec3 boxMax = ivec3(ceil(uBoxMax - vec3(1.0e-3)));
    float tStart = tEnter + 1.0e-4;
    float t = tStart;
    ivec3 cell = clamp(ivec3(floor(rayOriginWorld + dir * t)), boxMin, boxMax - ivec3(1));

    ivec3 stepDir = ivec3(dir.x >= 0.0 ? 1 : -1, dir.y >= 0.0 ? 1 : -1, dir.z >= 0.0 ? 1 : -1);
    vec3 delta = abs(invDir);
    ivec3 faceOffset = max(stepDir, ivec3(0));
    vec3 tMax = faceTimes(cell, faceOffset, rayOriginWorld, invDir);

    float cut = uConeLen;
    float primaryShare = 1.0;
    float splitDepth = NO_CROSSING;
    float cross0 = NO_CROSSING;
    float cross1 = NO_CROSSING;
    vec3 color1 = vec3(1.0);
    vec3 color2 = vec3(1.0);
    vec3 runningColor = vec3(1.0);
    int glassLayers = 0;
    int lastGlassCode = -1;

    // The initial cell is clamped, and every nextCell is bounds checked
    // before fetching it. Reuse the exact interface sample on the next step.
    ivec3 page = ivec3(-1);
    int slot = 0;
    int code = sampleVoxel(cell, page, slot);
    ivec3 skipped = ivec3(-1);
    int stepLimit = uLampTable < 0 ? 260 : 448;
    for (int i = 0; i < stepLimit; i++) {
        if (uSkipEmptySections != 0 && slot == 0 && any(notEqual(page, skipped))) {
            skipped = page;
            i += skipAirFaces(cell, t, tMax, rayOriginWorld, invDir, delta, stepDir, faceOffset);
            if (i >= stepLimit) break;
        }
        vec3 rayPos = rayOriginWorld + dir * t;
        vec3 relPos = rayPos - uWorldOrigin;
        float axialPos = uAxialOrigin + dot(relPos, uAxis);
        if (axialPos > uConeLen + 0.5) {
            break;
        }
        float dirAxisDot = dot(dir, uAxis);
        if (code == 1) {
            cut = axialPos;
            break;
        }
        float tNextCell = max(0.0, min(tMax.x, min(tMax.y, tMax.z)) - t);
        if (code >= 20) {
            float subHit = intersectMicroVoxels(code, cell, rayPos, dir, invDir, tNextCell);
            if (subHit >= 0.0) {
                cut = axialPos + subHit * dirAxisDot;
                break;
            }
        }
        if (code >= 3 && code <= 18) {
            vec3 glassColor = DYE_COLORS[code - 3];
            if (glassLayers == 0) {
                if (axialPos > 0.05) {
                    cross0 = axialPos;
                    runningColor = glassColor;
                    color1 = runningColor;
                    glassLayers = 1;
                    lastGlassCode = code;
                }
            } else if (code != lastGlassCode && axialPos > cross0 + 0.05) {
                runningColor = beaconMix(runningColor, glassColor);
                if (glassLayers == 1) {
                    cross1 = axialPos;
                }
                color2 = runningColor;
                glassLayers++;
                lastGlassCode = code;
            } else if (code == lastGlassCode && glassLayers >= 2) {
                // Passing through another block of the same glass keeps beacon-style
                // weighting towards the repeated color (just like stacking panes on a beacon).
                runningColor = beaconMix(runningColor, glassColor);
                color2 = runningColor;
            }
        }

        int axis = 0;
        float tStep;
        if (tMax.x <= tMax.y && tMax.x <= tMax.z) {
            axis = 0;
            tStep = tMax.x;
        } else if (tMax.y <= tMax.z) {
            axis = 1;
            tStep = tMax.y;
        } else {
            axis = 2;
            tStep = tMax.z;
        }
        ivec3 nextCell = cell;
        if (axis == 0) {
            nextCell.x += stepDir.x;
        } else if (axis == 1) {
            nextCell.y += stepDir.y;
        } else {
            nextCell.z += stepDir.z;
        }
        if (any(lessThan(nextCell, boxMin)) || any(greaterThanEqual(nextCell, boxMax))) {
            break;
        }
        vec3 boundaryPos = rayOriginWorld + dir * tStep;
        int nextCode = sampleVoxel(nextCell, page, slot);

        // Share near-normal glass transmission with OpticalRayTracer. Water and
        // non-parallel exits still terminate the straight path at the interface.
        if (uRefractionEnabled != 0) {
            vec3 faceNormal = vec3(
                axis == 0 ? -float(stepDir.x) : 0.0,
                axis == 1 ? -float(stepDir.y) : 0.0,
                axis == 2 ? -float(stepDir.z) : 0.0);
            bool curGlass = code >= 2 && code <= 18;
            bool nxtGlass = nextCode >= 2 && nextCode <= 18;
            bool curWater = code == 19;
            bool nxtWater = nextCode == 19;
            if (curWater != nxtWater) {
                vec3 hitP = boundaryPos;
                // Align top horizontal water face to MC's rendered 8/9 fluid height.
                if (axis == 1 && !curWater && nxtWater && dir.y < -1.0e-4) {
                    float extraT = -0.1111 / dir.y;
                    hitP = boundaryPos + dir * extraT;
                } else if (axis == 1 && curWater && !nxtWater && dir.y > 1.0e-4) {
                    float backT = -0.1111 / dir.y;
                    hitP = boundaryPos + dir * backT;
                }
                cut = uAxialOrigin + dot(hitP - uWorldOrigin, uAxis);
                break;
            }
            if (!curGlass && nxtGlass) {
                float cosI = clamp(-dot(faceNormal, dir), 0.0, 1.0);
                float share = smoothstep(0.955, 0.997, cosI);
                if (share <= 0.0) {
                    cut = uAxialOrigin + dot(boundaryPos - uWorldOrigin, uAxis);
                    break;
                }
                if (share < primaryShare) {
                    splitDepth = uAxialOrigin + dot(boundaryPos - uWorldOrigin, uAxis);
                    primaryShare = share;
                }
            } else if (curGlass && !nxtGlass) {
                // Exiting glass (e.g. side wall of a glass optical fiber / prism corner):
                // cut the primary cone whenever exit is oblique (especially TIR > 41.8 deg)
                // so light stays guided inside the glass fiber via DynamicOpticalRayPass!
                float cosI = clamp(-dot(faceNormal, dir), 0.0, 1.0);
                if (cosI <= 0.955) {
                    cut = uAxialOrigin + dot(boundaryPos - uWorldOrigin, uAxis);
                    break;
                }
            }
        }

        code = nextCode;
        cell = nextCell;
        t = tStep;
        tMax[axis] = (float(cell[axis] + faceOffset[axis]) - rayOriginWorld[axis]) * invDir[axis];
    }

    // Rasterize four entity samples per DDA ray. Compare each against the
    // block first: averaging depth with the clear value would invent blockers.
    float entityDepth = 1.0;
    if (uHasEntityShadow != 0) {
        ivec2 p = 2 * ivec2(gl_FragCoord.xy);
        vec4 z = vec4(texelFetch(uEntityShadowTex, p, 0).r,
                      texelFetch(uEntityShadowTex, p + ivec2(1,0), 0).r,
                      texelFetch(uEntityShadowTex, p + ivec2(0,1), 0).r,
                      texelFetch(uEntityShadowTex, p + ivec2(1,1), 0).r);
        vec4 hits = vec4(greaterThan(z, vec4(uAxialOrigin + 0.05))) * vec4(lessThan(z, vec4(cut)));
        float count = dot(hits, vec4(1.0));
        z = mix(vec4(cut), z, hits);
        float nearest = min(min(z.x, z.y), min(z.z, z.w));
        if (count == 4.0) {
            cut = nearest;
        } else if (count > 0.0) {
            // Keep the block cutoff for the uncovered rays. A negative tag
            // carries both the 1..3 hit count and the glass share in [0,1].
            entityDepth = nearest;
            primaryShare = -(2.0 * count + primaryShare);
        }
    }

    // Fallback only when the entity model shadow map could not be baked:
    // analytic Slab Ray-AABB test against nearby entity boxes.
    if (uEntityCount > 0) {
        vec3 entityInvDir = 1.0 / mix(initialDir, vec3(1.0e-6),
                lessThan(abs(initialDir), vec3(1.0e-6)));
        vec3 mouthOffset = rayOriginWorld - uWorldOrigin;
        for (int e = 0; e < uEntityCount; e++) {
            vec3 t0 = (uEntityMin[e].xyz - mouthOffset) * entityInvDir;
            vec3 t1 = (uEntityMax[e].xyz - mouthOffset) * entityInvDir;
            vec3 tMin = min(t0, t1);
            vec3 tMaxEntity = max(t0, t1);
            float tNear = max(max(tMin.x, tMin.y), tMin.z);
            float tFar = min(min(tMaxEntity.x, tMaxEntity.y), tMaxEntity.z);
            if (tFar > max(tNear, 0.05) && tNear > 0.05) {
                float entityAxial = uAxialOrigin + tNear * initialAxisCos;
                if (entityAxial < cut) {
                    cut = entityAxial;
                }
            }
        }
    }

    outCut = vec4(cut, cross0, cross1, primaryShare);
    outCol1 = vec4(glassLayers >= 1 ? liftBeaconColor(color1) : vec3(1.0), splitDepth);
    outCol2 = vec4(glassLayers >= 2 ? liftBeaconColor(color2) : vec3(1.0), entityDepth);
}
