#moj_import <minecraft:fog.glsl>
#moj_import <minecraft:dynamictransforms.glsl>

#include "flywheel:internal/oit_producer.glsl"

// Perf: OIT producers never write depth but do `discard` -- force the early depth test.
#if !defined(_FLW_OIT_INSERT) && __VERSION__ >= 420
layout(early_fragment_tests) in;
#endif

in vec4 vertexColor;
in vec2 texCoord0;
in vec2 lightCoord;
flat in ivec2 overlayCoord;
in float sphericalVertexDistance;
in float cylindricalVertexDistance;
in float flw_oitViewZ; // eye-space Z (negative looking down -Z); eye-linear depth = -flw_oitViewZ
#ifdef _FLW_DEBUG
// (stable instance id, mesh base vertex) -- upstream common.vert's _flw_ids, emitted by the debug vertex variant.
flat in uvec2 _flw_ids;
#endif

#if !defined(_FLW_DEPTH_RANGE) || defined(_FLW_DEPTH_RANGE_DISCARD)

#ifdef _FLW_BINDLESS
flat in uint _flw_texIndex;
#define Sampler0 _flw_textures[nonuniformEXT(_flw_texIndex)]
#define Sampler1 _flw_textures[1]
#define Sampler2 _flw_textures[2]
#else
#ifdef _FLW_BINDLESS_GL
layout(std430, binding = 8) restrict readonly buffer _FlwTextureHandles {
    uvec2 _flw_textureHandles[];
};
flat in uint _flw_texIndex;
#define Sampler0 sampler2D(_flw_textureHandles[_flw_texIndex])
#else
uniform sampler2D Sampler0; // atlas
#endif
uniform sampler2D Sampler1; // overlay
uniform sampler2D Sampler2; // lightmap
#endif

#endif

void main() {
    #ifdef _FLW_SORTED_PRODUCER
    if (_flw_sortedCovered()) {
        discard;
    }
    #endif
    float linearDepth = -flw_oitViewZ;

    #if defined(_FLW_DEPTH_RANGE) && !defined(_FLW_DEPTH_RANGE_DISCARD)

    _flw_writeDepthRange(linearDepth, gl_FragCoord.z);

    #else

    flw_vertexColor = vertexColor;
    flw_sampleColor = texture(Sampler0, texCoord0);
    flw_fragColor = flw_vertexColor * flw_sampleColor * ColorModulator;
    flw_fragLight = lightCoord;
    _flw_unpackMaterialProperties(_flw_packedMaterial.y, flw_material);
    flw_materialFragment();
    // Perf: COLLECT_COEFFS/DEPTH_RANGE read alpha only and NV does not dead-code the light chain => skip it explicitly.
    // Invariant: light shaders never write alpha.
    #if !defined(_FLW_COLLECT_COEFFS) && !defined(_FLW_DEPTH_RANGE)
    flw_shaderLight();
    #endif

    // Per-material cutout; uber dispatches on the draw command's cutout index.
    #ifdef _FLW_UBER_FRAGMENT
    if (flw_discardPredicateUber(_flw_packedMaterial.x & 0xFFFFu, flw_fragColor)) {
        discard;
    }
    #elif defined(_FLW_USE_DISCARD)
    if (flw_discardPredicate(flw_fragColor)) {
        discard;
    }
    #endif

    #if !defined(_FLW_COLLECT_COEFFS) && !defined(_FLW_DEPTH_RANGE)
    float diffuseFactor = _flw_diffuseFactor();
    flw_fragColor.rgb *= diffuseFactor;
    if (flw_material.useOverlay) {
        vec4 overlay = texelFetch(Sampler1, overlayCoord, 0);
        flw_fragColor.rgb = mix(overlay.rgb, flw_fragColor.rgb, overlay.a);
    }
    vec4 lightColor = vec4(1.);
    if (flw_material.useLight) {
        lightColor = texture(Sampler2, clamp(flw_fragLight + 0.5 / 16.0, vec2(0.5 / 16.0), vec2(15.5 / 16.0)));
        // Lightmap alpha is 1 by construction.
        flw_fragColor.rgb *= lightColor.rgb;
    }
    #endif

    #ifdef _FLW_DEBUG
    #if defined(_FLW_COLLECT_COEFFS) || defined(_FLW_DEPTH_RANGE)
    flw_fragColor.a = 1.; // every debug mode below writes alpha 1
    #elif _FLW_DEBUG == 1
    flw_fragColor = vec4(flw_vertexNormal * .5 + .5, 1.);
    #elif _FLW_DEBUG == 2
    flw_fragColor = _flw_id2Color(_flw_ids.x);
    #elif _FLW_DEBUG == 3
    flw_fragColor = vec4(vec2((flw_fragLight * 15.0 + 0.5) / 16.), 0., 1.);
    #elif _FLW_DEBUG == 4
    flw_fragColor = lightColor;
    #elif _FLW_DEBUG == 5
    flw_fragColor = vec4(vec2(overlayCoord) / 16., 0., 1.);
    #elif _FLW_DEBUG == 6
    flw_fragColor = vec4(vec3(diffuseFactor), 1.);
    #elif _FLW_DEBUG == 7
    flw_fragColor = _flw_id2Color(_flw_ids.y);
    #endif
    #endif
    #ifdef _FLW_UBER_FRAGMENT
    vec4 color = flw_fogFilterUber(_flw_packedMaterial.x >> 16u, flw_fragColor, sphericalVertexDistance, cylindricalVertexDistance);
    #else
    vec4 color = flw_fogFilter(flw_fragColor, sphericalVertexDistance, cylindricalVertexDistance);
    #endif

    #ifndef _FLW_OIT_INSERT
    // Exact: alpha 0 adds no absorbance or premultiplied color => keep it out of every pass, depth range included.
    if (color.a <= 0.) {
        discard;
    }
    #endif

    #ifdef _FLW_DEPTH_RANGE
    _flw_writeDepthRange(linearDepth, gl_FragCoord.z);
    #elif defined(_FLW_SORTED_PRODUCER)
    _flw_sortedEmit(color, gl_FragCoord.z, linearDepth);
    #elif defined(_FLW_SORTED_EMISSION)
    _flw_mlabEmit(color.rgb * color.a * _flw_sortedAdditiveTransmittance(linearDepth), gl_FragCoord.z);
    #elif defined(_FLW_MLAB_EMISSION)
    _flw_mlabEmit(color.rgb * color.a, gl_FragCoord.z);
    #elif defined(_FLW_OIT_EMISSION)
    _flw_oitEmitAdditive(color.rgb * color.a, linearDepth);
    #else
    _flw_oitEmit(color, linearDepth);
    #endif

    #endif
}
