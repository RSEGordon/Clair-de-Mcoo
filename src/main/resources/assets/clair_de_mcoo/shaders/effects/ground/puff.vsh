#version 330 core
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aCenter;
layout(location = 2) in vec4 aColor;
layout(location = 3) in float aRadius;
layout(location = 4) in float aAgeNorm;
layout(location = 5) in float aSeed;
layout(location = 6) in float aSpin;
layout(location = 7) in vec2 aMeta;
layout(location = 8) in vec3 aSpan;

uniform mat4 uViewProj;

out vec3 vCenter;
out vec4 vColor;
out float vRadius;
out float vAgeNorm;
out float vSeed;
out float vSpin;
out float vIsDust;
out float vBlockLight;
flat out int vLightMask;
flat out int vBeamMask;
flat out vec3 vSpan;
uniform int uBeamCount;
uniform vec4 uBeamApex[8];
uniform vec4 uBeamAxis[8];
uniform int uPointCount;
uniform vec4 uPointPos[16];

void main() {
    vCenter = aCenter;
    vColor = aColor;
    vRadius = aRadius;
    vAgeNorm = aAgeNorm;
    vSeed = aSeed;
    vSpin = aSpin;
    vIsDust = aMeta.x;
    vBlockLight = aMeta.y;
    // Reject lights outside the entire puff before the fragment integration.
    vLightMask = 0;
    vSpan = aSpan;
    float extent = 1.15 * max(aRadius, 0.05) + length(aSpan);
    vBeamMask = 0;
    for (int j = 0; j < uBeamCount; ++j) {
        vec3 rel = aCenter - uBeamApex[j].xyz;
        float axial = dot(rel, uBeamAxis[j].xyz);
        if (axial < -extent || axial > uBeamAxis[j].w + extent) continue;
        float reach = extent + 1.15 * max(0.16, (axial + extent) * uBeamApex[j].w);
        vec3 across = rel - uBeamAxis[j].xyz * axial;
        if (dot(across, across) <= reach * reach) vBeamMask |= 1 << j;
    }
    for (int i = 0; i < uPointCount; ++i) {
        vec3 delta = aCenter - uPointPos[i].xyz;
        float reach = uPointPos[i].w + extent;
        if (dot(delta, delta) < reach * reach) vLightMask |= 1 << i;
    }
    gl_Position = uViewProj * vec4(aPos, 1.0);
}
