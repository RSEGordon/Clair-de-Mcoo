#version 330 core

in vec2 vUV;
layout(location = 0) out vec4 fragColor;

uniform sampler2D uRadianceTex;
uniform bool uHdrCapture;
uniform sampler2D uSurfaceLitTex;
uniform sampler2D uSceneColor;
uniform sampler2D uSceneDepth;
uniform mat4 uInvProj;
uniform int uReverseZ;
uniform vec2 uResolution;
uniform vec2 uHalfRes;
uniform float uMaxOpacity;
uniform vec3 uFogColor;
uniform int uSurfaceLightEnabled;
uniform float uSurfaceLightIntensity;

float linearSceneDepth(vec2 uv) {
    float d = texture(uSceneDepth, clamp(uv, vec2(0.0005), vec2(0.9995))).r;
    float farValue = (uReverseZ != 0) ? 0.0 : 1.0;
    if (abs(d - farValue) <= 1.0e-7) {
        return 512.0;
    }
    float ndcZ = (uReverseZ != 0) ? (1.0 - d) * 2.0 - 1.0 : d * 2.0 - 1.0;
    vec4 viewPos = uInvProj * vec4(uv * 2.0 - 1.0, ndcZ, 1.0);
    if (viewPos.w <= 1.0e-6) {
        return 512.0;
    }
    return min(length(viewPos.xyz / viewPos.w), 512.0);
}

void main() {
    vec2 uv = gl_FragCoord.xy / uResolution;
    // Depth UVs cover the full scene. The optical viewport can be smaller than its FBO.
    vec2 halfCoord = uv * uHalfRes - vec2(0.5);
    vec2 baseCell = floor(halfCoord);
    vec2 f = clamp(halfCoord - baseCell, vec2(0.0), vec2(1.0));
    vec2 invHalf = 1.0 / max(uHalfRes, vec2(1.0));
    vec2 uv00 = (baseCell + vec2(0.5, 0.5)) * invHalf;
    vec2 uv10 = (baseCell + vec2(1.5, 0.5)) * invHalf;
    vec2 uv01 = (baseCell + vec2(0.5, 1.5)) * invHalf;
    vec2 uv11 = (baseCell + vec2(1.5, 1.5)) * invHalf;

    float zCenter = linearSceneDepth(uv);
    float depthScale = max(0.08 * zCenter, 0.25);
    float w00 = (1.0 - f.x) * (1.0 - f.y)
            * exp(-abs(linearSceneDepth(uv00) - zCenter) / depthScale);
    float w10 = f.x * (1.0 - f.y)
            * exp(-abs(linearSceneDepth(uv10) - zCenter) / depthScale);
    float w01 = (1.0 - f.x) * f.y
            * exp(-abs(linearSceneDepth(uv01) - zCenter) / depthScale);
    float w11 = f.x * f.y
            * exp(-abs(linearSceneDepth(uv11) - zCenter) / depthScale);
    float wSum = w00 + w10 + w01 + w11;

    vec3 radiance;
    vec3 rawSpot;
    if (wSum > 1.0e-4) {
        float invW = 1.0 / wSum;
        vec2 scale = uHalfRes / vec2(textureSize(uRadianceTex, 0));
        vec2 last = vec2(1.0) - 0.5 * invHalf;
        uv00 = min(uv00, last) * scale;
        uv10 = min(uv10, last) * scale;
        uv01 = min(uv01, last) * scale;
        uv11 = min(uv11, last) * scale;
        radiance = (texture(uRadianceTex, uv00).rgb * w00
                + texture(uRadianceTex, uv10).rgb * w10
                + texture(uRadianceTex, uv01).rgb * w01
                + texture(uRadianceTex, uv11).rgb * w11) * invW;
        rawSpot = (texture(uSurfaceLitTex, uv00).rgb * w00
                + texture(uSurfaceLitTex, uv10).rgb * w10
                + texture(uSurfaceLitTex, uv01).rgb * w01
                + texture(uSurfaceLitTex, uv11).rgb * w11) * invW;
    } else {
        // All four neighbours are on another surface. A plain bilinear
        // fallback would paste background light onto a thin foreground limb.
        discard;
    }

    float peak = max(max(radiance.r, radiance.g), radiance.b);
    float minc = min(min(radiance.r, radiance.g), radiance.b);
    float saturation = (peak - minc) / max(peak, 1.0e-4);
    radiance = mix(radiance, uFogColor * peak, 0.10 * (1.0 - saturation));
    vec3 beamOut = (1.0 - exp(-radiance)) * uMaxOpacity;

    vec3 litDelta = vec3(0.0);
    if (uSurfaceLightEnabled != 0) {
        vec3 spotLight = rawSpot * uSurfaceLightIntensity;
        vec3 sceneCol = texture(uSceneColor, uv).rgb;
        float sceneLuma = max(dot(sceneCol, vec3(0.2126, 0.7152, 0.0722)), 1.0e-4);
        vec3 surfaceTint = clamp(sceneCol / max(sceneLuma, 0.045),
                vec3(0.0), vec3(2.2));
        vec3 litColor = surfaceTint * max(sceneLuma, 0.075) * spotLight * 2.85;
        litDelta = litColor + spotLight * 0.03;
        if (!uHdrCapture) {
            litDelta = litDelta / (1.0 + 0.55 * litDelta);
            litDelta = min(litDelta * 0.85, vec3(0.985));
        }
    }
    if (uHdrCapture) {
        fragColor = vec4(max(radiance * uMaxOpacity + litDelta * 0.85, vec3(0.0)), 0.0);
        return;
    }
    vec3 finalOut = 1.0 - (1.0 - beamOut) * (1.0 - litDelta);
    if (max(max(finalOut.r, finalOut.g), finalOut.b) < 1.0e-4) discard;
    fragColor = vec4(finalOut, 0.0);
}
