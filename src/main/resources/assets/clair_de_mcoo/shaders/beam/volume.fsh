#version 330 core
#include "optics/receiver.glsl"

in vec3 vCamRelPos;
out vec4 fragColor;
uniform bool uHdrCapture;
uniform float uLaserBloomGain;
uniform float uLaserCoreIntensity;
uniform float uLaserStartRadius;
uniform vec4 uStartSurface, uStartDivider, uEndSurface, uEndDivider;

uniform sampler2D uSceneDepth;
uniform sampler2D uFullDepth;
uniform int uPromoteFullDepth;
uniform int uMirrorPass;
uniform sampler2D uMirrorData;
uniform sampler3D uVoxelTex;
uniform sampler2D uOccCutTex;
uniform sampler2D uOccCol1Tex;
uniform sampler2D uOccCol2Tex;
uniform sampler2D uSceneColor;
uniform mat4 uInvView;
uniform int uHasVoxelGrid;
uniform vec3 uCamMinusVoxelMin;
uniform ivec3 uVoxelSize;
uniform ivec3 uTexelBase;
uniform vec2 uResolution;
uniform int uReverseZ;
uniform mat4 uInvProj;
uniform vec3 uFogColor;
uniform float uSoftDepth;
uniform float uIntensity;
uniform float uMaxOpacity;
uniform float uEdgeSharpness;
uniform vec4 uProfile; // inner/outer slope ratio, focus, flux compensation, moving head
uniform int uHasOcclusion;
uniform int uSurfaceLightEnabled;
uniform float uSurfaceLightIntensity;
uniform float uTime;
uniform float uWaterScatterBoost;
uniform int uBeamUnderwater;
uniform int uHasClipPlane;
uniform vec4 uClipPlane;
uniform int uHasClipPlane2;
uniform vec4 uClipPlane2;
uniform int uGlassInterior;
uniform vec3 uCamWorld;

uniform vec3 uApex;
uniform vec3 uAxis;
uniform vec3 uSide;
uniform vec3 uSide2;
uniform float uCosHalf;
uniform float uTanHalf;
uniform float uConeLen;
uniform float uAxialStart;
uniform float uAxialOrigin;
uniform float uBrightness;
uniform vec3 uBaseColor;
uniform vec3 uWorldOriginCamRel;
uniform float uAxialPathOffset;
uniform float uTotalRange;
uniform float uNormOverride;
uniform float uApertureRadius;
uniform float uAspectY;

const float INF = 1.0e6;
const ivec3 VOXEL_MASK = ivec3(255, 255, 255);

int voxelCode(ivec3 local) {
    ivec3 texel = (local + uTexelBase) & VOXEL_MASK;
    vec2 rg = texelFetch(uVoxelTex, texel, 0).rg;
    return int(floor(rg.r * 255.0 + 0.5)) + (int(floor(rg.g * 255.0 + 0.5)) << 8);
}

int sampleWorldVoxel(vec3 camRelPos) {
    if (uHasVoxelGrid == 0) {
        return 0;
    }
    ivec3 local = ivec3(floor(uCamMinusVoxelMin + camRelPos));
    if (any(lessThan(local, ivec3(0))) || any(greaterThanEqual(local, uVoxelSize))) {
        return 0;
    }
    return voxelCode(local);
}

// Trace from the reflecting surface to the cone, including the gap before
// tEnter. A fixed sample count skips thin roofs as the cone exit moves away.
float mirrorBlocker(vec3 origin, vec3 dir, float limit) {
    vec3 ro = uCamMinusVoxelMin + origin;
    vec3 stepDir = mix(vec3(-1.0), vec3(1.0), greaterThanEqual(dir, vec3(0.0)));
    vec3 delta = 1.0 / max(abs(dir), vec3(1e-8));
    vec3 inv = stepDir * delta;
    vec3 a = -ro * inv, b = (vec3(uVoxelSize) - ro) * inv;
    vec3 lo = min(a, b), hi = max(a, b);
    float t = max(0.0, max(lo.x, max(lo.y, lo.z)));
    float end = min(limit, min(hi.x, min(hi.y, hi.z)));
    if (end <= t) return INF;

    ivec3 cell = clamp(ivec3(floor(ro + dir * (t + 1e-5))), ivec3(0), uVoxelSize - 1);
    vec3 boundary = vec3(cell) + max(stepDir, vec3(0.0));
    vec3 next = (boundary - ro) * inv;
    // Each step crosses at least one face of the 256^3 grid. Advance tied
    // axes together to avoid false blockers at an exact edge or corner.
    for (int i = 0; i < 768; ++i) {
        if (voxelCode(cell) == 1) return t;
        t = min(next.x, min(next.y, next.z));
        if (t >= end) break;
        vec3 axes = step(next, vec3(t));
        cell += ivec3(axes * stepDir);
        if (any(lessThan(cell, ivec3(0))) || any(greaterThanEqual(cell, uVoxelSize))) break;
        next += axes * delta;
    }
    return INF;
}

// Match the 8/9-block surface used by occlusion.fsh. A midpoint switching
// medium for a whole interval creates stripes at shallow water crossings.
float waterFraction(vec3 p, float verticalSpan) {
    if (uHasVoxelGrid == 0) return float(uBeamUnderwater != 0);
    float y = uCamMinusVoxelMin.y + p.y;
    float surface = floor(y + 0.5 + 1.0 / 9.0) - 1.0 / 9.0;
    float depth = surface - y;
    // This probe resolves the closest voxel top only. Reach full coverage
    // before the nearest candidate changes, even on a multi-block step.
    float footprint = clamp(verticalSpan, 0.02, 1.0);
    if (abs(depth) <= max(0.5 * footprint, 1.0 / 9.0)) {
        vec3 atSurface = p + vec3(0.0, depth, 0.0);
        if (sampleWorldVoxel(atSurface) == 19 && sampleWorldVoxel(atSurface + vec3(0.0, 0.15, 0.0)) != 19) {
            return clamp(0.5 + depth / footprint, 0.0, 1.0);
        }
    }
    return float(sampleWorldVoxel(p) == 19);
}

#include "optics/water.glsl"
#include "optics/attenuation.glsl"
#include "beam/emitter.glsl"

/**
 * Evaluate a single occlusion-map texel with texelFetch BEFORE any spatial
 * filtering. Hardware GL_LINEAR on uOccCutTex would linearly mix real glass
 * distances (~4 blocks) with NO_CROSSING (1e6), snapping smoothstep to 0 and
 * causing blocky staircases and seam glitches on stained-glass edges.
 */
void evalOccTexel(ivec2 tc, ivec2 maxTc, float axial, float shadowLow, float shadowHigh,
                  out float vis, out vec3 tint, out float coverage) {
    ivec2 c = clamp(tc, ivec2(0), maxTc);
    vec4 occ = texelFetch(uOccCutTex, c, 0);
    vis = 1.0 - smoothstep(occ.r + shadowLow, occ.r + shadowHigh, axial);
    // The common case has no filtered edge, split or glass in front of
    // this sample. Exit before the extra fetches inside the ray marching loop.
    coverage = vis;
    tint = vec3(1.0);
    if (occ.a == 1.0 && axial <= occ.g - 0.18) return;
    // Only partial entity silhouettes need an extra fetch. Test the entity
    // and the block independently so that thin items cannot leak light through walls.
    if (occ.a < 0.0) {
        float hits = floor(-0.5 * occ.a);
        occ.a = -occ.a - 2.0 * hits;
        float z = texelFetch(uOccCol2Tex, c, 0).a;
        float entityVis = 1.0 - smoothstep(z + shadowLow, z + shadowHigh, axial);
        vis = mix(vis, min(vis, entityVis), 0.25 * hits);
        coverage = vis;
    }
    // Keep full power upstream of the pane. The legacy CPU map always has a=1.
    if (occ.a < 1.0) {
        float split = texelFetch(uOccCol1Tex, c, 0).a;
        vis *= mix(1.0, occ.a, smoothstep(split - 0.18, split + 0.18, axial));
    }
    // Crossing distances are ordered. Only fetch a layer when it contributes.
    if (axial <= occ.g - 0.18) return;
    float k0 = smoothstep(occ.g - 0.18, occ.g + 0.18, axial);
    tint = mix(tint, texelFetch(uOccCol1Tex, c, 0).rgb, k0);
    if (axial <= occ.b - 0.18) return;
    float k1 = smoothstep(occ.b - 0.18, occ.b + 0.18, axial);
    tint = mix(tint, texelFetch(uOccCol2Tex, c, 0).rgb, k1);
}

void evalOccTexel(ivec2 tc, ivec2 maxTc, float axial, float shadowLow, float shadowHigh,
                  out float vis, out vec3 tint) {
    float coverage;
    evalOccTexel(tc, maxTc, axial, shadowLow, shadowHigh, vis, tint, coverage);
}

/** Post-evaluation 2x2 bilinear filter for volumetric ray-marching samples. */
void sampleOccBilinear(vec2 occUv, float axial, float penumbra,
                       out float vis, out vec3 tint) {
    ivec2 texSz = textureSize(uOccCutTex, 0);
    ivec2 maxTc = texSz - ivec2(1);
    vec2 fCoord = occUv * vec2(texSz) - vec2(0.5);
    ivec2 base = ivec2(floor(fCoord));
    vec2 f = clamp(fCoord - vec2(base), vec2(0.0), vec2(1.0));
    float v00, v10, v01, v11;
    vec3 c00, c10, c01, c11;
    evalOccTexel(base + ivec2(0, 0), maxTc, axial, -penumbra, penumbra, v00, c00);
    evalOccTexel(base + ivec2(1, 0), maxTc, axial, -penumbra, penumbra, v10, c10);
    evalOccTexel(base + ivec2(0, 1), maxTc, axial, -penumbra, penumbra, v01, c01);
    evalOccTexel(base + ivec2(1, 1), maxTc, axial, -penumbra, penumbra, v11, c11);
    float w00 = (1.0 - f.x) * (1.0 - f.y);
    float w10 = f.x * (1.0 - f.y);
    float w01 = (1.0 - f.x) * f.y;
    float w11 = f.x * f.y;
    vis = v00 * w00 + v10 * w10 + v01 * w01 + v11 * w11;
    tint = c00 * w00 + c10 * w10 + c01 * w01 + c11 * w11;
}

// The soft contact fade of a wide spotlight would erase a thin beam near its target.
float contactDepth() {
    return uTanHalf == 0.0 ? min(uSoftDepth, 0.25 * uApertureRadius) : uSoftDepth;
}

float beamRadius(float axial) {
    if (uTanHalf != 0.0) return max(uTanHalf * axial, 1.0e-4);
    if (uLaserStartRadius <= 0.0) return uApertureRadius;
    return mix(uLaserStartRadius, uApertureRadius, clamp(axial / uConeLen, 0.0, 1.0));
}

// Premultiply tint by visibility before integrating a shadow or glass edge.
vec4 beamVisibility(vec3 rel, float remaining, bool refine) {
    float a = max(dot(rel, uAxis), 1.0e-4);
    vec2 disk = vec2(dot(rel, uSide), dot(rel, uSide2) / max(uAspectY, 0.25));
    vec2 uv = 0.5 + 0.5 * disk / beamRadius(a);
    float penumbra = uTanHalf == 0.0 ? 0.025 : 0.30 + 0.035 * a;
    float vis;
    vec3 tint;
    if (refine) {
        // The filtered endpoints already locate the transition. Only probe
        // one texel per bisection, without repeating the full scattering math.
        ivec2 size = textureSize(uOccCutTex, 0);
        evalOccTexel(ivec2(uv * vec2(size)), size - 1, a, -penumbra, penumbra, vis, tint);
    } else {
        sampleOccBilinear(uv, a, penumbra, vis, tint);
    }
    vis *= smoothstep(0.0, contactDepth(), remaining);
    return vec4(tint * vis, vis);
}

float contrast(vec4 a, vec4 b) {
    vec4 d = abs(b - a);
    return max(max(d.x, d.y), max(d.z, d.w));
}

// Bisect the higher-contrast half and integrate the other half immediately.
// The two endpoints are shared with neighbouring intervals.
vec4 intervalVisibility(vec3 origin, vec3 dir, float sceneDist, float lo, float hi,
                        vec4 left, vec4 right) {
    vec4 sum = vec4(0.0);
    float weight = 0.5;
    for (int j = 0; j < 3; ++j) {
        // At the scene surface both endpoints can be dark even though
        // the penumbra and the contact fade overlap inside the interval.
        if (contrast(left, right) < 0.06 && (j > 0 || sceneDist - hi > contactDepth())) break;
        float mid = 0.5 * (lo + hi);
        vec4 center = beamVisibility(origin + mid * dir, sceneDist - mid, true);
        weight *= 0.5;
        if (contrast(left, center) > contrast(center, right)) {
            sum += (center + right) * weight;
            hi = mid;
            right = center;
        } else {
            sum += (left + center) * weight;
            lo = mid;
            left = center;
        }
    }
    return sum + (left + right) * weight;
}

/** C2-continuous non-negative Cubic B-Spline weights on offsets {-1, 0, +1, +2}. */
vec4 bsplineWeights(float t) {
    float t2 = t * t;
    float t3 = t2 * t;
    float omt = 1.0 - t;
    return vec4(
        (omt * omt * omt) / 6.0,
        (3.0 * t3 - 6.0 * t2 + 4.0) / 6.0,
        (-3.0 * t3 + 3.0 * t2 + 3.0 * t + 1.0) / 6.0,
        t3 / 6.0
    );
}

/**
 * Filter visibility and stained-glass tint with a 4x4 cubic B-spline after
 * evaluating each tap's subpixel coverage and depth transitions.
 */
void sampleOccSmoothSurface(vec2 occUv, float axial, float shadowBias,
                            out float vis, out vec3 tint) {
    ivec2 texSz = textureSize(uOccCutTex, 0);
    ivec2 maxTc = texSz - ivec2(1);
    vec2 fCoord = occUv * vec2(texSz) - vec2(0.5);
    ivec2 base = ivec2(floor(fCoord));
    vec2 f = clamp(fCoord - vec2(base), vec2(0.0), vec2(1.0));
    vec4 wx = bsplineWeights(f.x);
    vec4 wy = bsplineWeights(f.y);
    float sumVis = 0.0;
    vec3 sumTint = vec3(0.0);
    for (int dy = -1; dy <= 2; dy++) {
        float wRow = wy[dy + 1];
        for (int dx = -1; dx <= 2; dx++) {
            float w = wRow * wx[dx + 1];
            float v, coverage;
            vec3 c;
            evalOccTexel(base + ivec2(dx, dy), maxTc, axial,
                    shadowBias, shadowBias + 1.0, v, c, coverage);
            sumVis += coverage * w;
            sumTint += c * (v * w);
        }
    }
    vis = clamp(sumVis, 0.0, 1.0);
    tint = sumTint / max(sumVis, 1e-6);
}

// Work in the radial plane to avoid subtracting two large squared distances.
// At total reflection both cylinders stay inside the medium. The tangent plane
// normal bisects their directions, assigning each half of the overlap to one leg.
bool clipLaserHalfSpace(vec4 plane, vec3 ro, vec3 rd, bool exclusive, inout float lo, inout float hi) {
    float origin = dot(plane.xyz, ro) + plane.w;
    float slope = dot(plane.xyz, rd);
    if (abs(slope) < 1e-8) return exclusive ? origin > 0.0 : origin >= 0.0;
    float t = -origin / slope;
    if (slope > 0.0) lo = max(lo, t);
    else hi = min(hi, t);
    return hi > lo;
}

bool intersectLaser(vec3 ro, vec3 rd, out float t0, out float t1) {
    vec3 q = ro - uApex;
    float z = dot(q, uAxis);
    float dz = dot(rd, uAxis);
    t0 = 0.0;
    t1 = 1e9;
    if (abs(dz) < 1e-7) {
        if (z < 0.0 || z > uConeLen) return false;
    } else {
        float a = -z / dz, b = (uConeLen - z) / dz;
        t0 = max(t0, min(a, b));
        t1 = max(a, b);
    }
    if (uLaserStartRadius > 0.0) {
        if (dot(uStartSurface.xyz, uStartSurface.xyz) > 0.0) {
            if (!clipLaserHalfSpace(uStartSurface, ro, rd, false, t0, t1)) return false;
            if (!clipLaserHalfSpace(uStartDivider, ro, rd, false, t0, t1)) return false;
        }
        if (dot(uEndSurface.xyz, uEndSurface.xyz) > 0.0) {
            if (!clipLaserHalfSpace(uEndSurface, ro, rd, false, t0, t1)) return false;
            if (!clipLaserHalfSpace(-uEndDivider, ro, rd, true, t0, t1)) return false;
        }
    }
    vec2 o = vec2(dot(q, uSide), dot(q, uSide2));
    vec2 d = vec2(dot(rd, uSide), dot(rd, uSide2));
    float dd = dot(d,d);
    float r2 = uApertureRadius * uApertureRadius;
    if (dd < 1e-14) return dot(o,o) < r2 && t1 > t0;
    float mid = -dot(o,d) / dd;
    vec2 closest = o + mid * d;
    float h2 = r2 - dot(closest, closest);
    if (h2 <= 0.0) return false;
    float halfSpan = sqrt(h2 / dd);
    t0 = max(t0, mid - halfSpan);
    t1 = min(t1, mid + halfSpan);
    return t1 > t0;
}

/**
 * Closed-form ray / single-nappe cone intersection.
 * Cone: apex + axis*a for a in [axialMin, uConeLen], radius = tanHalf * a.
 * Starting at axialMin = max(0, uAxialStart) clips off the virtual cone tail
 * behind finite-radius lamp mouths (e.g. aircraft nose lights) so light never
 * leaks backward into the cockpit.
 */
bool intersectCone(vec3 ro, vec3 rd, float axialMin, out float tEnter, out float tExit) {
    float coneLen = max(uConeLen, axialMin + 0.001);
    // Compress only the incidence-plane component into a canonical circular cone,
    // then recover exact world ray distances by dividing by dScale.
    float invAY = 1.0 / max(uAspectY, 0.25);
    vec3 relO = ro - uApex;
    vec3 oScaled = relO + uSide2 * (dot(relO, uSide2) * (invAY - 1.0));
    vec3 dRaw = rd + uSide2 * (dot(rd, uSide2) * (invAY - 1.0));
    float dScale = length(dRaw);
    float invDScale = 1.0 / max(dScale, 1.0e-6);
    vec3 dScaled = dRaw * invDScale;
    vec3 co = oScaled;
    float dv = dot(dScaled, uAxis);
    float cov = dot(co, uAxis);
    float dco = dot(dScaled, co);
    float coco = dot(co, co);
    float cos2 = uCosHalf * uCosHalf;

    // Axial slab a in [axialMin, coneLen]. The camera can be anywhere, so the
    // far bound starts at +INF (not coneLen).
    float s0 = 0.0;
    float s1 = INF;
    if (abs(dv) < 1.0e-6) {
        if (cov < axialMin || cov > coneLen) {
            return false;
        }
    } else {
        float ta = (axialMin - cov) / dv;
        float tb = (coneLen - cov) / dv;
        s0 = max(s0, min(ta, tb));
        s1 = min(s1, max(ta, tb));
        if (s1 <= s0) {
            return false;
        }
    }

    // Lateral quadric: q(t) = a t^2 + 2 b t + c, inside when q >= 0.
    float a = dv * dv - cos2;
    float b = dv * cov - dco * cos2;
    float c = cov * cov - coco * cos2;
    float disc = b * b - a * c;

    if (a > 1.0e-7) {
        if (disc > 0.0) {
            float sq = sqrt(disc);
            float r0 = (-b - sq) / a;
            float r1 = (-b + sq) / a;
            float lo = min(r0, r1);
            float hi = max(r0, r1);
            float lenA = min(s1, lo) - s0;
            float lenB = s1 - max(s0, hi);
            if (lenA >= lenB) {
                s1 = min(s1, lo);
            } else {
                s0 = max(s0, hi);
            }
        }
    } else if (a < -1.0e-7) {
        if (disc <= 0.0) {
            return false;
        }
        float sq = sqrt(disc);
        float r0 = (-b - sq) / a;
        float r1 = (-b + sq) / a;
        s0 = max(s0, min(r0, r1));
        s1 = min(s1, max(r0, r1));
    } else {
        if (abs(b) < 1.0e-9) {
            if (c < 0.0) {
                return false;
            }
        } else if (b > 0.0) {
            s0 = max(s0, -c / (2.0 * b));
        } else {
            s1 = min(s1, -c / (2.0 * b));
        }
    }

    tEnter = s0 * invDScale;
    tExit = s1 * invDScale;
    return tExit > tEnter + 1.0e-4;
}

bool isTransmissiveCode(int c) {
    return c >= 2 && c <= 19;
}

bool nearTransmissiveBlock(vec3 p, vec3 rd) {
    if (isTransmissiveCode(sampleWorldVoxel(p + rd * 0.04))
            || isTransmissiveCode(sampleWorldVoxel(p - rd * 0.04))) {
        return true;
    }
    const float eps = 0.06;
    return isTransmissiveCode(sampleWorldVoxel(p + vec3(eps, 0.0, 0.0)))
            || isTransmissiveCode(sampleWorldVoxel(p - vec3(eps, 0.0, 0.0)))
            || isTransmissiveCode(sampleWorldVoxel(p + vec3(0.0, 0.0, eps)))
            || isTransmissiveCode(sampleWorldVoxel(p - vec3(0.0, 0.0, eps)))
            || isTransmissiveCode(sampleWorldVoxel(p + vec3(0.0, eps, 0.0)))
            || isTransmissiveCode(sampleWorldVoxel(p - vec3(0.0, eps, 0.0)));
}

void main() {
    vec2 screenUv = gl_FragCoord.xy / uResolution;

    // Real Euclidean scene distance (exact under wide FOV, no z-delta hack).
    // Players (and 3D Skin Layers) render in entityTranslucent so they exist ONLY in
    // depthtex0 (uFullDepth), NOT depthtex1 (uSceneDepth). Compare both depths and
    // consult the 3D voxel grid: transmissive glass/water (clear glass 2, stained glass
    // 3..18, water 19 -> all in 2..19) keeps depthtex1, while translucent entities/
    // players in air (code < 2) promote to depthtex0!
    vec4 mirror = vec4(0.0);
    if (uMirrorPass != 0) {
        mirror = texelFetch(uMirrorData, ivec2(gl_FragCoord.xy), 0);
        if (mirror.a < 0.025 || mirror.a >= 1.0 || dot(mirror.rgb,mirror.rgb) < 0.8) discard;
        // Complementary writes sqrt(Fresnel * fog visibility) to colortex4.
        mirror.a *= mirror.a;
    }
    float dFull = texture(uFullDepth, screenUv).r;
    float dOpaque = uMirrorPass != 0 ? dFull : texture(uSceneDepth, screenUv).r;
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
    if (uMirrorPass == 0 && uPromoteFullDepth != 0 && !fullSky) {
        vec3 fullViewPos = fullView.xyz / fullView.w;
        float tFull = length(fullViewPos);
        if (tFull + 0.04 < tScene) {
            vec3 pFull = (uInvView * vec4(fullViewPos, 1.0)).xyz;
            vec3 dirToFull = normalize(pFull - camOrigin);
            // code in [2..19] means clear glass (2), stained glass (3..18), or water (19)
            // -> keep depthtex1. Probe a tiny 0.06-block cross around pFull so grazing
            // glass block corners/silhouettes never misclassify as translucent players!
            if (!nearTransmissiveBlock(pFull, dirToFull)) {
                sceneViewPos = fullViewPos;
                tScene = tFull;
                isSky = false;
            }
        }
    }

    // ---- deferred surface reconstruction (camera-relative world) ----
    // Evaluated before any discard so the 2x2 quad derivatives stay well
    // defined for every fragment of the tile. Uses full inverse gbufferModelView
    // so 3-axis roll/pitch and cockpit head offsets stay pixel-locked.
    vec3 pSurf = (uInvView * vec4(sceneViewPos, 1.0)).xyz;
    vec3 nRaw = cross(dFdx(pSurf), dFdy(pSurf));
    float nLen = length(nRaw);
    vec3 nSurf = nLen > 1.0e-8 ? nRaw / nLen : vec3(0.0, 1.0, 0.0);
    if (dot(nSurf, camOrigin - pSurf) < 0.0) {
        nSurf = -nSurf;
    }
    // Reject silhouettes and depth cliffs: derivatives across two surfaces
    // would give a nonsense normal.
    float depthJump = max(abs(dFdx(tScene)), abs(dFdy(tScene)));
    bool surfaceOk = !isSky && nLen > 1.0e-8
            && depthJump < 1.0 + tScene * 0.03
            && !any(isnan(nSurf));

    float axialMin = max(0.0, uAxialStart);
    float axialOrigin = max(0.0, uAxialOrigin);
    bool editable = uEmitter.x > .5;
    vec3 rayDir;
    if (uMirrorPass != 0) {
        if (isSky || tScene < 0.35) discard;
        vec3 n = normalize(mirror.rgb);
        vec3 incident = normalize(pSurf - camOrigin);
        if (dot(incident, n) >= 0.0) discard;
        rayDir = reflect(incident, n);
        camOrigin = pSurf + n * 0.025;
        tScene = 1.0e9;
    } else if (editable) {
        vec4 ray = uInvProj*vec4(ndcXY,0,1);
        rayDir = normalize(mat3(uInvView)*ray.xyz);
    } else {
        rayDir = normalize(vCamRelPos - camOrigin);
    }
    float tEnter;
    float tExit;
    bool laser = !editable && uTanHalf == 0.0;
    if (isPoint()) {
        if (!sphereInterval(camOrigin,rayDir,tEnter,tExit)) discard;
    } else if (isPanel()) {
        if (!panelBounds(camOrigin,rayDir,tEnter,tExit)) discard;
    } else if (laser) {
        if (!intersectLaser(camOrigin, rayDir, tEnter, tExit)) discard;
    } else if (!intersectCone(camOrigin, rayDir, axialMin, tEnter, tExit)) {
        discard;
    }
    tEnter = max(tEnter, 0.0);
    if (uMirrorPass != 0 && uHasVoxelGrid != 0) {
        tScene = mirrorBlocker(camOrigin, rayDir, tExit);
    }
    tExit = min(tExit, tScene);
    if (tExit <= tEnter) {
        discard;
    }

    // ---- analytic clip planes: dot(p, n) + w >= 0 (camera-relative) ----
    // Primary and refracted/reflected cones join exactly at the water or glass
    // interface with zero double-bright seam. The optional second plane bounds
    // a glass-interior segment between its entry and exit faces.
    if (uHasClipPlane != 0) {
        float clipF0 = dot(camOrigin, uClipPlane.xyz) + uClipPlane.w;
        float clipFd = dot(rayDir, uClipPlane.xyz);
        if (abs(clipFd) < 1.0e-6) {
            if (clipF0 < 0.0) {
                discard;
            }
        } else {
            float clipT = -clipF0 / clipFd;
            if (clipFd > 0.0) {
                tEnter = max(tEnter, clipT);
            } else {
                tExit = min(tExit, clipT);
            }
            if (tExit <= tEnter) {
                discard;
            }
        }
    }
    if (uHasClipPlane2 != 0) {
        float clipF0b = dot(camOrigin, uClipPlane2.xyz) + uClipPlane2.w;
        float clipFdb = dot(rayDir, uClipPlane2.xyz);
        if (abs(clipFdb) < 1.0e-6) {
            if (clipF0b < 0.0) {
                discard;
            }
        } else {
            float clipTb = -clipF0b / clipFdb;
            if (clipFdb > 0.0) {
                tEnter = max(tEnter, clipTb);
            } else {
                tExit = min(tExit, clipTb);
            }
            if (tExit <= tEnter) {
                discard;
            }
        }
    }

    // Distribute the same integration budget along the visible chord. More
    // samples near the lamp resolve the rapid change of shadow UV (1/axial).
    float span = tExit - tEnter;
    float slope = isPoint() ? 0.0 : dot(rayDir, uAxis);
    // Clear-air backscatter is weaker when looking down the beam from the lamp.
    // Apply continuously along the chord, including beyond the footprint edge.
    float airScatter = (uMirrorPass != 0 || uBeamUnderwater != 0 || uGlassInterior != 0)
            ? 1.0 : 1.0 - 0.91 * smoothstep(0.03, 0.82, slope);
    // Retain a bright core even looking down a parallel shaft.
    if (laser) airScatter = max(airScatter, 0.58);
    // The front disk is visible only along an unobstructed ray reaching the mouth.
    // Leave the existing block-display bloom and soft-roll the emission with the beam.
    float face = 0.0;
    if ((!laser || uAxialPathOffset == 0.0) && uApertureRadius > 0.0 && slope < -0.001 && uMirrorPass == 0) {
        vec3 src = camOrigin - uWorldOriginCamRel;
        float tFace = -dot(src, uAxis) / slope;
        if (tFace > 0.0 && tFace <= tScene + 0.002 &&
                (fullSky || tFace <= length(fullView.xyz / fullView.w) + 0.002)) {
            float r = length(src + rayDir * tFace) / uApertureRadius;
            face = (1.0 - smoothstep(0.96, 1.0, r)) * uBrightness;
        }
    }
    float start = dot(camOrigin - uApex, uAxis) + slope * tEnter;
    float end = start + slope * span;
    float ratio = editable ? 1.0 : sqrt((max(start, 0.0) + 1.0) / (max(end, 0.0) + 1.0));
    // Through the water surface the observer sees a refracted sky,
    // not an uninterrupted chord of luminous air. Keep the submerged
    // portion of the chord independent of the sky depth attachment.
    float eyeWet = isPanel() && uMirrorPass == 0 ? waterFraction(camOrigin, .10) : 0.0;
    // The edge of Snell's window is at cos(theta) ~= .661. Soften
    // it over the range of surface slopes rather than drawing a circle.
    float window = smoothstep(.54, .80, rayDir.y);
    float airThroughSurface = mix(1.0, .035 + .16*window, eyeWet);
    // Only an observer above the interface looking down has a dry
    // prefix. Near-grazing upward rays are wet along the entire chord.
    float surfaceT = uEmitter.w > 0.0 && rayDir.y < -.00001
            ? max(0.0, (camOrigin.y-uApex.y+uEmitter.w)/-rayDir.y) : 0.0;
    // Very near the eye, all directions share essentially the same crest.
    // Keep a little of that common scatter, then recover the full curtain
    // continuously. Limit the transition by both water depth and panel size
    // so a small light or a shallow pool still has a visible shaft.
    float eyeDepth = max(0.0, uApex.y - camOrigin.y - uEmitter.w);
    float clearPath = min(10.0, .75 * min(eyeDepth, min(uEmitter.y, uEmitter.z)));
    float nearField = eyeWet * smoothstep(0.0, 1.0, clearPath);
    float invPath = 1.0 / max(clearPath, .001);
    float prev = tEnter;
    // The emitter supplies its resolved primary/accent RGB. Keep the warm core
    // and cool rim for white light without tinting user-selected colours twice.
    float sourcePeak = max(uBaseColor.r, max(uBaseColor.g, uBaseColor.b));
    float sourceLow = min(uBaseColor.r, min(uBaseColor.g, uBaseColor.b));
    float coloredLamp = smoothstep(0.08, 0.42, (sourcePeak - sourceLow) / max(sourcePeak, 1e-4));
    vec3 origin = camOrigin - uApex;
    vec4 left = vec4(1.0);
    if (!editable && uHasOcclusion != 0) left = beamVisibility(origin + tEnter * rayDir, tScene - tEnter, false);
    vec3 accum = vec3(0.0);
    float tintedEnergy = 0.0;

    // Cluster near both ends when looking along the axis. A continuous
    // warp avoids a visible ring where a discrete sample mode would switch.
    float cluster = isPoint() ? 0.0 : smoothstep(0.15, 0.85, abs(slope));
    int intervals = editable ? 24 + 6*int(uPhotometry.w) : BEAM_INTERVALS;
    if (isPanel()) intervals += min(int(ceil(span)),12*int(uPhotometry.w));
    if (uIntensity <= 0.0 || (editable && uPhotometry.x <= 0.0)) intervals = 0;
    float noise = fract(52.982*fract(dot(floor(gl_FragCoord.xy),vec2(.06711056,.00583715))));
    for (int k = 0; k < intervals; k++) {
        float s = float(k + 1) / float(intervals);
        s = mix(s, smoothstep(0.0, 1.0, s), cluster);
        float next = k == intervals - 1 ? tExit : tEnter + span * (s * ratio / mix(1.0, ratio, s));
        float dt = next - prev;
        float t = prev + (editable ? fract(noise+float(k)*.618034) : .5)*dt;
        vec3 tint = vec3(1.0);
        float occMask = smoothstep(0.0, contactDepth(), tScene - t);
        if (!editable && uHasOcclusion != 0) {
            vec4 right = beamVisibility(origin + next * rayDir, tScene - next, false);
            vec4 integrated = intervalVisibility(origin, rayDir, tScene, prev, next, left, right);
            left = right;
            occMask = integrated.a;
            tint = integrated.rgb / max(occMask, 1.0e-6);
        }
        prev = next;
        if (occMask <= 0.0) continue;
        vec3 p = camOrigin + t * rayDir;
        vec3 rel = p - uApex;
        float axial, rNorm, maxR;
        float immersed = 0.0;
        vec3 incident = uAxis;
        if (editable) {
            vec2 uv;
            float travel;
            if (!emitterCoords(rel,axial,rNorm,uv,travel,immersed,incident)) continue;
            maxR = emitterRadius(axial);
            tint = emitterShadow(uv,travel,immersed>0.0,false);
            if (max(max(tint.r,tint.g),tint.b)<=.00001) continue;
        } else {
            axial = dot(rel,uAxis);
            if (!laser && axial < axialMin + .0001) continue;
            vec3 perp = rel-uAxis*axial;
            maxR = beamRadius(axial);
            rNorm = length(vec2(dot(perp,uSide),dot(perp,uSide2)/max(uAspectY,.25)))/maxR;
            if (rNorm>=1.0) continue;
        }

        // ---- natural white -> cool rim, vivid stained-glass hues ----
        float tintPeak = max(max(tint.r, tint.g), tint.b);
        float tintMin = min(min(tint.r, tint.g), tint.b);
        float tintSat = (tintPeak - tintMin) / max(tintPeak, 1.0e-4);
        vec3 warmWhite = vec3(1.0, 0.96, 0.87);
        vec3 rimWhite = vec3(0.88, 0.93, 1.0);
        vec3 naturalWhite = mix(warmWhite, rimWhite, smoothstep(0.0, 1.0, rNorm));
        float isTinted = max(smoothstep(0.08, 0.40, tintSat), 1.0 - smoothstep(0.65, 0.92, tintPeak));
        tint = mix(naturalWhite, tint, max(isTinted, coloredLamp));
        tint *= uBaseColor;

        // ---- underwater volumetric scattering + animated caustic curtain ----
        float water = immersed > 0.0 ? 1.0 : waterFraction(p, abs(rayDir.y) * dt);
        vec3 scatter = vec3(airScatter * airThroughSurface);
        // Distance budget is anchored at the lamp mouth plane (uAxialOrigin), NOT
        // at the extended cone-tail bound uAxialStart: otherwise the virtual tail
        // behind a tilted water/glass mouth would restart the axial falloff.
        float distFromStart = max(axial - axialOrigin, 0.0);
        if (water > 0.0) {
            vec3 waterTint = mix(vec3(1.0), vec3(0.62, 0.94, 1.00), 0.45);
            float wetDistance = immersed > 0.0 ? immersed : distFromStart;
            float boost;
            if (immersed > 0.0) {
                vec2 entry = (p + uCamWorld).xz - incident.xz * immersed;
                float viewWater = max(t-surfaceT, 0.0);
                float focus = waveFocus(entry);
                boost = uWaterScatterBoost * exp(-.032 * immersed - .048 * viewWater) * focus;
                float separation = smoothstep(.1, 1.0, t * invPath);
                boost *= mix(1.0, .035 + .90 * separation, nearField);
                waterTint = vec3(.61, .90, 1.0);
            } else {
                boost = waterScattering(p, wetDistance);
                if (eyeWet > 0.0) boost *= exp(-.048 * eyeWet * t);
            }
            scatter = mix(scatter, waterTint * boost, water);
        }

        // See BeamProfile.weight. The emitting face and the angular envelope
        // are independent, so softening the edge never widens the lamp mouth.
        if (uGlassInterior != 0) tint = mix(tint, tint * vec3(0.88, 0.97, 1.05), 0.35);
        float rim = 1.0 - smoothstep(uProfile.x, 1.0, rNorm);
        float hotspot = 1.0 - smoothstep(0.0, 0.62, rNorm);
        float lens = 1.0 + uProfile.y * mix(0.36 * hotspot - 0.08, 1.28 * hotspot - 0.18, uProfile.w);
        float radial = uProfile.z * rim * (1.0 - 0.24 * rNorm * rNorm) * lens;
        if (laser) {
            // Only the shared bloom pass supplies the halo.
            radial = 1.0 - smoothstep(0.78, 1.0, rNorm);
        }

        // Seamless axial attenuation across refracted/reflected interfaces:
        // continue the ORIGINAL lamp's distance budget with zero brightness jump.
        float trueDist = uAxialPathOffset + distFromStart;
        float u = clamp(trueDist / max(uTotalRange, 1.0), 0.0, 1.0);
        float muzzleFade = (uApertureRadius > 0.0 || uAxialPathOffset > 0.01) ? 1.0 : smoothstep(0.0, 0.025, u);
        float axialFalloff = laser ? 1.0 - smoothstep(0.98, 1.0, u) : muzzleFade * beamFalloff(u);

        // Sectional flux normalisation using the effective elliptical radius:
        // a grazing stretched cone must not boost its own brightness.
        float effR = maxR * sqrt(max(uAspectY, 0.25));
        float spreadNorm = 1.0 / max(0.85, 0.55 + effR * 0.55);

        // The editor's volume slider is a source multiplier. Shape affects
        // the cross section above, never the extinction or exposure curve.
        if (isPoint()) radial = 1.0;
        if (editable) spreadNorm *= uPhotometry.x;
        vec3 sampleLight = tint * radial * axialFalloff * occMask * dt * spreadNorm * scatter;
        accum += sampleLight;
        // Weight glass by its visible contribution when a ray crosses a tint boundary.
        tintedEnergy += dot(sampleLight, vec3(1.0)) * smoothstep(0.02, 0.16, tintSat);
    }

    float norm = (uNormOverride > 0.01) ? uNormOverride : max(0.45, uTanHalf * 2.5 + 0.35);
    vec3 radiance = accum * (uBrightness / norm) * uIntensity;

    // Fade only the low-saturation haze towards the fog colour.
    float peak = max(max(radiance.r, radiance.g), radiance.b);
    float minc = min(min(radiance.r, radiance.g), radiance.b);
    float saturation = (peak - minc) / max(peak, 1.0e-4);
    radiance = mix(radiance, uFogColor * peak, 0.10 * (1.0 - saturation));

    // ---- Beer-Lambert transmission cap ----
    // Underwater beams stay translucent/crystal-clear so the riverbed and
    // caustic filaments remain visible through the water column.
    float beamOpacity = (uBeamUnderwater != 0)
            ? min(uMaxOpacity * 0.68, 0.42)
            : uMaxOpacity;
    if (uGlassInterior != 0) {
        // Match air-beam opacity closely so glass walls don't show a dark grey dip.
        beamOpacity = uMaxOpacity * 0.92;
    }
    // A shared highlight rolloff keeps a bright coloured beam from bleaching to white.
    vec3 huePreserved = radiance * ((1.0 - exp(-peak)) / max(peak, 1e-6));
    float glassShare = clamp(tintedEnergy / max(dot(accum, vec3(1.0)), 1e-6), 0.0, 1.0);
    if (laser) beamOpacity = 1.0 - pow(1.0 - beamOpacity, 2.0);
    vec3 beamOut = mix(1.0 - exp(-radiance), huePreserved, max(coloredLamp, glassShare)) * beamOpacity;

    if (uLaserBloomGain > 0.0) {
        float threshold = editable ? smoothstep(.35,1.8,peak) : 1.0;
        fragColor = vec4(beamOut * uLaserBloomGain * threshold, 0.0);
        return;
    }

    // Apply the slider after the bloom tap. Keep the original shaft at unity and
    // compress the remaining display headroom with one gain for all channels.
    if (laser && uLaserCoreIntensity != 1.0) {
        radiance *= uLaserCoreIntensity;
        float level = max(beamOut.r, max(beamOut.g, beamOut.b));
        float gain = uLaserCoreIntensity;
        if (gain > 1.0 && level > 1e-5) {
            gain = (1.0 - pow(max(1.0 - level, 0.0), gain)) / level;
        }
        beamOut *= gain;
    }

    // ---- deferred spotlight surface illumination ----
    // Reuses the exact same G x G occlusion / stained-glass map that was
    // just baked for this beam (GPU 3D voxel DDA by default).
    vec3 litDelta = vec3(0.0);
    if (uMirrorPass == 0 && uSurfaceLightEnabled != 0 && uSurfaceLightIntensity > 0.0 && !isSky
            && (uHasClipPlane == 0
                || dot(pSurf, uClipPlane.xyz) + uClipPlane.w >= 0.0)
            && (uHasClipPlane2 == 0
                || dot(pSurf, uClipPlane2.xyz) + uClipPlane2.w >= -0.22)) {
        vec3 relSurf = pSurf - uApex;
        float axialSurf, rNormSurf, travelSurf, wetPath;
        vec2 occUv;
        vec3 incident;
        bool onBeam;
        if (editable) {
            onBeam = emitterCoords(relSurf,axialSurf,rNormSurf,occUv,travelSurf,wetPath,incident);
        } else {
            axialSurf = dot(relSurf,uAxis);
            vec3 perp = relSurf-uAxis*axialSurf;
            vec2 disk = vec2(dot(perp,uSide),dot(perp,uSide2)/max(uAspectY,.25))/beamRadius(axialSurf);
            rNormSurf = length(disk);
            onBeam = axialSurf>axialMin+.08 && axialSurf<uConeLen+(uLaserStartRadius>0.0?.02:0.0) && rNormSurf<1.0;
            wetPath = 0.0;
            occUv = disk*.5+.5;
            incident = uAxialPathOffset>.01 ? uAxis : normalize(pSurf-uWorldOriginCamRel);
        }
        if (onBeam) {
            float shadowVis = 1.0;
            vec3 spotTint = uBaseColor;
            if (editable) {
                spotTint *= emitterShadow(occUv,travelSurf,wetPath>0.0,true);
            } else if (uHasOcclusion != 0) {
                vec3 rawTint;
                sampleOccSmoothSurface(occUv,axialSurf,laser?.04:.85,shadowVis,rawTint);
                spotTint *= rawTint;
            }
            vec3 toLight = -incident;
            // At depth discontinuities use a neutral incidence estimate.
            // The final resolve already accounts for the visible fraction.
            float ndotl = surfaceOk ? max(0.0, dot(nSurf, toLight)) : 0.45;
            float edgeStart = clamp(uEdgeSharpness, 0.30, 0.92);
            // A focused centre over a broad feathered spill, independent of the fog rim.
            float focus = exp(-rNormSurf * rNormSurf * mix(4.5, 2.8, edgeStart));
            float rimSpot = (0.42 + 0.78 * focus)
                    * (1.0 - smoothstep(0.24 * edgeStart, 1.0, rNormSurf));
            if (!laser) {
                // A wide spill keeps the texture readable under a tighter center.
                float r = rNormSurf;
                float hot = exp(-r*r * (2.0 + 2.2*uProfile.y));
                float outer = 1.0 - smoothstep(0.46*uProfile.x, 1.0, r);
                rimSpot = (0.46 + (0.49 + 0.25*uProfile.y) * hot) * outer;
            }
            float trueSurfDist = uAxialPathOffset + max(axialSurf - axialOrigin, 0.0);
            float uSurf = clamp(trueSurfDist / max(uTotalRange, 1.0), 0.0, 1.0);
            float distAtten = (1.0 - smoothstep(0.0, 1.0, uSurf))
                    / (1.0 + 0.0016 * trueSurfDist * trueSurfDist);
            if (isPoint()) rimSpot = 1.0;
            float spotEnergy = ndotl * rimSpot * distAtten * uBrightness;
            if (laser) spotEnergy = ndotl * rimSpot * uBrightness * 2.0;
            // ---- animated underwater caustics on riverbeds / sea floors ----
            bool surfInWater = wetPath>0.0 || (uBeamUnderwater != 0)
                    || (sampleWorldVoxel(pSurf + nSurf * 0.15) == 19);
            if (surfInWater) {
                float causticWeb = 0.55 + 1.15 * waterCaustics(pSurf + uCamWorld);
                if (wetPath > 0.0) {
                    vec2 entry = (pSurf + uCamWorld).xz - incident.xz * wetPath;
                    float viewWater = max(tScene-surfaceT, 0.0);
                    // Light from a distant receiver also passes through water
                    // on its way back to the lens, even when volume is zero.
                    spotTint *= exp(-vec3(.080, .050, .045) * (wetPath + viewWater));
                    causticWeb *= .82 + .37*waveFocus(entry);
                } else if (eyeWet > 0.0) {
                    spotTint *= exp(-vec3(.080, .050, .045) * eyeWet * tScene);
                }
                spotTint = mix(spotTint, spotTint * vec3(0.74, 0.96, 1.00), 0.50);
                spotEnergy *= 1.35 * causticWeb;
            }
            vec3 spotLight = spotTint * spotEnergy * uSurfaceLightIntensity;

            // Resolve the lit fraction after highlight rolloff. A high-power
            // lamp must not turn a partly covered pixel into a fully lit one.
            litDelta = shadowVis * spotResponse(texture(uSceneColor, screenUv).rgb, spotLight, uHdrCapture);
        }
    }

    vec3 emission = laser ? face * uBaseColor : vec3(face);
    if (uHdrCapture) {
        vec3 light = radiance * beamOpacity + litDelta * 0.85 + emission;
        if (uMirrorPass != 0) light *= mirror.a;
        fragColor = vec4(max(light, vec3(0.0)), 0.0);
        return;
    }
    // Screen-blend safe composition of the volumetric beam and the spot.
    litDelta = min(litDelta * 0.85, vec3(0.985));
    vec3 finalOut = beamOut + (1.0 - beamOut) * litDelta;
    if (face > 0.0) finalOut += (1.0 - finalOut) * (1.0 - exp(-emission));
    if (uMirrorPass != 0) finalOut *= mirror.a;
    if (max(max(finalOut.r, finalOut.g), finalOut.b) <= 0.0) {
        discard;
    }
    fragColor = vec4(finalOut, 0.0);
}
