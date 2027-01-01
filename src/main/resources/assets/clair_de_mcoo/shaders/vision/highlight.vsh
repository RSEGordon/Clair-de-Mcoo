#version 330
#moj_import <minecraft:dynamictransforms.glsl>
#moj_import <minecraft:projection.glsl>

in vec3 Position;
in vec2 UV0;
in ivec2 UV2;
in vec4 Color;

out vec2 local;
flat out vec2 extent;
flat out vec4 lightData;
flat out int shadowOnly;

void main() {
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
    extent = vec2(UV2) / 16.0;
    float padding = abs(UV0.x) - 1.0;
    shadowOnly = padding > 0.0 ? 1 : 0;
    local = vec2(sign(UV0.x), UV0.y) * (extent + padding);
    lightData = Color;
}
