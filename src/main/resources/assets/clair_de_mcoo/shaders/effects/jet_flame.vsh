#version 330 core
layout(location = 0) in vec3 aUnitPos; // x,y in [-1,1], z in [0,1]

uniform mat4 uViewProj;
uniform vec3 uOrigin;
uniform vec3 uRight;
uniform vec3 uUp;
uniform vec3 uAxis;
uniform vec4 uBoxBounds; // x=padRx, y=padRy, z=zMin(-throatDepth), w=zMax

out vec3 vCamRelPos;

void main() {
    float lx = aUnitPos.x * uBoxBounds.x;
    float ly = aUnitPos.y * uBoxBounds.y;
    float lz = mix(uBoxBounds.z, uBoxBounds.w, aUnitPos.z);
    vec3 camRel = uOrigin + uRight * lx + uUp * ly + uAxis * lz;
    vCamRelPos = camRel;
    gl_Position = uViewProj * vec4(camRel, 1.0);
}
