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
    vec3 surface = world.xyz / world.w;
    // Underglow is a ground receiver. Depth alone also finds the car door,
    // wheel sidewalls and bumper, which turns the soft pool into a cyan strip
    // painted on the vehicle. Keep upward-facing terrain and reject vertical
    // bodywork; abs() handles the sign of screen-space derivatives.
    vec3 normal = normalize(cross(dFdx(surface), dFdy(surface)));
    if (abs(normal.y) < 0.55) discard;
    vec3 delta = surface - vOrigin;
    float h = dot(delta, normalize(cross(vForward, vRight)));
    vec2 q = vec2(dot(delta, vRight), dot(delta, vForward));
    float r2 = dot(q, q);
    if (r2 >= 4.0 || h > -0.06 || h < -1.6) discard;
    float height = smoothstep(-1.6, -0.10, h) * (1.0 - smoothstep(0.04, 0.45, h));
    // A continuous capsule: soft lateral glow with a nearly even centre and
    // rounded longitudinal end caps. This avoids four visible point pools and
    // also avoids the old flat rectangular ellipse.
    float lateral = exp(-2.65 * q.x * q.x);
    float endCap = 1.0 - smoothstep(0.62, 1.0, abs(q.y));
    float falloff = lateral * (0.82 + 0.18 * endCap) * endCap;
    // Higher gain keeps the underbody visible in dark shaderpack scenes while
    // the normal and capsule filters still prevent light from painting the car.
    fragColor = vec4(1.0 - exp(-vEnergy * (height * falloff * 1.80)), 0.0);
}
