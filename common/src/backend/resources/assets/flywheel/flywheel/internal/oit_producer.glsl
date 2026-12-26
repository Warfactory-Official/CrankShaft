// Far layer producers append this after their material's own declaration.
#if defined(_FLW_BINDLESS) && !defined(_FLW_BINDLESS_TEXTURES_DECLARED)
layout(set = 1, binding = 0) uniform sampler2D _flw_textures[_FLW_BINDLESS_CAPACITY];
#endif

#ifdef _FLW_DEPTH_RANGE

#ifndef _FLW_OIT_OUTPUTS_EXTERNAL
layout(location = 0) out vec4 _flw_depthRange_out;
#endif

void _flw_writeDepthRange(float linearDepth, float deviceDepth) {
    vec2 bounds = vec2(-linearDepth + 1e-5, linearDepth + 1e-2);
    #ifdef _FLW_DEPTH_BOUNDS_FP16
    // Add one relative FP16 epsilon to each MAX-blended bound so a pixel with one
    // translucent surface keeps a nonzero interval after conversion to the attachment format.
    bounds += vec2(linearDepth * (1.0 / 1024.0));
    #endif
    _flw_depthRange_out = vec4(bounds, deviceDepth, 0.0);
}

void _flw_writeDepthRange(float linearDepth, float deviceDepth, float alpha) {
    _flw_writeDepthRange(linearDepth, deviceDepth);
    // Native Improved Transparency culls fully opaque terrain before preparing cloud and water depths.
    _flw_depthRange_out.a = alpha > 0.99 ? deviceDepth : 0.0;
}

#else

#ifndef _FLW_OIT_INSERT

// _FLW_OIT_READS_BOUND: a raw window binds its reads; the reserved bindless slots hold the main chain's, and a frame's
// chains disagree on them.
#ifdef _FLW_OIT_LOCAL_READ
layout(input_attachment_index = 0, set = 0, binding = 14) uniform subpassInput _flw_depthRange;
#define _FLW_DEPTH_RANGE_FETCH() subpassLoad(_flw_depthRange)
#elif defined(_FLW_BINDLESS) && !defined(_FLW_OIT_READS_BOUND)
#define _FLW_DEPTH_RANGE_FETCH() texelFetch(_flw_textures[4], ivec2(gl_FragCoord.xy), 0)
#else
uniform sampler2D _flw_depthRange;
#define _FLW_DEPTH_RANGE_FETCH() texelFetch(_flw_depthRange, ivec2(gl_FragCoord.xy), 0)
#endif

#if defined(_FLW_BINDLESS) && !defined(_FLW_OIT_READS_BOUND)
#define _flw_blueNoise _flw_textures[3]
#else
uniform sampler2D _flw_blueNoise;
#endif

const float _FLW_OIT_NOISE = 0.07;

float tented_blue_noise(float normalizedDepth) {
    float tentIn = abs(normalizedDepth * 2. - 1);
    float tentIn2 = tentIn * tentIn;
    float tentIn4 = tentIn2 * tentIn2;
    float tent = 1 - (tentIn2 * tentIn4);

    float b = texture(_flw_blueNoise, gl_FragCoord.xy / vec2(64)).r;

    return b * tent;
}

#endif

#ifdef _FLW_COLLECT_COEFFS

#ifndef _FLW_OIT_OUTPUTS_EXTERNAL
layout(location = 0) out vec4 _flw_coeffs0;
layout(location = 1) out vec4 _flw_coeffs1;
layout(location = 2) out vec4 _flw_coeffs2;
layout(location = 3) out vec4 _flw_coeffs3;
#endif

#endif

#ifdef _FLW_EVALUATE

#ifdef _FLW_OIT_LOCAL_READ
layout(input_attachment_index = 1, set = 0, binding = 24) uniform subpassInput _flw_coefficients0;
layout(input_attachment_index = 2, set = 0, binding = 25) uniform subpassInput _flw_coefficients1;
layout(input_attachment_index = 3, set = 0, binding = 26) uniform subpassInput _flw_coefficients2;
layout(input_attachment_index = 4, set = 0, binding = 27) uniform subpassInput _flw_coefficients3;
#define _FLW_FETCH_COEFFS(dst) dst[0] = subpassLoad(_flw_coefficients0); \
    dst[1] = subpassLoad(_flw_coefficients1); \
    dst[2] = subpassLoad(_flw_coefficients2); \
    dst[3] = subpassLoad(_flw_coefficients3)
#elif defined(_FLW_BINDLESS) && !defined(_FLW_OIT_READS_BOUND)
#define _FLW_FETCH_COEFFS(dst) dst[0] = texelFetch(_flw_textures[5], ivec2(gl_FragCoord.xy), 0); \
    dst[1] = texelFetch(_flw_textures[6], ivec2(gl_FragCoord.xy), 0); \
    dst[2] = texelFetch(_flw_textures[7], ivec2(gl_FragCoord.xy), 0); \
    dst[3] = texelFetch(_flw_textures[8], ivec2(gl_FragCoord.xy), 0)
#elif defined(_FLW_COEFF_ARRAY)
#if __VERSION__ >= 420
layout(binding = 11) uniform sampler2DArray _flw_coefficients;
#else
uniform sampler2DArray _flw_coefficients;
#endif
#define _FLW_FETCH_COEFFS(dst) dst[0] = texelFetch(_flw_coefficients, ivec3(gl_FragCoord.xy, 0), 0); \
    dst[1] = texelFetch(_flw_coefficients, ivec3(gl_FragCoord.xy, 1), 0); \
    dst[2] = texelFetch(_flw_coefficients, ivec3(gl_FragCoord.xy, 2), 0); \
    dst[3] = texelFetch(_flw_coefficients, ivec3(gl_FragCoord.xy, 3), 0)
#else
uniform sampler2D _flw_coefficients0;
uniform sampler2D _flw_coefficients1;
uniform sampler2D _flw_coefficients2;
uniform sampler2D _flw_coefficients3;
#define _FLW_FETCH_COEFFS(dst) dst[0] = texelFetch(_flw_coefficients0, ivec2(gl_FragCoord.xy), 0); \
    dst[1] = texelFetch(_flw_coefficients1, ivec2(gl_FragCoord.xy), 0); \
    dst[2] = texelFetch(_flw_coefficients2, ivec2(gl_FragCoord.xy), 0); \
    dst[3] = texelFetch(_flw_coefficients3, ivec2(gl_FragCoord.xy), 0)
#endif

#ifndef _FLW_OIT_OUTPUTS_EXTERNAL
layout(location = 0) out vec4 _flw_accumulate;
#endif

#endif

#ifdef _FLW_SORTED_BEHIND
// GL: the transmittance of a sorted block (sorted.glsl) in front.
#include "flywheel:internal/sorted_textures.glsl"
#ifdef _FLW_OIT_EMISSION
_FLW_SORTED_TEXTURE(5) _flw_sortedRange;
_FLW_SORTED_TEXTURE(6) _flw_sortedAdditive0;
_FLW_SORTED_TEXTURE(7) _flw_sortedAdditive1;
#define _FLW_SORTED_IN_FRONT(linearDepth) _flw_sortedTransmittanceAt(_flw_sortedRange, _flw_sortedAdditive0, \
        _flw_sortedAdditive1, linearDepth)
#else
_FLW_SORTED_TEXTURE(2) _flw_sortedSamples0;
_FLW_SORTED_TEXTURE(3) _flw_sortedSamples1;
#define _FLW_SORTED_IN_FRONT(linearDepth) _flw_sortedTransmittanceAt(_flw_depthRange, _flw_sortedSamples0, \
        _flw_sortedSamples1, linearDepth)
#endif
#endif

#ifndef _FLW_OIT_INSERT

void _flw_oitEmitPremul(vec3 premultiplied, float alpha, float linearDepth) {
    vec2 depthRange = _FLW_DEPTH_RANGE_FETCH().rg;
    float delta = depthRange.x + depthRange.y;
    float our_depth = (linearDepth + depthRange.x) / delta;

    float our_transmittance = 1. - alpha;
    if (our_transmittance > 1e-5) {
        our_depth -= tented_blue_noise(our_depth) * _FLW_OIT_NOISE;
    }

    #ifdef _FLW_COLLECT_COEFFS

    vec4[4] result;
    result[0] = vec4(0.);
    result[1] = vec4(0.);
    result[2] = vec4(0.);
    result[3] = vec4(0.);

    add_transmittance(result, our_transmittance, our_depth);

    _flw_coeffs0 = result[0];
    _flw_coeffs1 = result[1];
    _flw_coeffs2 = result[2];
    _flw_coeffs3 = result[3];

    #endif

    #ifdef _FLW_EVALUATE

    vec4 _flw_coeffTexels[4];
    _FLW_FETCH_COEFFS(_flw_coeffTexels);
    float transmittance = signal_corrected_transmittance(_flw_coeffTexels, our_depth, our_transmittance);

    _flw_accumulate = vec4(premultiplied, alpha) * transmittance;
    #ifdef _FLW_SORTED_BEHIND
    // The composite normalizes by alpha, which the block does not take part in.
    _flw_accumulate.rgb *= _FLW_SORTED_IN_FRONT(linearDepth);
    #endif

    #endif
}

#endif

#if defined(_FLW_OIT_EMISSION) && !defined(_FLW_OIT_INSERT)

// ORDER_INDEPENDENT_ADDITIVE: absent from the depth range and coefficients (occludes nothing), so evaluated
// without signal correction and accumulated into the emission target by its own EVALUATE pass. our_depth may leave
// [0, 1]: the tent goes negative there, and absorbance() below 0 interpolates into bin 0.
void _flw_oitEmitAdditive(vec3 premultiplied, float linearDepth) {
    vec2 depthRange = _FLW_DEPTH_RANGE_FETCH().rg;
    float our_depth = (linearDepth + depthRange.x) / (depthRange.x + depthRange.y);
    our_depth = max(our_depth - tented_blue_noise(clamp(our_depth, 0., 1.)) * _FLW_OIT_NOISE, 0.);

    vec4 _flw_coeffTexels[4];
    _FLW_FETCH_COEFFS(_flw_coeffTexels);
    _flw_accumulate = vec4(premultiplied * transmittance(_flw_coeffTexels, our_depth), 0.);
    #ifdef _FLW_SORTED_BEHIND
    _flw_accumulate.rgb *= _FLW_SORTED_IN_FRONT(linearDepth);
    #endif
}

#endif

#ifdef _FLW_OIT_INSERT
#define _flw_oitEmit(color, linearDepth) _flw_mlabInsert(color, gl_FragCoord.z)
#else
void _flw_oitEmit(vec4 color, float linearDepth) {
_flw_oitEmitPremul(color.rgb * color.a, color.a, linearDepth);
}
#endif

#endif
