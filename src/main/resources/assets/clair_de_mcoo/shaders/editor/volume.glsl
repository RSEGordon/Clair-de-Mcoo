vec3 clairLighting() {
    if (Effects.x <= 0.0) return vec3(0.0);
    vec4 h = InverseProjectionMatrix * vec4(texCoord * 2.0 - 1.0, 0.5, 1.0);
    vec3 ray = normalize(h.xyz / h.w);
    vec3 center = LightPositionRadius.xyz;
    float radius = LightPositionRadius.w;
    float lo, hi;
    if (clairArea()) {
        if (!areaInterval(ray, center, radius, lo, hi)) return vec3(0.0);
    } else {
        float bounds = radius;
        vec3 origin = center;
        if (LightDirectionType.w > 1.5) {
            origin += LightDirectionType.xyz * radius * 0.5;
            bounds = radius * sqrt(max(0.25, 1.0 / max(0.0003, AreaCone.w * AreaCone.w) - 0.75));
        }
        float mid = dot(origin, ray);
        float d = bounds*bounds - dot(origin - mid*ray, origin - mid*ray);
        if (d <= 0.0) return vec3(0.0);
        lo = max(0.0, mid - sqrt(d));
        hi = mid + sqrt(d);
    }
    // Clip to the actual spotlight cone. A bounding sphere alone undersamples
    // narrow beams and can cause moving bands in a paused camera pan.
    if (LightDirectionType.w > 1.5) {
        vec3 axis = LightDirectionType.xyz;
        float k = dot(ray, axis);
        float z = dot(-center, axis);
        if (abs(k) > 1e-6) {
            float a = -z/k, b = (radius-z)/k;
            lo = max(lo, min(a,b));
            hi = min(hi, max(a,b));
        } else if (z <= 0.0 || z >= radius) return vec3(0.0);
        float cos2 = AreaCone.w * AreaCone.w;
        float A = cos2 - k*k;
        float B = -cos2 * dot(ray,center) - k*z;
        float C = cos2 * dot(center,center) - z*z;
        float disc = B*B - A*C;
        if (abs(A) > 1e-6 && disc >= 0.0) {
            float mid = -B/A, halfSpan = sqrt(disc)/abs(A);
            if (A > 0.0) {
                lo = max(lo, mid - halfSpan);
                hi = min(hi, mid + halfSpan);
            } else if (k > 0.0) lo = max(lo, mid + halfSpan);
            else hi = min(hi, mid - halfSpan);
        } else if (A > 1e-6) return vec3(0.0);
    }
    hi = min(hi, texture(DistanceSampler, texCoord).r / max(-ray.z, 0.0001));
    if (hi <= lo) return vec3(0.0);
    int steps = 24 + int(WorldX.w) * 6;
    float dt = (hi-lo) / float(steps);
    float noise = pixelNoise(vec2(0.0));
    vec3 sum = vec3(0.0);
    vec3 window = voxelFromView(center);
    vec3 fallback = vec3(1.0);
    int refresh = 0;
    for (int i=0; i<steps; ++i) {
        vec3 p = ray * (lo + (float(i)+noise)*dt);
        vec3 emitter;
        float field = clairField(p, emitter);
        if (field <= 0.0) continue;
        vec3 vis = vec3(1.0);
        if (Effects.y > 0.0) {
            if (VoxelMin.w > 0) vis = mapVisibility(p, window);
            else {
                if (i >= refresh) {
                    fallback = 1.0 - screenOcclusion(p, emitter, noise);
                    refresh = i + 4;
                }
                vis = fallback;
            }
        }
        float density = 0.9 + 0.2 * fogNoise(voxelFromView(p) * FOG_CELLS);
        sum += field * density * mix(vec3(1.0), vis, Effects.y);
    }
    return LightColorIntensity.rgb * LightColorIntensity.a * Effects.x * sum * dt
        * (0.10 + 0.03 * Effects.z);
}
