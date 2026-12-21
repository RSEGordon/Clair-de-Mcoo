#version 330 core
layout(location = 0) in vec2 aClip;
layout(location = 1) in vec2 aUv;
layout(location = 2) in vec3 aColor;
layout(location = 3) in float aIntensity;
layout(location = 4) in float aBulbRadius;
layout(location = 5) in float aLightDepth;
layout(location = 6) in vec2 aCenterUv;
layout(location = 7) in float aWorldHalf;
layout(location = 8) in float aStarburstWeight;
layout(location = 9) in float aStarburstOnly;
layout(location = 10) in float aQuadScale;
layout(location = 11) in float aAreaLamp;
uniform int uPhoto;
uniform float uSourceCount;

out vec2 vUv;
out vec3 vColor;
out float vIntensity;
out float vBulb;
out float vLightDepth;
out vec2 vCenterUv;
out float vWorldHalf;
out float vStarburstWeight;
out float vStarburstOnly;
out float vQuadScale;
out float vAreaLamp;

void main() {
    vUv = aUv;
    vColor = aColor;
    vIntensity = aIntensity;
    vBulb = aBulbRadius;
    vLightDepth = aLightDepth;
    vCenterUv = aCenterUv;
    vWorldHalf = aWorldHalf;
    vStarburstWeight = aStarburstWeight;
    vStarburstOnly = aStarburstOnly;
    vQuadScale = aQuadScale;
    vAreaLamp = aAreaLamp;
    gl_Position = vec4(aClip, 0.0, 1.0);
    if (uPhoto == 3) {
        // One pixel per projected light, preserving source-list order.
        float x = (float(gl_VertexID / 6) + 0.5 + 0.5*aUv.x) / uSourceCount;
        gl_Position = vec4(x*2.0-1.0, aUv.y, 0, 1);
    }
}
