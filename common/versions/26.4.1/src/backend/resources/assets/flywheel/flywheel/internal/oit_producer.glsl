// Far layer producers append this after their material's own declaration.
#if defined(_FLW_BINDLESS) && !defined(_FLW_BINDLESS_TEXTURES_DECLARED)
layout(set = 1, binding = 0) uniform sampler2D _flw_textures[_FLW_BINDLESS_CAPACITY];
#endif

// 26.4: vanilla's depth-bin algorithm (include/oit*.glsl); producers draw inside vanilla's OIT subpasses, reading
// DepthBoundsSampler and Bins as input attachments (GL: Mojang binds them as plain textures).
#define _FLW_OIT_DEPTH_BINS 8
#define _FLW_OIT_BIN_TARGETS 2

#ifdef _FLW_DEPTH_RANGE

#ifndef _FLW_OIT_OUTPUTS_EXTERNAL
layout(location = 0) out vec4 _flw_depthRange_out;
#endif

void _flw_writeDepthRange(float linearDepth, float deviceDepth) {
    _flw_depthRange_out = vec4(-linearDepth, linearDepth, deviceDepth, 0.0);
}

void _flw_writeDepthRange(float linearDepth, float deviceDepth, float alpha) {
    _flw_writeDepthRange(linearDepth, deviceDepth);
    // Vanilla's depth-bounds cull moves main depth to the nearest effectively opaque OIT surface.
    _flw_depthRange_out.a = alpha > 0.99 ? deviceDepth : 0.0;
}

#else

#ifndef _FLW_OIT_INSERT

#ifdef _FLW_OIT_LOCAL_READ
layout(input_attachment_index = 0, set = 0, binding = 14) uniform subpassInput DepthBoundsSampler;
#define _FLW_DEPTH_BOUNDS_FETCH() subpassLoad(DepthBoundsSampler)
#else
uniform sampler2D DepthBoundsSampler;
#define _FLW_DEPTH_BOUNDS_FETCH() texelFetch(DepthBoundsSampler, ivec2(gl_FragCoord.xy), 0)
#endif

float _flw_oitAbsorbance(float transmittance) {
    return clamp(-log(max(transmittance, 0.0001)), 0.0, 4.0);
}

float _flw_oitTransmittance(float absorbance) {
    return clamp(exp(-absorbance), 0.0001, 1.0);
}

// Vanilla's normalizeDepth over the producer's eye-linear depth.
float _flw_oitNormalizeDepth(float linearDepth) {
    const float threshold = 10.0;
    const float highFraction = float(_FLW_OIT_DEPTH_BINS - 2) / float(_FLW_OIT_DEPTH_BINS);
    vec4 bounds = _FLW_DEPTH_BOUNDS_FETCH();
    float closest = -bounds.r;
    float range = max(bounds.g - closest, 0.0001);
    float within = clamp(linearDepth - closest, 0.0, range);
    if (highFraction * range <= threshold) {
        return within / range;
    } else if (within <= threshold) {
        return within / threshold * highFraction;
    }
    return highFraction + (within - threshold) / (range - threshold) * (1.0 - highFraction);
}

#endif

#ifdef _FLW_COLLECT_COEFFS

#ifndef _FLW_OIT_OUTPUTS_EXTERNAL
layout(location = 0) out vec4 _flw_bins0;
layout(location = 1) out vec4 _flw_bins1;
#endif

// Vanilla's addTransmittance.
void _flw_oitAddTransmittance(float transmittance, float linearDepth) {
    float absorbance = _flw_oitAbsorbance(transmittance);
    float binF = _flw_oitNormalizeDepth(linearDepth) * float(_FLW_OIT_DEPTH_BINS - 1);
    int bin = int(floor(binF));
    float inBin = absorbance * (1.0 - fract(binF));
    vec4 bins[_FLW_OIT_BIN_TARGETS];
    for (int target = 0; target < _FLW_OIT_BIN_TARGETS; target++) {
        for (int i = 0; i < 4; i++) {
            int index = target * 4 + i;
            bins[target][i] = index > bin ? absorbance : (index == bin ? inBin : 0.0);
        }
    }
    _flw_bins0 = bins[0];
    _flw_bins1 = bins[1];
}

#endif

#ifdef _FLW_EVALUATE

#ifndef _FLW_OIT_INSERT

#ifdef _FLW_OIT_LOCAL_READ
layout(input_attachment_index = 2, set = 0, binding = 24) uniform subpassInput Bins0;
layout(input_attachment_index = 3, set = 0, binding = 25) uniform subpassInput Bins1;
#define _FLW_BINS_FETCH(dst) dst[0] = subpassLoad(Bins0); dst[1] = subpassLoad(Bins1)
#else
uniform sampler2D Bins0;
uniform sampler2D Bins1;
#define _FLW_BINS_FETCH(dst) dst[0] = texelFetch(Bins0, ivec2(gl_FragCoord.xy), 0); \
    dst[1] = texelFetch(Bins1, ivec2(gl_FragCoord.xy), 0)
#endif

// Vanilla's sampleTransmittance.
float _flw_oitSampleTransmittance(float depth, float currentTransmittance) {
    vec4 samples[_FLW_OIT_BIN_TARGETS];
    _FLW_BINS_FETCH(samples);
    float bins[_FLW_OIT_DEPTH_BINS];
    for (int i = 0; i < _FLW_OIT_BIN_TARGETS; i++) {
        for (int j = 0; j < 4; j++) {
            bins[i * 4 + j] = samples[i][j];
        }
    }
    if (bins[_FLW_OIT_DEPTH_BINS - 1] == 0.0) {
        return 1.0;
    }
    float measured = depth * float(_FLW_OIT_DEPTH_BINS - 1);
    float withinBin = fract(measured);
    int indexB = clamp(int(floor(measured)), 0, _FLW_OIT_DEPTH_BINS - 1);
    bool sampleA = indexB >= 1;
    float b = bins[indexB] - _flw_oitAbsorbance(currentTransmittance) * (1.0 - withinBin);
    float a = sampleA ? bins[indexB - 1] : 0.0;
    float lerpAlpha = measured >= float(_FLW_OIT_DEPTH_BINS) ? 1.0 : withinBin;
    return _flw_oitTransmittance(mix(a, b, lerpAlpha));
}

#endif

#ifndef _FLW_OIT_OUTPUTS_EXTERNAL
layout(location = 0) out vec4 _flw_accumulate;
#endif

#endif

#ifndef _FLW_OIT_INSERT

void _flw_oitEmitPremul(vec3 premultiplied, float alpha, float linearDepth) {
    #ifdef _FLW_COLLECT_COEFFS
    _flw_oitAddTransmittance(1.0 - alpha, linearDepth);
    #endif

    #ifdef _FLW_EVALUATE
    float transmittance = _flw_oitSampleTransmittance(_flw_oitNormalizeDepth(linearDepth), 1.0 - alpha);
    _flw_accumulate = vec4(premultiplied, alpha) * transmittance;
    #endif
}

#endif

#if defined(_FLW_OIT_EMISSION) && !defined(_FLW_OIT_INSERT)

// ORDER_INDEPENDENT_ADDITIVE: vanilla's OIT_ADDITIVE accumulation, colour without coverage.
void _flw_oitEmitAdditive(vec3 premultiplied, float linearDepth) {
    _flw_accumulate = vec4(premultiplied, 0.0) * _flw_oitSampleTransmittance(_flw_oitNormalizeDepth(linearDepth), 1.0);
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
