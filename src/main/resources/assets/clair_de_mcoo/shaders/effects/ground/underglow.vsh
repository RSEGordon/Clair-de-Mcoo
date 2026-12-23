#version 330 core
uniform mat4 uViewProj;
uniform vec4 uLights[192];
flat out vec3 vOrigin, vRight, vForward, vEnergy;

void main() {
    int base = gl_InstanceID * 4;
    vec4 center = uLights[base];
    vec4 x = uLights[base+1], z = uLights[base+2];
    vOrigin = center.xyz;
    vRight = normalize(x.xyz) / x.w;
    vForward = normalize(z.xyz) / z.w;
    vEnergy = uLights[base+3].rgb * center.w;

    // Project the light volume to one screen rectangle. Near-plane crossings
    // conservatively expand it; the fragment shader bounds the actual receiver.
    vec3 up = normalize(cross(z.xyz, x.xyz));
    vec2 lo = vec2(1), hi = vec2(-1);
    for (int i = 0; i < 8; ++i) {
        vec3 p = vOrigin + normalize(x.xyz) * x.w * ((i & 1) == 0 ? -1.65 : 1.65)
                + normalize(z.xyz) * z.w * ((i & 2) == 0 ? -1.65 : 1.65)
                + up * ((i & 4) == 0 ? -1.6 : 0.45);
        vec4 clip = uViewProj * vec4(p, 1.0);
        vec2 ndc = clip.xy / max(clip.w, 1e-5);
        lo = min(lo, ndc);
        hi = max(hi, ndc);
    }
    vec2 corner = vec2(gl_VertexID & 1, gl_VertexID >> 1);
    gl_Position = vec4(clamp(mix(lo, hi, corner), -1.0, 1.0), 0.0, 1.0);
}
