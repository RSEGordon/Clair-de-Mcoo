// Beam geometry expressed in camera-relative world space. Ordinary fixtures
// use kind 0, spheres 1, rectangular faces 2, editable spot cones 3.
uniform vec4 uEmitter;     // kind, half width, half height, vertical drop to water
uniform vec4 uPhotometry;  // scatter, shadow strength, shadow softness, samples
uniform int uBoundary;     // secondary tracer took over at the first interface
bool isPoint() { return uEmitter.x == 1.0; }
bool isPanel() { return uEmitter.x == 2.0; }

// Radius of the illuminated cross section, also used by the CPU tracer.
// A rectangular face has two nonzero half-extents already at the source.
float emitterRadius(float axial) {
    if (isPoint()) return axial;
    float spread = uTanHalf * axial;
    if (!isPanel()) return spread;
    return sqrt((uEmitter.y + spread) * (uEmitter.z + spread));
}

bool sphereInterval(vec3 origin, vec3 ray, out float lo, out float hi) {
    vec3 delta = uApex - origin;
    float mid = dot(delta,ray);
    vec3 perp = delta - mid*ray;
    float h2 = uConeLen*uConeLen - dot(perp,perp);
    if (h2 <= 0.0) return false;
    lo = max(0.0, mid - sqrt(h2));
    hi = mid + sqrt(h2);
    return hi > lo;
}

// Clip against the two ends and four expanding sides of a rectangular shaft.
bool panelInterval(vec3 o, vec3 d, float spread, out float lo, out float hi) {
    vec3 a = vec3(dot(o,uSide),dot(o,uSide2),dot(o,uAxis));
    vec3 b = vec3(dot(d,uSide),dot(d,uSide2),dot(d,uAxis));
    lo = 0.0;
    hi = 1e9;
    for (int i=0; i<3; i++) {
        float h = i == 2 ? uConeLen*.5 : uEmitter[i+1] + a.z*spread;
        float dh = i == 2 ? 0.0 : b.z*spread;
        float x = i == 2 ? a.z - h : a[i];
        for (int k=0; k<2; k++) {
            float signum = k==0 ? 1.0 : -1.0;
            float v = dh + signum*b[i], edge = h + signum*x;
            if (abs(v)<1e-7) { if (edge<0.0) return false; }
            else if (v>0.0) lo = max(lo,-edge/v);
            else hi = min(hi,-edge/v);
        }
    }
    return hi>lo;
}

bool panelBounds(vec3 origin, vec3 ray, out float lo, out float hi) {
    vec3 delta = origin-uApex;
    bool hit = panelInterval(delta,ray,uTanHalf,lo,hi);
    if (uEmitter.w > 0.0) {
        vec3 wet = refract(uAxis,vec3(0,1,0),1.0/1.333);
        vec3 shear = (uAxis-wet)/max(-wet.y,.001);
        float a,b;
        if (panelInterval(delta-shear*(delta.y+uEmitter.w),ray-shear*ray.y,2.0*uTanHalf,a,b)) {
            lo = hit ? min(lo,a) : a;
            hi = hit ? max(hi,b) : b;
            hit = true;
        }
    }
    return hit;
}

vec2 sphereUV(vec3 d) {
    d /= max(1e-6,dot(abs(d),vec3(1.0)));
    if (d.z < 0.0) d.xy = (1.0-abs(d.yx))*mix(vec2(-1),vec2(1),step(vec2(0),d.xy));
    return d.xy*.5+.5;
}

// Inverse of the shadow bake. The face coordinate and total travelling
// distance remain continuous as the receiver goes through the waterline.
bool emitterCoords(vec3 rel, out float axial, out float radius, out vec2 uv,
                   out float travel, out float underwater, out vec3 incident) {
    underwater = 0.0;
    if (isPoint()) {
        axial = length(rel);
        radius = axial/uConeLen;
        travel = axial;
        uv = sphereUV(rel);
        incident = rel/max(.0001,axial);
        return radius<1.0;
    }
    vec3 q = rel;
    incident = uAxis;
    bool below = uEmitter.w > 0.0 && rel.y < -uEmitter.w;
    if (below) {
        // The fitted surface can span both a pool and a dry bank. Only bend
        // when the incoming light really crossed water along this lane.
        float a = dot(rel,uAxis);
        vec2 plane = vec2(dot(rel,uSide),dot(rel,uSide2));
        vec2 straight = plane/max(uEmitter.yz+uTanHalf*a,vec2(.0001));
        if (a > 0.0 && a < uConeLen && all(lessThan(abs(straight),vec2(1.0)))) {
            vec2 coord = .5 + straight*(.5/1.1);
            ivec2 pixel = ivec2(coord*vec2(textureSize(uOccCutTex,0)));
            below = texelFetch(uOccCutTex,pixel,0).w < 0.0;
        }
    }
    if (below) {
        vec3 dry = uAxis;
        for (int i=0; i<2; ++i) {
            incident = refract(dry,vec3(0,1,0),1.0/1.333);
            underwater = (-rel.y-uEmitter.w)/max(-incident.y,.001);
            q = rel+(dry-incident)*underwater;
            vec2 lane = vec2(dot(q,uSide),dot(q,uSide2)) /
                max(uEmitter.yz + uTanHalf * max(0.0,dot(q,uAxis)),vec2(.001));
            lane = clamp(lane,vec2(-1.1),vec2(1.1));
            dry = normalize(uAxis + uTanHalf*(lane.x*uSide+lane.y*uSide2));
        }
    }
    axial = dot(q,uAxis);
    if (axial <= .0001 || axial >= uConeLen) return false;
    vec2 local = vec2(dot(q,uSide),dot(q,uSide2));
    vec2 extent = isPanel() ? uEmitter.yz : vec2(0.0);
    vec2 lane = local/max(extent+uTanHalf*axial,vec2(.00001));
    uv = .5 + lane*(.5/1.1);
    vec2 lateral = local-lane*extent;
    travel = length(vec3(lateral,axial));
    if (underwater<=0.0) incident = normalize(uAxis*axial+uSide*lateral.x+uSide2*lateral.y);
    radius = isPanel() ? length(max(abs(local)-extent,vec2(0)))/max(.00001,axial*uTanHalf)
                       : length(lane);
    return radius<1.0;
}

vec3 laneVisibility(vec2 uv, float distanceOnRay, bool wet, float bias) {
    ivec2 size = textureSize(uOccCutTex,0);
    vec2 pixel = uv*vec2(size)-.5;
    ivec2 base = ivec2(floor(pixel));
    vec2 f = fract(pixel);
    vec3 sum = vec3(0);
    for (int i=0; i<4; ++i) {
        ivec2 offset = ivec2(i&1,i>>1);
        vec4 value = texelFetch(uOccCutTex,clamp(base+offset,ivec2(0),size-1),0);
        // Terminating an incident path is independent of shadow strength.
        if (wet) {
            if (value.w >= 0.0 || distanceOnRay+.4 < -value.w) continue;
        } else if ((value.w < 0.0 || uBoundary!=0) && distanceOnRay > abs(value.w)+.001) continue;
        vec3 tint = vec3(1);
        if (distanceOnRay>value.x+bias) tint = vec3(0);
        else if (distanceOnRay>value.y) {
            tint = vec3(floor(value.z/65536.0),mod(floor(value.z/256.0),256.0),mod(value.z,256.0))/255.0;
        }
        vec2 weights = mix(1.0-f,f,vec2(offset));
        sum += mix(vec3(1),tint,uPhotometry.y)*weights.x*weights.y;
    }
    return sum;
}

vec3 emitterShadow(vec2 uv, float path, bool wet, bool receiver) {
    if (uHasOcclusion == 0) return vec3(1);
    float bias = receiver ? clamp(.055+.003*path,.055,.55) : 0.0;
    if (!receiver || uPhotometry.z<=0.0) return laneVisibility(uv,path,wet,bias);
    int count = int(uPhotometry.w);
    vec3 sum = vec3(0);
    float width = (isPanel() ? 2.1 : 1.3)*uPhotometry.z / float(textureSize(uOccCutTex,0).x);
    for (int i=0; i<count; ++i) {
        float phase = float(i)*2.399963;
        vec2 disk = vec2(cos(phase),sin(phase))*sqrt(float(i)/float(count));
        sum += laneVisibility(uv+width*disk,path,wet,bias);
    }
    return sum/float(count);
}
