/**
 * 2-octave animated underwater light-curtain / Tyndall-wave modulation.
 * Returns 0.78 .. 1.35, world-anchored in XZ so it flows through the beam.
 */
float waterCausticCurtain(vec3 worldPos) {
    vec2 p = worldPos.xz * 0.55;
    float t = uTime * 0.85;
    float a = sin(p.x * 1.7 + sin(p.y * 1.3 + t) * 1.4 + t * 0.9);
    float b = sin(p.y * 1.9 - sin(p.x * 1.1 - t * 0.7) * 1.2 - t * 1.1);
    float c = sin((p.x + p.y) * 1.35 + t * 0.6
            + sin(p.x * 0.8 - p.y * 0.9 + t) * 1.1);
    float curtain = 0.5 + 0.5 * (0.48 * a + 0.32 * b + 0.20 * c);
    return clamp(0.78 + 0.57 * smoothstep(0.15, 0.95, curtain), 0.78, 1.35);
}

// Evaluate a patch on the actual entry plane. A crest and the water
// column below it use the same phase, even with an oblique light or a
// moving camera. Integer harmonics close at the 4096-block camera wrap.
float waveFocus(vec2 entry) {
    vec2 p = entry * (6.28318530718 / 4096.0);
    float t = uTime;
    float swell = sin(dot(p, vec2(129, 77)) - .31*t);
    float drift = sin(dot(p, vec2(-49, 163)) + .38*t);
    float a = sin(dot(p, vec2(-217, 488)) + .73*t + 1.9*swell + .63*drift);
    float b = sin(dot(p, vec2(457, 319)) - .89*t + 1.25*drift - .84*swell);
    float c = sin(dot(p, vec2(-395, 813)) + 1.17*t - 1.6*b + .85*swell);
    float ripple = sin(dot(p, vec2(601, 1379)) + 1.53*t + 1.4*b + drift);
    float convergence = .52*a + .275*b + .145*c + .06*ripple;
    float shaft = smoothstep(.24, .87, convergence);
    float crest = smoothstep(.70, 1.09, a + .23*c - .12*drift);
    return .031 + 3.45*shaft*shaft + 1.20*crest*crest;
}

/**
 * Animated underwater caustic web on riverbeds / sea floors (0..1).
 * Summed sine interference warped in world XZ and time.
 */
float waterCaustics(vec3 worldPos) {
    vec2 q = worldPos.xz * 0.75;
    float t = uTime * 0.9;
    q += 0.45 * vec2(
            sin(q.y * 1.6 + t * 0.85 + q.x * 0.3),
            sin(q.x * 1.4 - t * 0.7));
    float a = sin(q.x * 2.6 + sin(q.y * 2.2 + t * 1.1));
    float b = sin(q.y * 2.9 + sin(q.x * 2.4 - t * 0.9));
    float c = sin((q.x + q.y) * 2.2 + t * 0.6);
    float sum = a + b * 0.85 + c * 0.45;
    // Sharp bright interference ridges (cellular caustic net lines).
    float ridge = 1.0 - clamp(abs(sum) * 0.55, 0.0, 1.0);
    return clamp(pow(clamp(ridge, 0.0, 1.0), 3.0), 0.0, 1.0);
}

