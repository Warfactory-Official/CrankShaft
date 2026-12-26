layout(std140) uniform _FlwComputeArgs {
    uvec4 _flw_args[4];
};

uint flw_arg(uint index) {
    return _flw_args[index >> 2u][index & 3u];
}

float flw_argf(uint index) {
    return uintBitsToFloat(flw_arg(index));
}
