// Beam geometry expressed in camera-relative world space. Ordinary fixtures
// use kind 0, spheres 1, rectangular faces 2, editable spot cones 3.
#ifdef MCOO_FIXTURE
const vec4 uEmitter = vec4(0.0);
#else
uniform vec4 uEmitter;     // kind, half width, half height, vertical drop to water
#endif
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

const float WATER_N = 1.333;
const float WATER_B = WATER_N*WATER_N - 1.0;

// At fixed receiver XZ, displacement from the interface to the apparent
// point on the incident ray is depth * (-path.y)/J. Bound this for every
// lane in the rectangular face. J also gives the physical travel correction.
vec3 waterSlopes() {
    float spreadY = uTanHalf*(abs(uSide.y)+abs(uSide2.y));
    float least = max(0.0,-uAxis.y-spreadY);
    float most = -uAxis.y+spreadY;
    float wide = WATER_B*(1.0+2.0*uTanHalf*uTanHalf);
    return vec3(least*inversesqrt(wide+least*least),
                min(1.0/WATER_N,most*inversesqrt(WATER_B+most*most)),
                (WATER_N-1.0)*inversesqrt(wide+most*most));
}

// Clip the viewing ray to a conservative hull below the interface. Applying
// the centre ray's shear to the far plane clips divergent rays too early.
bool wetInterval(vec3 o, vec3 d, out float lo, out float hi) {
    lo = 0.0;
    hi = 1e9;
    float depth = -o.y-uEmitter.w;
    if (abs(d.y) < 1e-7) { if (depth < 0.0) return false; }
    else if (d.y > 0.0) hi = depth/d.y;
    else lo = max(lo,depth/d.y);
    vec3 limits = waterSlopes();
    for (int i=0; i<6; ++i) {
        vec3 n = i<2 ? uAxis : (i<4 ? uSide : uSide2);
        if ((i&1)!=0) n = -n;
        if (i>=2) n += uTanHalf*uAxis;
        float offset = i<2 ? (i==0 ? 0.0 : uConeLen) : (i<4 ? uEmitter.y : uEmitter.z);
        float k = -n.y*(n.y<0.0 ? limits.y : limits.x);
        if (i==1) k -= limits.z;
        float edge = dot(n.xz,o.xz) - n.y*uEmitter.w + offset + k*depth;
        float speed = dot(n.xz,d.xz) - k*d.y;
        if (abs(speed)<1e-7) { if (edge<0.0) return false; }
        else if (speed>0.0) lo = max(lo,-edge/speed);
        else hi = min(hi,-edge/speed);
    }
    return hi>lo;
}

bool panelBounds(vec3 origin, vec3 ray, out float lo, out float hi) {
    vec3 delta = origin-uApex;
    bool hit = panelInterval(delta,ray,uTanHalf,lo,hi);
    if (uEmitter.w > 0.0) {
        float a,b;
        if (wetInterval(delta,ray,a,b)) {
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
        // A horizontal interface preserves the azimuth of a ray. Solve for
        // the apparent height at the receiver's XZ, not a three-dimensional
        // displacement. This also converges for diverging rectangular faces.
        float depth = -rel.y-uEmitter.w;
        vec2 bracket = depth*waterSlopes().xy;
        float x = clamp(-depth*uAxis.y*inversesqrt(WATER_B+uAxis.y*uAxis.y),
                        bracket.x,bracket.y);
        vec2 vertical = vec2(uSide.y,uSide2.y);
        vec2 localXZ = vec2(dot(rel.xz,uSide.xz),dot(rel.xz,uSide2.xz));
        float axisXZ = dot(rel.xz,uAxis.xz);
        vec2 slope = vec2(0);
        float invJ = 0.0;
        // Bounded Newton updates. Stop once the apparent depth is stable.
        // The bracket guards nearly grazing lanes and very small emitters.
        for (int i=0; i<=5; ++i) {
            float y = -uEmitter.w-x;
            float z = axisXZ+uAxis.y*y;
            vec2 invSize = uTanHalf/max(uEmitter.yz+uTanHalf*max(0.0,z),vec2(.0001));
            slope = (localXZ+y*vertical)*invSize;
            float py = uAxis.y+dot(slope,vertical);
            float norm2 = 1.0+dot(slope,slope);
            invJ = inversesqrt(WATER_B*norm2+py*py);
            float error = x + depth*py*invJ;
            if (i==5 || abs(error)<.00002) break;
            if (error<0.0) bracket.x = x;
            else bracket.y = x;
            vec2 ds = (uAxis.y*slope-vertical)*invSize;
            float gradient = 1.0 + depth*WATER_B*invJ*invJ*invJ *
                (dot(ds,vertical)*norm2 - py*dot(slope,ds));
            x = clamp(x-error/max(gradient,.00001),bracket.x,bracket.y);
        }
        vec3 path = uAxis+slope.x*uSide+slope.y*uSide2;
        if (path.y>=0.0) return false;
        incident = refract(normalize(path),vec3(0,1,0),1.0/WATER_N);
        underwater = depth/max(-incident.y,.001);
        // Restore the extra optical path for the forward atlas, range and falloff.
        q.y = -uEmitter.w-x;
        q += path*((WATER_N-1.0)*depth*invJ);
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
