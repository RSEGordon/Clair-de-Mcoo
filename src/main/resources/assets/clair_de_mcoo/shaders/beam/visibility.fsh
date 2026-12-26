#version 330 core
// The scene adapter supplies only voxel/material and entity buffers. Positions
// are local to the light window, independent of camera orientation and FOV.
uniform ivec4 VoxelDims, VoxelMin, VoxelWrap;
const vec4 WorldX = vec4(1,0,0,0), WorldY = vec4(0,1,0,0), WorldZ = vec4(0,0,1,0);
const vec4 VoxelOrigin = vec4(0);
uniform vec3 uOrigin, uAxis, uRight, uUp;
uniform vec2 uHalfSize;
uniform float uReach, uSpread, uDrop;
uniform int uKind, uClip;
in vec2 vUV;
out vec4 result;
#include "scene/voxels"
#include "editor/medium.glsl"
#include "editor/water.glsl"
void main() {
    vec3 origin = uOrigin;
    float range = uReach + 0.5;
    vec3 direction;
    if (uKind == 1) {
        direction = octDecode(vUV);
    } else {
        vec2 lane = (vUV * 2.0 - 1.0) * 1.1;
        if (uKind == 2) origin += uRight * (lane.x*uHalfSize.x) + uUp * (lane.y*uHalfSize.y);
        vec3 path = uAxis + uSpread * (uRight * lane.x + uUp * lane.y);
        direction = normalize(path);
        range = uReach * length(path) + 0.5;
        if (uDrop > 0.0 && clairWaterRay(origin, direction, range, result)) return;
    }
    float glass;
    vec3 tint;
    float hit = voxelDistance(origin, direction, range, glass, tint);
    hit = voxelEntityDistance(origin, direction, hit, uOrigin);
    result = vec4(hit, min(glass,hit), packTint(tint), uClip != 0 ? clairBoundary(origin,direction,range) : range);
}
