#undef main

void main() {
    #if (defined(_FLW_OIT_EMISSION) || defined(_FLW_MLAB_EMISSION)) && !defined(OIT_ADDITIVE)
    discard;
    #elif (defined(_FLW_EVALUATE) && !defined(_FLW_OIT_EMISSION) || defined(_FLW_MLAB_PRODUCER)) && defined(OIT_ADDITIVE)
    discard;
    #else
    #ifdef _FLW_TERRAIN_OVERLAY
    _flw_terrainPrepare();
    #endif
    _flw_nativeMain();
    #if defined(_FLW_TERRAIN_OVERLAY) && !defined(OIT_ALPHA_ONLY)
    fragColor = _flw_terrainFinish(fragColor);
    #endif
    // Native fog follows sampleColorForAccumulation; use only the completed premultiplied color.
    #ifdef _FLW_MLAB_EMISSION
    // Premultiplied fog at alpha 0 is linear in colour: attenuating after it equals attenuating before.
    fragColor = _flw_mlabEmissionColor(fragColor.rgb, gl_FragCoord.z);
    #elif defined(_FLW_OIT_INSERT)
    _flw_mlabInsertPremul(fragColor.rgb, fragColor.a, gl_FragCoord.z);
    #endif
    #endif
}
