// A block of billboards sorted by view depth, blended by fixed function from near to far after every other occluding
// producer. Its order within itself is the draw's; what else shares the pixel splits it at its own depth: each fragment
// takes the transmittance of the finished samples in front of it, and per sample one channel multiplies up the
// transmittance of the fragments in front of that sample.

#include "flywheel:internal/sorted_textures.glsl"
#include "flywheel:internal/sorted_list.glsl"

// Fragments of the block with less than half an 8-bit step of alpha occlude nothing the resolve can show.
const float _FLW_SORTED_MIN_ALPHA = 0.5 / 255.0;
// Behind less transmittance than this neither a fragment nor what it covers shows.
const float _FLW_SORTED_MIN_FRONT = 1.0 / 512.0;

#ifdef _FLW_SORTED_ADDITIVE
_FLW_SORTED_TEXTURE(5) _flw_sortedRange;
#endif

#ifdef _FLW_SORTED_WAVELET
uniform sampler2D _flw_depthRange;
#ifdef _FLW_COEFF_ARRAY
layout(binding = 11) uniform sampler2DArray _flw_coefficients;
#else
uniform sampler2D _flw_coefficients0;
uniform sampler2D _flw_coefficients1;
uniform sampler2D _flw_coefficients2;
uniform sampler2D _flw_coefficients3;
#endif

// The transmittance the wavelets hold in front of a fragment, whose own absorbance they do not contain.
float _flw_sortedWaveletFront(vec2 range, float linearDepth) {
    if (range.x > range.y || linearDepth <= range.x) {
        return 1.0;
    }
    ivec2 px = ivec2(gl_FragCoord.xy);
    vec4 coefficients[4];
    #ifdef _FLW_COEFF_ARRAY
    for (int i = 0; i < 4; ++i) {
        coefficients[i] = texelFetch(_flw_coefficients, ivec3(px, i), 0);
    }
    #else
    coefficients[0] = texelFetch(_flw_coefficients0, px, 0);
    coefficients[1] = texelFetch(_flw_coefficients1, px, 0);
    coefficients[2] = texelFetch(_flw_coefficients2, px, 0);
    coefficients[3] = texelFetch(_flw_coefficients3, px, 0);
    #endif
    vec2 bounds = texelFetch(_flw_depthRange, px, 0).rg;
    return linearDepth >= range.y ? total_transmittance(coefficients)
            : transmittance(coefficients, (linearDepth + bounds.x) / (bounds.x + bounds.y));
}
#endif

#ifdef _FLW_SORTED_PRODUCER
// Per slice depth: through for a fragment in front of it.
void _flw_sortedSlices(vec2 range, float linearDepth, float through, out vec4 slices0, out vec4 slices1) {
    slices0 = vec4(1.0);
    slices1 = vec4(1.0);
    if (range.x <= range.y) {
        float step = (range.y - range.x) / 7.0;
        slices0 = mix(slices0, vec4(through),
                lessThanEqual(vec4(linearDepth), range.x + step * vec4(0.0, 1.0, 2.0, 3.0)));
        slices1 = mix(slices1, vec4(through),
                lessThanEqual(vec4(linearDepth), range.x + step * vec4(4.0, 5.0, 6.0, 7.0)));
    }
}

layout(early_fragment_tests) in;

// 0: the nearer batches cover the whole tile.
_FLW_SORTED_TEXTURE(8) _flw_sortedTiles;

bool _flw_sortedCovered() {
    return texelFetch(_flw_sortedTiles, ivec2(gl_FragCoord.xy) >> _FLW_SORTED_TILE_SHIFT, 0).r == 0.0;
}

// Blended by (DST_ALPHA, ONE) and (ZERO, ONE_MINUS_SRC_ALPHA): the target's alpha is the transmittance so far.
layout(location = 0) out vec4 _flw_sortedColorOut;
// MAX.
layout(location = 1) out vec4 _flw_sortedNearestOut;
// The rest multiply.
layout(location = 2) out vec4 _flw_sortedSamplesOut0;
layout(location = 3) out vec4 _flw_sortedSamplesOut1;
#ifdef _FLW_SORTED_LAYERS
layout(location = _FLW_SORTED_LAYERS) out vec4 _flw_sortedLayersOut;
#endif
#ifdef _FLW_SORTED_ADDITIVE
layout(location = _FLW_SORTED_ADDITIVE) out vec4 _flw_sortedAdditiveOut0;
layout(location = _FLW_SORTED_ADDITIVE1) out vec4 _flw_sortedAdditiveOut1;
#endif

#ifdef _FLW_SORTED_LAYERS
void _flw_sortedLayer(sampler2D color, sampler2D depth, float deviceZ, float through, inout float front,
        inout float behind) {
    ivec2 px = ivec2(gl_FragCoord.xy);
    float a = texelFetch(color, px, 0).a;
    if (a < 0.001) {
        return;
    }
    if (max(texelFetch(depth, px, 0).r, 1e-9) > deviceZ) {
        front *= 1.0 - a;
    } else {
        behind = through;
    }
}
#endif

void _flw_sortedEmit(vec4 color, float deviceZ, float linearDepth) {
    if (color.a <= 0.0) {
        discard;
    }
    float through = 1.0 - color.a;
    float front = 1.0;

    #ifdef _FLW_SORTED_WAVELET
    vec2 others = _flw_sortedRangeOf(texelFetch(_flw_depthRange, ivec2(gl_FragCoord.xy), 0).rg);
    front = _flw_sortedWaveletFront(others, linearDepth);
    _flw_sortedSlices(others, linearDepth, through, _flw_sortedSamplesOut0, _flw_sortedSamplesOut1);
    #else
    vec4 samples0 = vec4(1.0);
    vec4 samples1 = vec4(1.0);
    uint p = _flw_mlabPixelIndex();
    #ifdef _FLW_OIT_MLAB
    uint state = _flw_mlabCount[p];
    if (state != 0u) {
        // Nothing behind an opaque sample shows, so the block's whole transmittance is the one in front of it.
        if ((state & _FLW_MLAB_OPAQUE) != 0u
                && uintBitsToFloat(_flw_mlabData[_flw_mlabOpaqueSlot(p)].x) > deviceZ) {
            discard;
        }
        uint count = min(state & _FLW_MLAB_COUNT_MASK, _flw_mlabK);
        // Nearest first.
        uint nearer = 0u;
        for (; nearer < count; ++nearer) {
            uvec2 s = _flw_mlabData[_flw_mlabSlot(p, nearer)];
            if (uintBitsToFloat(s.x) <= deviceZ) {
                break;
            }
            front *= 1.0 - unpackUnorm4x8(s.y).a;
        }
        samples0 = mix(vec4(through), vec4(1.0), lessThan(uvec4(0u, 1u, 2u, 3u), uvec4(nearer)));
        samples1 = mix(vec4(through), vec4(1.0), lessThan(uvec4(4u, 5u, 6u, 7u), uvec4(nearer)));
    }
    #else
    #ifdef _FLW_OIT_KBUFFER
    uint count = min(_flw_mlabCount[p], _flw_mlabK);
    for (uint i = 0u; i < count && front >= _FLW_SORTED_MIN_FRONT; ++i) {
        uvec2 s = _flw_mlabData[p * _flw_mlabK + i];
    #else
    uint i = 0u;
    for (uint node = _flw_abufFirst(p); node != _FLW_ABUF_NULL && front >= _FLW_SORTED_MIN_FRONT; ++i) {
        _FlwAbufNode rec = _flw_abufNodes[node];
        uvec2 s = uvec2(rec.depth, rec.color);
        node = rec.next;
    #endif
        if (uintBitsToFloat(s.x) > deviceZ) {
            front *= 1.0 - unpackUnorm4x8(s.y).a;
        } else {
            samples0 = mix(samples0, vec4(through), equal(uvec4(0u, 1u, 2u, 3u), uvec4(i)));
            samples1 = mix(samples1, vec4(through), equal(uvec4(4u, 5u, 6u, 7u), uvec4(i)));
        }
    }
    #endif
    _flw_sortedSamplesOut0 = samples0;
    _flw_sortedSamplesOut1 = samples1;
    #endif

    #ifdef _FLW_SORTED_LAYERS
    vec4 layers = vec4(1.0);
    if ((_flw_mlabLayerMask & 1u) != 0u) {
        _flw_sortedLayer(_flw_layerColor, _flw_layerDepth, deviceZ, through, front, layers.x);
    }
    if ((_flw_mlabLayerMask & 2u) != 0u) {
        _flw_sortedLayer(_flw_layerColor1, _flw_layerDepth1, deviceZ, through, front, layers.y);
    }
    if ((_flw_mlabLayerMask & 4u) != 0u) {
        _flw_sortedLayer(_flw_layerColor2, _flw_layerDepth2, deviceZ, through, front, layers.z);
    }
    if ((_flw_mlabLayerMask & 8u) != 0u) {
        _flw_sortedLayer(_flw_layerColor3, _flw_layerDepth3, deviceZ, through, front, layers.w);
    }
    _flw_sortedLayersOut = layers;
    #endif

    #ifdef _FLW_SORTED_ADDITIVE
    _flw_sortedSlices(_flw_sortedRangeOf(texelFetch(_flw_sortedRange, ivec2(gl_FragCoord.xy), 0).rg), linearDepth,
            through, _flw_sortedAdditiveOut0, _flw_sortedAdditiveOut1);
    #endif

    _flw_sortedColorOut = vec4(color.rgb * color.a * front, color.a);
    _flw_sortedNearestOut = vec4(color.a >= _FLW_SORTED_MIN_ALPHA ? deviceZ : -1.0);
}
#endif

#ifdef _FLW_SORTED_EMISSION
_FLW_SORTED_TEXTURE(6) _flw_sortedAdditive0;
_FLW_SORTED_TEXTURE(7) _flw_sortedAdditive1;

float _flw_sortedAdditiveTransmittance(float linearDepth) {
    return _flw_sortedTransmittanceAt(_flw_sortedRange, _flw_sortedAdditive0, _flw_sortedAdditive1, linearDepth);
}
#endif

#ifdef _FLW_SORTED_RESOLVE
_FLW_SORTED_TEXTURE(0) _flw_sortedColor;
_FLW_SORTED_TEXTURE(1) _flw_sortedNearest;
_FLW_SORTED_TEXTURE(2) _flw_sortedSamples0;
_FLW_SORTED_TEXTURE(3) _flw_sortedSamples1;
#ifdef _FLW_SORTED_LAYERS
_FLW_SORTED_TEXTURE(4) _flw_sortedLayers;
#endif

vec4 _flw_sortedBlock;
float _flw_sortedBlockDepth;

void _flw_sortedLoad() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    _flw_sortedBlock = texelFetch(_flw_sortedColor, px, 0);
    _flw_sortedBlockDepth = texelFetch(_flw_sortedNearest, px, 0).r;
}

uvec2 _flw_sortedAttenuate(uvec2 node, float transmittance) {
    vec4 c = unpackUnorm4x8(node.y);
    c.rgb *= transmittance;
    return uvec2(node.x, packUnorm4x8(c));
}

uvec2 _flw_sortedNode(uint slot, uvec2 node) {
    // Past the last channel: before all of the block, or behind it.
    float transmittance = uintBitsToFloat(node.x) > _flw_sortedBlockDepth ? 1.0 : _flw_sortedBlock.a;
    if (slot < 8u) {
        ivec2 px = ivec2(gl_FragCoord.xy);
        vec4 four;
        if (slot < 4u) {
            four = texelFetch(_flw_sortedSamples0, px, 0);
        } else {
            four = texelFetch(_flw_sortedSamples1, px, 0);
        }
        uint lane = slot & 3u;
        transmittance = lane < 2u ? (lane == 0u ? four.x : four.y) : (lane == 2u ? four.z : four.w);
    }
    return _flw_sortedAttenuate(node, transmittance);
}

uvec2 _flw_sortedOpaque(uvec2 node) {
    return _flw_sortedAttenuate(node, _flw_sortedBlock.a);
}

#ifdef _FLW_SORTED_LAYERS
uvec2 _flw_sortedLayerNode(uint layer, uvec2 node) {
    vec4 four = texelFetch(_flw_sortedLayers, ivec2(gl_FragCoord.xy), 0);
    return _flw_sortedAttenuate(node, layer < 2u ? (layer == 0u ? four.x : four.y) : (layer == 2u ? four.z : four.w));
}
#endif
#endif
