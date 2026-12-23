#version 330 core
uniform sampler2D uFullDepth;
uniform mat4 uInvViewProj;
uniform vec2 uResolution;
uniform bool uReverseZ;
flat in vec3 vOrigin, vRight, vForward, vEnergy;
out vec4 fragColor;

void main() {
    vec2 uv = gl_FragCoord.xy / uResolution;
    float d = texture(uFullDepth, uv).r;
    if (uReverseZ) d = 1.0 - d;
    if (d >= 1.0) discard;
    vec4 world = uInvViewProj * vec4(vec3(uv, d) * 2.0 - 1.0, 1.0);
    if (world.w <= 1e-6) discard;
    vec3 delta = world.xyz / world.w - vOrigin;
    float h = dot(delta, normalize(cross(vForward, vRight)));
    vec2 q = vec2(dot(delta, vRight), dot(delta, vForward));
    float r2 = dot(q, q);
    if (r2 >= 2.7225 || h > 0.45 || h < -1.6) discard;
    float height = smoothstep(-1.6, -0.08, h) * (1.0 - smoothstep(0.04, 0.45, h));
    float falloff = exp(-1.42 * r2) * (1.0 - smoothstep(1.2, 2.7225, r2));
    fragColor = vec4(1.0 - exp(-vEnergy * (height * falloff * 1.35)), 0.0);
}
