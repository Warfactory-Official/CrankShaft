#undef main

void main() {
    #if defined(_FLW_MLAB_EMISSION) && !defined(OIT_ADDITIVE)
    discard;
    #elif defined(_FLW_MLAB_PRODUCER) && defined(OIT_ADDITIVE)
    discard;
    #else
    _flw_nativeDepth = gl_FragCoord.z;
    #ifdef _FLW_TERRAIN_OVERLAY
    _flw_terrainPrepare();
    #endif
    _flw_nativeMain();
    #ifdef _FLW_TERRAIN_OVERLAY
    fragColor = _flw_terrainFinish(fragColor);
    #endif
    // Native fog follows sampleColorForAccumulation; use only the completed premultiplied color.
    #ifdef _FLW_MLAB_EMISSION
    // Premultiplied fog at alpha 0 is linear in colour: attenuating after it equals attenuating before.
    fragColor = _flw_mlabEmissionColor(fragColor.rgb, _flw_nativeDepth);
    #else
    _flw_mlabInsertPremul(fragColor.rgb, fragColor.a, _flw_nativeDepth);
    #endif
    #endif
}
