vec3 clairLighting() {
    float depth = texture(DistanceSampler, texCoord).r;
    if (depth <= 0.01 || depth >= 50000.0) return vec3(0.0);
    vec3 p = viewPosition(texCoord, depth);
    vec3 emitter;
    float field = clairField(p, emitter);
    if (field <= 0.0) return vec3(0.0);
    vec3 incident = emitter - p;
    float cosine = max(0.0, dot(surfaceNormal(p, depth), incident) / max(length(incident), 0.001));
    vec3 shade = Effects.y > 0.0 ? 1.0 - Effects.y * shadowOcclusion(depth) : vec3(1.0);
    return LightColorIntensity.rgb * LightColorIntensity.a * surfaceAlbedo(depth)
         * shade * field * cosine;
}
