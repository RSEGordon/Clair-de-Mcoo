#version 330 core
flat in vec4 source;
flat in vec4 power;
uniform sampler2D depthMap, scene;
uniform sampler3D grid;
uniform mat4 inverseVP;
uniform vec3 origin;
uniform ivec3 base;
uniform int reverseZ;
uniform int photo;
uniform vec2 size;
out vec4 color;
bool blocked(vec3 p, vec3 dir, float dist) {
    vec3 start = p + origin + dir*0.035;
    ivec3 cell = ivec3(floor(start));
    ivec3 stepDir = ivec3(sign(dir));
    vec3 stride = 1.0/max(abs(dir),vec3(0.000001));
    vec3 next = mix(fract(start),1.0-fract(start),step(vec3(0),dir))*stride;
    for(int i=0;i<12;i++) {
        vec2 code = texelFetch(grid,(cell+base)&ivec3(255),0).rg;
        if(int(round(code.r*255.0))==1 && code.g==0.0) return true;
        float t = min(next.x,min(next.y,next.z));
        if(t >= dist-0.06) break;
        ivec3 mask = ivec3(lessThanEqual(next,vec3(t)));
        cell += mask*stepDir;
        next += stride*vec3(mask);
    }
    return false;
}
void main() {
    vec2 uv = gl_FragCoord.xy/size;
    float d = texture(depthMap,uv).r;
    if(reverseZ!=0) d=1.0-d;
    vec4 h = inverseVP * vec4(uv*2.0-1.0,d*2.0-1.0,1);
    vec3 p = h.xyz/max(h.w,0.000001);
    vec3 n = cross(dFdx(p),dFdy(p));
    vec3 delta = source.xyz-p;
    float dist = length(delta);
    if(d>=1.0 || dist>=source.w || dist<0.001 || dot(n,n)<1e-16) discard;
    n=normalize(n);
    if(dot(n,p)>0.0) n=-n;
    vec3 dir=delta/dist;
    float facing=max(dot(n,dir),0.0);
    if(facing<=0.0 || blocked(p+n*0.015,dir,dist)) discard;
    float t=dist/source.w;
    float falloff=(1.0-smoothstep(0.25,1.0,t))/(1.0+7.0*t*t);
    vec3 albedo=texture(scene,uv).rgb;
    vec3 lit=power.rgb*power.a*falloff*sqrt(facing)*(0.07+1.4*sqrt(max(albedo,vec3(0))));
    if (photo != 0) { color=vec4(max(lit,vec3(0)),0); return; }
    color=vec4(lit/(1.0+max(lit.r,max(lit.g,lit.b))),0);
}
