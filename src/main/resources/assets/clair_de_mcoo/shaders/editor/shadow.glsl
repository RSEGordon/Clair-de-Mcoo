vec3 clairLighting() {
    ivec2 size = textureSize(DistanceSampler, 0);
    ivec2 px = clamp(ivec2(texCoord * vec2(size)), ivec2(0), size - 1);
    float depth = texelFetch(DistanceSampler, px, 0).r;
    if (depth <= 0.01 || depth >= 50000.0) return vec3(0.0);
    vec3 p = viewPosition((vec2(px) + 0.5) / vec2(size), depth);
    vec3 nearest;
    if (clairField(p, nearest) <= 0.0) return vec3(0.0);
    vec3 n = surfaceNormal(p, depth, px);
    vec3 start = p + n * (0.025 + footprint(depth) + depth * 0.001);
    float slope = max(0.15, abs(dot(n, normalize(-p))));
    vec3 center = LightPositionRadius.xyz;
    vec3 axis = p - center;
    axis = length(axis) > 0.001 ? normalize(axis) : vec3(0,0,1);
    vec3 right = normalize(cross(axis, abs(axis.y) < 0.95 ? vec3(0,1,0) : vec3(1,0,0)));
    vec3 up = cross(axis, right);
    int count = clamp(int(WorldX.w), 1, 8);
    vec3 result = vec3(0.0);
    // A fixed interleaved pattern keeps paused frames and exports repeatable.
    vec2 seed = fract(vec2(floor(gl_FragCoord.xy)) * mat2(0.75488,0.56984,0.43858,0.31831));
    for (int i=0; i<count; ++i) {
        vec2 u = fract(seed + float(i)*vec2(0.618034,0.414214));
        vec3 target = center;
        if (clairArea()) {
            vec2 xy = (u - 0.5) * AreaCone.xy * min(WorldY.w, 1.0);
            target += AreaRight.xyz * xy.x + AreaUp.xyz * xy.y;
        } else {
            float radius = clamp(LightPositionRadius.w * (LightDirectionType.w > 1.5 ? 0.012 : 0.024), 0.03, 0.4);
            float phi = u.x * 6.2831853;
            target += (right*cos(phi) + up*sin(phi)) * (radius * sqrt(u.y) * WorldY.w);
        }
        vec3 obscured = vec3(0.0);
        vec3 a = voxelFromView(start), b = voxelFromView(target);
        bool missing = true;
        if (VoxelOrigin.w > 0.5 && voxelInside(a) && voxelInside(b)) {
            float len = length(b-a);
            if (len < 0.001) continue;
            if (WorldZ.w > 0.5 && clairBoundary(b, (a-b)/len, len) < len - 0.002) {
                result += vec3(1.0);
                continue;
            }
            obscured = 1.0 - voxelTransmit(a, (b-a)/len, max(0.0, len-0.5), 160, missing);
            if (voxelEntityBlocked(a,b)) obscured = vec3(1.0);
        }
        if (missing) obscured = max(obscured, vec3(blocked(start, target, u.x, slope)));
        result += obscured;
    }
    return result / float(count);
}
