// Negative boundary distance in a visibility texel denotes a ray that was
// transmitted through the water plane. Distances are measured along both legs.
bool clairWaterAt(vec3 point) {
    if (!voxelInside(point)) return false;
    ivec3 cell = ivec3(floor(point));
    ivec3 section = cell / 16;
    int slot;
    if ((voxelSection(section, slot) & 5u) != 5u) return false;
    int code = voxelCell(slot, cell - section * 16, true);
    return code > 1 && (texelFetch(VoxelShapes, (code - 2) * SHAPE_WORDS).r & (1u << 26u)) != 0u;
}

bool clairWaterRay(vec3 origin, vec3 direction, float range, out vec4 entry) {
    if (uDrop <= 0.0 || direction.y >= -0.001) return false;
    vec3 light = uOrigin;
    float t = (origin.y - light.y + uDrop) / -direction.y;
    if (t <= 0.0 || t >= range) return false;
    vec3 surface = origin + t * direction;
    if (!clairWaterAt(surface - vec3(0, .01, 0))) return false;
    // Glass before the water is handled by the multi-interface tracer.
    if (clairBoundary(origin, direction, t) < t - .21 / -direction.y) return false;
    float first;
    vec3 tint;
    float hit = voxelDistance(origin, direction, t, first, tint);
    hit = voxelEntityDistance(origin, direction, hit, light);
    if (hit >= t) {
        vec3 wet = refract(direction, vec3(0,1,0), 1.0 / 1.333);
        // voxelDistance skips the first half block at the emitting face.
        // The interface is not an emitter. Keep plants at the waterline.
        const float bias = .499;
        float bottom = voxelDistance(surface - bias * wet, wet, range - t + bias, first, tint) - bias;
        hit = t + voxelEntityDistance(surface, wet, bottom, light);
        first += t - bias;
    }
    entry = vec4(hit, min(first, hit), packTint(tint), -t);
    return true;
}
