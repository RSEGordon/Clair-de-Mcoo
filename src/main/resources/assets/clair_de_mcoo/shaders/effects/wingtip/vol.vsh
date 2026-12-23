#version 330 core
layout(location = 0) in vec3 aVertexPos;
layout(location = 1) in vec4 aP0R0;
layout(location = 2) in vec4 aP1R1;
layout(location = 3) in vec4 aN0Age0;
layout(location = 4) in vec4 aN1Age1;
layout(location = 5) in vec4 aMeta;  // x=arc0, y=arc1, z=contrailFactor, w=tailCap
layout(location = 6) in vec3 aExtra; // x=seed, y=intensity0, z=intensity1
layout(location = 7) in vec4 aColorMode; // rgb=tint, a=smokeMode(0=contrail,1=aerobatic smoke)

uniform mat4 uViewProj;

out vec3 vCamRelPos;
flat out vec4 vP0R0;
flat out vec4 vP1R1;
flat out vec4 vN0Age0;
flat out vec4 vN1Age1;
flat out vec4 vMeta;
flat out vec3 vExtra;
flat out vec4 vColorMode;

void main() {
    vCamRelPos = aVertexPos;
    vP0R0 = aP0R0;
    vP1R1 = aP1R1;
    vN0Age0 = aN0Age0;
    vN1Age1 = aN1Age1;
    vMeta = aMeta;
    vExtra = aExtra;
    vColorMode = aColorMode;
    gl_Position = uViewProj * vec4(aVertexPos, 1.0);
}
