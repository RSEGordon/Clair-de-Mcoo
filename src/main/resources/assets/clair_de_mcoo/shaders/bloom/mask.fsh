#version 330 core

in vec2 vUV;
in vec3 vTint;
in float vIntensity;
in float vLinearZ;
out vec4 fragColor;

uniform sampler2D uBlockAtlas;
uniform sampler2D uSceneDepth;
uniform sampler2D uFullDepth;
uniform sampler3D uVoxelTex;
uniform mat4 uInvProj;
uniform mat4 uInvView;
uniform int uHasVoxelGrid;
uniform vec3 uCamMinusVoxelMin;
uniform ivec3 uVoxelSize;
uniform ivec3 uTexelBase;
uniform vec2 uMaskResolution;
uniform int uReverseZ;
uniform float uDepthTolerance;
uniform float uHdrGain;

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

/**
 * 把 depth 纹理的 [0,1] 值按 Z 约定转成 NDC z，再用逆投影反推视图空间
 * 位置与线性距离。
 */
vec3 viewPosFromDepth(vec2 ndcXY, float depth, out bool valid) {
    float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
    if (abs(depth - farValue) < 1.0e-7) {
        valid = false;
        return vec3(0.0);
    }
    float ndcZ = (uReverseZ != 0) ? (1.0 - depth) * 2.0 - 1.0 : depth * 2.0 - 1.0;
    vec4 view = uInvProj * vec4(ndcXY, ndcZ, 1.0);
    if (abs(view.w) < 1.0e-6) {
        valid = false;
        return vec3(0.0);
    }
    valid = true;
    return view.xyz / view.w;
}

float effectiveSceneLinearZ(vec2 screenUv, vec2 ndcXY) {
    bool opOk;
    vec3 opPos = viewPosFromDepth(ndcXY, texture(uSceneDepth, screenUv).r, opOk);
    float opZ = opOk ? -opPos.z : 1.0e9;

    bool fullOk;
    vec3 fullPos = viewPosFromDepth(ndcXY, texture(uFullDepth, screenUv).r, fullOk);
    if (fullOk) {
        float fullZ = -fullPos.z;
        if (fullZ > 0.0 && fullZ + 0.002 < opZ) {
            // depthtex0 is closer than depthtex1: either transmissive glass/water
            // (clear glass 2, stained glass 3..18, water 19) or a translucent
            // player/entity in air / sub-block solid (code < 2 || >= 20).
            vec3 camOrigin = (uInvView * vec4(0.0, 0.0, 0.0, 1.0)).xyz;
            vec3 pFull = (uInvView * vec4(fullPos, 1.0)).xyz;
            int vCode = sampleWorldVoxel(pFull + normalize(pFull - camOrigin) * 0.04);
            if (vCode < 2 || vCode >= 20) {
                return fullZ;
            }
        }
    }
    return opOk ? opZ : -1.0;
}

void main() {
    vec4 tex = texture(uBlockAtlas, vUV);
    // The mask is downsampled, but depth is full resolution. Inverse view Z is
    // affine over a triangle: evaluate it at the exact sampled depth pixel centre.
    vec2 depthSize = vec2(textureSize(uSceneDepth, 0));
    vec2 pixel = gl_FragCoord.xy * depthSize / uMaskResolution;
    vec2 center = floor(pixel) + 0.5;
    float invZ = 1.0 / vLinearZ;
    vec2 slope = vec2(dFdx(invZ), dFdy(invZ));
    float alignedInvZ = invZ + dot(slope, (center - pixel) * uMaskResolution / depthSize);
    float lampZ = 1.0 / max(alignedInvZ, 1.0e-7);
    // 保留栅栏/灯笼/火把/自定义模型等镂空轮廓；彻底透明的像素不产生任何光。
    if (tex.a < 0.1) {
        discard;
    }

    vec2 screenUv = center / depthSize;
    vec2 ndcXY = screenUv * 2.0 - 1.0;
    float sceneLinearZ = effectiveSceneLinearZ(screenUv, ndcXY);
    float bias = min(uDepthTolerance, 0.003 + 0.000002 * lampZ * lampZ);
    if (sceneLinearZ > 0.0 && lampZ > sceneLinearZ + bias) {
        discard;
    }
    // A subpixel rear lens can land on the background texel just past a housing
    // silhouette. Only resolve neighbouring opaque depths when the centre missed
    // the emitting surface; a matched visible face keeps its full coverage.
    if (sceneLinearZ < 0.0 || sceneLinearZ > lampZ + bias) {
        ivec2 hi = textureSize(uSceneDepth, 0) - 1;
        ivec2 start = ivec2(floor(pixel - 0.5));
        for (int i = 0; i < 4; ++i) {
            ivec2 q = clamp(start + ivec2(i & 1, i >> 1), ivec2(0), hi);
            bool valid;
            vec3 neighbour = viewPosFromDepth((vec2(q)+0.5)/depthSize*2.0-1.0,
                    texelFetch(uSceneDepth, q, 0).r, valid);
            if (valid && -neighbour.z + bias < vLinearZ) discard;
        }
    }

    // 继承方块图集真实颜色 × tint × 连续亮度响应 × 适度 HDR 增益。
    fragColor = vec4(tex.rgb * vTint * vIntensity * uHdrGain, 1.0);
}
