// 26.4: vanilla's OIT API (include/oit.glsl) for accumulate producers replayed into the engine's insert passes;
// the stage wrapper inserts the completed premultiplied color at the producer's depth.
#include <minecraft:oit_common.glsl>

float _flw_nativeDepth;

#ifdef OIT_ACCUMULATE
vec4 sampleColorForAccumulation(vec4 color, float deviceDepth) {
    _flw_nativeDepth = deviceDepth;
    #ifdef OIT_ADDITIVE
    float alpha = 0.0;
    #else
    float alpha = color.a;
    #endif
    return vec4(color.rgb * color.a, alpha);
}

vec4 sampleColorForAccumulation(vec4 color) {
    return sampleColorForAccumulation(color, gl_FragCoord.z);
}
#endif
