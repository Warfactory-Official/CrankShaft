// SPDX-License-Identifier: MIT
// Copyright (C) 2026 movblock

layout(location = 1) in PerVertex {
    vec4 color;
    vec4 misc;
    vec2 fog;
} v_in;

layout(binding = 0) uniform sampler2D Sampler0;

layout(std140, binding = 9) uniform Fog {
    vec4 FogColor;
    float FogEnvironmentalStart;
    float FogEnvironmentalEnd;
    float FogRenderDistanceStart;
    float FogRenderDistanceEnd;
    float FogSkyEnd;
    float FogCloudsEnd;
};

layout(early_fragment_tests) in;

vec4 flw_sampleNearest(sampler2D source, vec2 uv, vec2 pixelSize, vec2 du, vec2 dv, vec2 texelScreenSize) {
    vec2 uvTexelCoords = uv / pixelSize;
    vec2 texelCenter = round(uvTexelCoords) - 0.5;
    vec2 texelOffset = uvTexelCoords - texelCenter;
    texelOffset = (texelOffset - 0.5) * pixelSize / texelScreenSize + 0.5;
    texelOffset = clamp(texelOffset, 0.0, 1.0);
    uv = (texelCenter + texelOffset) * pixelSize;
    return textureGrad(source, uv, du, dv);
}
vec4 flw_sampleAtlas(sampler2D source, vec2 uv) {
    #ifdef FLW_PIXEL_FILTER_LINEAR
    return texture(source, uv);
    #else
    vec2 pixelSize = 1.0 / vec2(textureSize(source, 0));
    vec2 du = dFdx(uv);
    vec2 dv = dFdy(uv);
    vec2 texelScreenSize = sqrt(du * du + dv * dv);
    return flw_sampleNearest(source, uv, pixelSize, du, dv, texelScreenSize);
    #endif
}

#ifndef _FLW_DEPTH_RANGE
float linear_fog_value(float vertexDistance, float fogStart, float fogEnd) {
    if (vertexDistance <= fogStart) {
        return 0.0;
    } else if (vertexDistance >= fogEnd) {
        return 1.0;
    }
    return (vertexDistance - fogStart) / (fogEnd - fogStart);
}
float total_fog_value(float spherical, float cylindrical, float envStart, float envEnd, float rdStart, float rdEnd) {
    return max(linear_fog_value(spherical, envStart, envEnd), linear_fog_value(cylindrical, rdStart, rdEnd));
}
vec4 apply_fog(vec4 inColor, float spherical, float cylindrical, float envStart, float envEnd, float rdStart, float rdEnd, vec4 fogColor) {
    float fogValue = total_fog_value(spherical, cylindrical, envStart, envEnd, rdStart, rdEnd);
    return vec4(mix(inColor.rgb, fogColor.rgb, fogValue * fogColor.a), inColor.a);
}
#endif

// 26.4: vanilla's depth-bin producer, as flw_chunk_oit's.
#include "flywheel:internal/oit_producer.glsl"

void main() {
    #ifdef _FLW_TERRAIN_OVERLAY
    _flw_terrainPrepare();
    #endif
    float linearDepth = -v_in.misc.z;

    vec4 atlasTexel = flw_sampleAtlas(Sampler0, v_in.misc.xy);
    vec4 color = atlasTexel * v_in.color;
    color = mix(FogColor * vec4(1.0, 1.0, 1.0, color.a), color, v_in.misc.w);
    float alpha = color.a;
    #ifdef _FLW_TERRAIN_OVERLAY
    alpha = _flw_terrainAlpha(alpha);
    if (alpha <= 0.0) discard;
    #else
    if (alpha < 0.1) discard;
    #endif

    #ifdef _FLW_DEPTH_RANGE
    _flw_writeDepthRange(linearDepth, gl_FragCoord.z, alpha);
    #else
    color = apply_fog(color, v_in.fog.x, v_in.fog.y,
            FogEnvironmentalStart, FogEnvironmentalEnd,
            FogRenderDistanceStart, FogRenderDistanceEnd, FogColor);

    #ifdef _FLW_TERRAIN_OVERLAY
    color = _flw_terrainShade(color);
    #endif
    _flw_oitEmit(color, linearDepth);
    #endif
}
