#version 330 core
uniform sampler2D cloud;
uniform sampler2D depth;
uniform int reverseZ;
in vec2 uv;
out vec4 color;
float distanceProxy(vec2 p){
    float d=texture(depth,p).r;
    return max(reverseZ==0 ? 1.-d : d,1.e-6);
}
void main(){
    vec2 size=vec2(textureSize(cloud,0));
    vec2 f=uv*size-.5;
    vec2 q=floor(f);
    f=fract(f);
    float center=distanceProxy(uv);
    vec4 c=vec4(0);
    float sum=0.;
    for(int y=0;y<2;y++) for(int x=0;x<2;x++){
        vec2 p=(q+vec2(x,y)+.5)/size;
        float w=(x==0?1.-f.x:f.x)*(y==0?1.-f.y:f.y);
        float delta=abs(distanceProxy(p)-center)/center;
        w/=1.+64.*delta*delta;
        c+=texture(cloud,p)*w;
        sum+=w;
    }
    color=c/max(sum,.025);
}
