#version 330 core
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aColor;
layout(location = 2) in vec4 aMeta; // x=side(-1..+1), y=ageNorm(0..1), z=intensity, w=arcLen

uniform mat4 uViewProj;

out vec3 vCamRelPos;
out vec3 vColor;
out vec4 vMeta;

void main() {
    vCamRelPos = aPos;
    vColor = aColor;
    vMeta = aMeta;
    gl_Position = uViewProj * vec4(aPos, 1.0);
}
