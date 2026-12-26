layout(std430, binding = _FLW_COUNTS_BINDING) buffer FlwCounts {
    coherent uint flw_count;
    coherent uint flw_overflow;
    coherent uint flw_maxLayers;
    coherent uint flw_pad;
    // Keep the read-mostly draw flag away from the allocation atomics.
    uint flw_countsPadding[2];
    // std430 aligns this command to byte 32. Each dispatch layer names one occupied tile.
    uvec4 flw_rearDispatch;
    uint flw_rearPadding[20];
    // Material draws only set this; storage barriers publish it to light draws and composites.
    uint flw_needsLight;
};
