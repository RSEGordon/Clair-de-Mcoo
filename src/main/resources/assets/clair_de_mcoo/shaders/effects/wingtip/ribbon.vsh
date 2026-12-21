#version 330 core
layout(location = 0) in vec3 aCamRelPos;
layout(location = 1) in vec4 aTrailA; // x=arcLen, y=side(-1..+1), z=ageNorm(0..1), w=intensity
layout(location = 2) in vec4 aTrailB; // x=distFromTip, y=seed, z=halfWidthBlocks, w=contrailFactor
layout(location = 3) in float aTailCap;

uniform mat4 uViewProj;

out vec3 vCamRelPos;
out float vArcLen;
out float vSide;
out float vAge;
out float vIntensity;
out float vTipDist;
out float vSeed;
out float vHalfW;
out float vContrail;
out float vTailCap;

void main() {
    vCamRelPos = aCamRelPos;
    vArcLen = aTrailA.x;
    vSide = aTrailA.y;
    vAge = aTrailA.z;
    vIntensity = aTrailA.w;
    vTipDist = aTrailB.x;
    vSeed = aTrailB.y;
    vHalfW = aTrailB.z;
    vContrail = aTrailB.w;
    vTailCap = aTailCap;
    gl_Position = uViewProj * vec4(aCamRelPos, 1.0);
}
