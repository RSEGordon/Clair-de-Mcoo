#version 330

in vec2 local;
flat in vec2 extent;
flat in vec4 lightData;
flat in int shadowOnly;
out vec4 fragColor;

float signedDistance(vec2 q) {
    return length(max(q, vec2(0.0))) + min(max(q.x, q.y), 0.0);
}

void main() {
    if (shadowOnly != 0) {
        // Follow the same rounded edge as the glass, including the compressed flight shape.
        float radius = lightData.g * (255.0 / 8.0);
        float d = signedDistance(abs(local) - extent + radius) - radius;
        if (d <= -1.25) discard;
        // The narrow contact shadow stays at the edge. The soft penumbra moves down and
        // broadens with height. Two coincident shadows still fall below the acrylic cutoff.
        float spread = 5.0 + 4.0 * lightData.r;
        vec2 shifted = local - vec2(0.0, 0.65 * spread);
        float cast = signedDistance(abs(shifted) - extent + radius) - radius;
        float nearEdge = max(d, 0.0) / 2.45;
        float farEdge = max(0.0, cast / spread + 1.0);
        float density = 0.052 * exp2(-nearEdge*nearEdge) + 0.105 * exp2(-farEdge*farEdge);
        float alpha = density * smoothstep(-1.25, 0.0, d) * lightData.a;
        fragColor = vec4(0.008, 0.026, 0.069, alpha);
        return;
    }
    int packedLight = int(lightData.b*255.0 + 0.5);
    int shape = packedLight >> 6;
    float intensity = float(packedLight & 63) / 63.0;
    bool panel = shape < 2;
    bool selected = shape == 2;
    float radius = shape == 0 ? min(24.0, min(extent.x, extent.y)) : extent.y;
    vec2 q = abs(local) - extent + radius;
    vec2 corner = max(q, vec2(0.0));
    float d = length(corner) + min(max(q.x, q.y), 0.0) - radius;
    float aa = max(0.12, 0.60*fwidth(d));
    float mask = 1.0 - smoothstep(-aa, aa, d);
    if (mask < 0.001) discard;
#ifdef CLAIR_CUTOUT
    fragColor = vec4(0.0, 0.0, 0.0, mask*lightData.a);
#else
    vec2 normal = sign(local)*corner/max(length(corner),0.001);
    vec2 delta = local - (lightData.xy*2.0-1.0)*extent;
    vec2 falloff = delta / (panel ? vec2(88.0,78.0) : vec2(34.0,25.0));
    float spot = intensity * exp2(-1.7*dot(falloff,falloff));
    float edge = 1.0 - smoothstep(0.0, (panel ? 0.8 : 0.95)+aa, -d);
    float key = clamp(0.5 - dot(normal,vec2(0.24,0.43)),0.0,1.0);
    float rim = edge * (0.16 + 0.44*key*key + 0.62*spot);
    // The strongest reflection sits on the near lip. Keep it off the text.
    vec3 glint = mix(vec3(0.72,0.88,1.0),vec3(0.97,0.99,1.0),key);
    if (panel) {
        // Light stays near the pointer or on the bevel, regardless of aspect ratio.
        float alpha = 0.092*spot + 0.66*rim;
        fragColor = vec4(mix(vec3(0.67,0.84,1.0),glint,edge),alpha*mask*lightData.a);
    } else {
        // Thin reflection and soft shoulder share the same capsule contour.
        float shoulder = exp2(min(d,0.0)*0.46);
        vec3 ice = selected ? vec3(0.845,0.918,0.983) : vec3(0.765,0.88,1.0);
        vec3 tint = mix(ice,vec3(1.0),clamp(0.18 + 0.65*shoulder + 0.25*spot,0.0,1.0));
        float body = selected ? 0.635 + 0.100*spot + 0.104*shoulder : 0.095 + 0.062*spot + 0.035*shoulder;
        tint = mix(tint, glint, edge*0.68);
        float alpha = body + (1.0-body)*min(1.0,rim*(selected ? 1.38 : 0.42));
        fragColor = vec4(tint, alpha*mask*lightData.a);
    }
#endif
}
