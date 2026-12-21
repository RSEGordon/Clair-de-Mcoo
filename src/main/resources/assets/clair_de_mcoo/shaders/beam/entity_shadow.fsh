#version 330 core
in float vAxial;
layout(location = 0) out float outDist;

void main() {
    outDist = vAxial;
}
