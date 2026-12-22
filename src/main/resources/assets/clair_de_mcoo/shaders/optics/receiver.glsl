// The post-Iris scene copy contains display RGB, not an albedo buffer. Estimate
// diffuse response with one bounded exposure gain, preserving channel ratios.
// A black texel carries no recoverable pigment; never add a white pedestal.
vec3 spotResponse(vec3 scene, vec3 incident, bool hdr) {
    float peak = max(scene.r, max(scene.g, scene.b));
    // Cool ambient light is baked into the scene. Partially neutralize only a
    // mild blue cast on near-neutral surfaces, before applying any lamp tint.
    float low = min(scene.r, min(scene.g, scene.b));
    float neutral = smoothstep(0.38, 0.76, low / max(peak, 0.001));
    float cool = smoothstep(0.0, 0.06, scene.b - max(scene.r, scene.g));
    float luma = dot(scene, vec3(0.2126, 0.7152, 0.0722));
    vec3 pigment = mix(scene, vec3(luma), 0.75 * neutral * cool);
    float gain = 9.0 / (1.0 + 4.5 * peak);
    vec3 reflected = pigment * gain * incident;
    if (hdr) return reflected;

    // Uniform highlight rolloff; compensate screen blending's (1 - scene)
    // factor only as far as there is headroom in every illuminated channel.
    vec3 delta = reflected / max(1.0 - scene, vec3(0.06));
    float strongest = max(delta.r, max(delta.g, delta.b));
    return delta / (1.0 + strongest);
}
