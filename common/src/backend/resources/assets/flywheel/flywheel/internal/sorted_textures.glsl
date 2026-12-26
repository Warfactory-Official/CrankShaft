#define _FLW_SORTED_TEXTURE(n) layout(binding = 40 + n) uniform sampler2D

// View depths of the pixel's nearest and farthest fragment, as _flw_writeDepthRange stored them; none: x > y.
vec2 _flw_sortedRangeOf(vec2 bounds) {
    return vec2(-bounds.x, bounds.y);
}

// A sorted block's transmittance in front of a depth in a range: exact at eight depths from its near to its far end,
// linear between them.
float _flw_sortedTransmittanceAt(sampler2D bounds, sampler2D slices0, sampler2D slices1, float linearDepth) {
    ivec2 px = ivec2(gl_FragCoord.xy);
    vec2 range = _flw_sortedRangeOf(texelFetch(bounds, px, 0).rg);
    float at = clamp((linearDepth - range.x) / max(range.y - range.x, 1e-6), 0.0, 1.0) * 7.0;
    vec4 a = texelFetch(slices0, px, 0);
    vec4 b = texelFetch(slices1, px, 0);
    float slices[8] = float[8](a.x, a.y, a.z, a.w, b.x, b.y, b.z, b.w);
    int i = min(int(at), 6);
    return mix(slices[i], slices[i + 1], at - float(i));
}
