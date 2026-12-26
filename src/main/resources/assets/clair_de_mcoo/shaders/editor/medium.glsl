// Voxel coordinates relative to Vector3's camera window. Skip empty sections.
// The same transition test feeds the surface shadow and volume visibility map.
float clairBoundary(vec3 origin, vec3 direction, float range) {
    vec3 safe = mix(direction, vec3(1e-7), lessThan(abs(direction), vec3(1e-7)));
    vec3 inverseDir = 1.0 / safe;
    vec3 positive = step(0.0, safe);
    int initial = -1;
    float t = 0.001;
    for (int i=0; i<160 && t<range; ++i) {
        vec3 at = origin + direction*t;
        if (!voxelInside(at)) break;
        ivec3 cell = ivec3(floor(at));
        ivec3 section = cell / 16;
        int slot;
        uint flags = voxelSection(section, slot);
        if ((flags & 1u) == 0u) break;
        bool detail = (flags & 4u) != 0u;
        int medium = 0;
        if (detail) {
            int code = voxelCell(slot, cell - section*16, true);
            if (code > 1) {
                uint h = texelFetch(VoxelShapes, (code-2)*SHAPE_WORDS).r;
                if ((h & (1u << 26u)) != 0u) medium = 2;
                else if (uClip != 2 && (h & SHAPE_OPAQUE) == 0u && (h & SHAPE_FULL) != 0u) medium = 1;
            }
        }
        if (initial < 0) initial = medium;
        if (medium != initial) return t;
        vec3 base = detail ? vec3(cell) : vec3(section * 16);
        t = max(t, leaveAt(base, detail ? 1.0 : 16.0, origin, inverseDir, positive)) + .001;
    }
    return range;
}
