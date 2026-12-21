#version 330 core
in vec2 vUV;
out vec4 fragColor;
uniform sampler2D uSceneDepth;
uniform vec2 uResolution;
uniform int uReverseZ;
void main() {
    // 用 Iris 的不透明场景深度做遮挡（替代 FBO 挂载硬件深度）。
    vec2 screenUv = gl_FragCoord.xy / uResolution;
    float sceneDepth = texture(uSceneDepth, screenUv).r;
    float fragDepth = gl_FragCoord.z;
    if (uReverseZ != 0) {
        // Reverse-Z: 近=1, 远=0；fragment 比场景更远时 discard。
        if (fragDepth < sceneDepth) discard;
    } else {
        // Standard-Z: 近=0, 远=1；fragment 比场景更远时 discard。
        if (fragDepth > sceneDepth) discard;
    }

    float stripe = step(0.5, fract(vUV.x * 6.0));
    vec3 magenta = vec3(1.0, 0.05, 0.85);
    vec3 cyan    = vec3(0.0, 1.0, 1.0);
    vec3 color   = mix(magenta, cyan, stripe);

    float edge = max(abs(vUV.x - 0.5), abs(vUV.y - 0.5)) * 2.0;
    float border = step(0.96, edge);
    color = mix(color, vec3(1.0), border * 0.9);

    float alpha = mix(0.82, 0.95, border);
    fragColor = vec4(color, alpha);
}
