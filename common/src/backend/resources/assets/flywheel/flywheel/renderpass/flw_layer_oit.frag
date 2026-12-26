#ifndef _FLW_OIT_INSERT
#include "flywheel:internal/oit_producer.glsl"
#endif

uniform sampler2D _flw_layerColor;
uniform sampler2D _flw_layerDepth;

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    vec4 layer = texelFetch(_flw_layerColor, px, 0);
    if (layer.a < 0.001) {
        discard;
    }

    float deviceDepth = max(texelFetch(_flw_layerDepth, px, 0).r, 1e-9);

    #ifdef _FLW_OIT_INSERT

    // Clouds and weather were already depth-tested against the opaque scene when drawn into their layers.
    _flw_mlabInsertPremul(layer.rgb, layer.a, deviceDepth);

    #else

    gl_FragDepth = deviceDepth;

    #ifdef _FLW_DEPTH_PROJECTION
    // 26.3: the camera projects with a finite far plane. Undo the viewport depth conversion first.
    float ndcDepth = deviceDepth;
    #ifndef _FLW_DEPTH_ZERO_TO_ONE
    ndcDepth = deviceDepth * 2.0 - 1.0;
    #endif
    float linearDepth = ProjMat[3][2] / (ndcDepth + ProjMat[2][2]);
    #else
    // 26.2: infinite reversed-Z, znear 0.05: device = znear / eyeLinear.
    float linearDepth = 0.05 / deviceDepth;
    #endif

    #ifdef _FLW_DEPTH_RANGE

    _flw_writeDepthRange(linearDepth, deviceDepth);

    #else

    _flw_oitEmitPremul(layer.rgb, layer.a, linearDepth);

    #endif

    #endif
}
