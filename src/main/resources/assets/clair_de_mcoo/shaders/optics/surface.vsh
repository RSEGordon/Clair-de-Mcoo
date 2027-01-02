#version 330 core
layout(location = 0) in vec3 aPos;

uniform sampler2D uSplatData;
uniform mat4 uViewProj;

flat out int vSplatIndex;
flat out vec4 vSpotAxis;

void main() {
    int base = gl_InstanceID * 2;
    ivec2 tc = ivec2(base & 255, base >> 8);
    vec4 t0 = texelFetch(uSplatData, tc, 0);
    float radius = max(t0.w * 2.4, 0.25);
    vec3 p = t0.xyz + aPos * radius;
    int enc = int(floor(texelFetch(uSplatData, tc + ivec2(1, 0), 0).a + 0.5));
    int stretchCode = enc >> 12;
    vSpotAxis = vec4(0.0);
    if (stretchCode != 0) {
        int face = enc & 7;
        float angle = float((enc >> 4) & 255) * (3.141592653589793 / 256.0);
        float stretch = 1.0 + float(stretchCode) / 256.0;
        vec2 direction = vec2(cos(angle), sin(angle));
        vec3 axis = face < 2 ? vec3(0.0, direction)
                : (face < 4 ? vec3(direction.x, 0.0, direction.y) : vec3(direction, 0.0));
        vSpotAxis = vec4(axis, 1.0 / stretch);
        // Coordinate support of the rotated ellipsoid, clipped to the
        // receiver's existing half-block normal tolerance.
        vec3 extent = (2.4 * max(t0.w, 0.01))
                * sqrt(vec3(1.0) + (stretch * stretch - 1.0) * axis * axis);
        int normalAxis = face >> 1;
        extent[normalAxis] = min(extent[normalAxis], 0.50);
        p = t0.xyz + aPos * extent;
    }
    vSplatIndex = gl_InstanceID;
    gl_Position = uViewProj * vec4(p, 1.0);
}
