// Same finite emitter, angular response and range fade for fog and receivers.
bool clairArea() { return LightDirectionType.w > 0.5 && LightDirectionType.w < 1.5; }

float clairField(vec3 p, out vec3 emitter) {
    emitter = LightPositionRadius.xyz;
    vec3 delta = p - emitter;
    float radius = max(LightPositionRadius.w, 0.01);
    float z = dot(delta, LightDirectionType.xyz);
    float shape = 1.0;
    float reach = radius;
    float distanceAlong = length(delta);
    if (clairArea()) {
        reach = max(AreaRight.w, 0.01);
        if (z <= 0.0 || z >= reach) return 0.0;
        vec2 local = vec2(dot(delta, AreaRight.xyz), dot(delta, AreaUp.xyz));
        vec2 halfSize = AreaCone.xy * 0.5;
        vec2 face = clamp(local, -halfSize, halfSize);
        emitter += AreaRight.xyz * face.x + AreaUp.xyz * face.y;
        float penumbra = max(0.03, radius * z / reach);
        float offset = length(local - face) / penumbra;
        shape = (1.0 - smoothstep(0.0, 1.0, offset)) * smoothstep(0.0, 0.05, z);
        distanceAlong = z;
    } else if (LightDirectionType.w > 1.5) {
        if (z <= 0.0) return 0.0;
        float inner = sqrt(max(0.0, 1.0 - AreaCone.z * AreaCone.z)) / max(AreaCone.z, 0.017);
        float outer = sqrt(max(0.0, 1.0 - AreaCone.w * AreaCone.w)) / max(AreaCone.w, 0.017);
        float lateral = length(delta - LightDirectionType.xyz * z);
        float x = lateral / max(0.001, z * outer);
        float edge = min(0.999, inner / max(outer, 0.001));
        shape = (1.0 - smoothstep(edge, 1.0, x)) * max(0.0, 1.0 - 0.24*x*x);
        distanceAlong = z;
    }
    float t = distanceAlong / reach;
    return shape * (1.0 - smoothstep(0.72, 1.0, t)) / (1.0 + 3.0*t*t);
}
