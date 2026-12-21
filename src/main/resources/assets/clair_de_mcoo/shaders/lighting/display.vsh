#version 330 core
uniform vec4 lamps[128];
uniform mat4 vp;
flat out vec4 source;
flat out vec4 power;
void main() {
    source = lamps[2*gl_InstanceID];
    power = lamps[2*gl_InstanceID+1];
    vec2 corner = vec2(gl_VertexID & 1, gl_VertexID >> 1)*2.0-1.0;
    vec4 c = vp * vec4(source.xyz,1);
    vec2 bound = vec2(length(vec3(vp[0].x,vp[1].x,vp[2].x)),
                      length(vec3(vp[0].y,vp[1].y,vp[2].y)))*source.w;
    vec2 pos = corner;
    if(c.w > source.w) {
        vec2 edge = c.xy + bound*corner;
        pos = edge / (c.w - sign(edge*corner)*source.w);
    } else if(c.w < -source.w) pos = vec2(2);
    gl_Position = vec4(pos,0,1);
}
