#version 330 core
layout(location = 0) in vec3 aPos;

uniform vec3 uApex;
uniform vec3 uAxis;
uniform vec3 uSide;
uniform vec3 uSide2;
uniform float uTanHalf;
uniform float uParallelRadius;
uniform float uAspectY;
uniform float uNear;
uniform float uFar;

out float vAxial;

void main() {
    vec3 q = aPos - uApex;
    float axial = dot(q, uAxis);
    if (uParallelRadius > 0.0) {
        vec2 xy = vec2(dot(q, uSide), dot(q, uSide2)) / uParallelRadius;
        gl_Position = vec4(xy, 2.0 * (axial - uNear) / (uFar - uNear) - 1.0, 1.0);
        vAxial = axial;
        return;
    }
    // Clip-space X/Y before perspective divide by W = axial:
    // ndcX = dot(q, side) / (tanHalf * axial), ndcY analogously.
    float x = dot(q, uSide) / max(uTanHalf, 1.0e-6);
    float y = dot(q, uSide2) / max(uTanHalf * uAspectY, 1.0e-6);
    // Perspective-correct depth linear in 1/axial (standard GL depth semantics).
    float c = -2.0 * uNear * uFar / max(uFar - uNear, 1.0e-4);
    float d = (uFar + uNear) / max(uFar - uNear, 1.0e-4);
    gl_Position = vec4(x, y, c + d * axial, axial);
    vAxial = axial;
}
