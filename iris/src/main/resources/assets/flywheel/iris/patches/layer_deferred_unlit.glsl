// Far-to-near order lets the front surface recover the depth directly behind it and its unlit
// flag in one traversal. The opaque surface bounds the segment even if there is no captured front.
bool flw_farFront(ivec2 pixel, float front, inout float solid) {
    for (uint node = flw_farHead(pixel); node != 0xffffffffu; node = flw_nodes[node].x) {
        float depth = uintBitsToFloat(flw_nodes[node].y);
        if (depth == front) return (flw_nodes[node + 1u].w & FLW_LAYER_UNLIT) != 0u;
        if (_FLW_REVERSED_DEPTH ? depth > front : depth < front) break;
        if (_FLW_REVERSED_DEPTH ? depth > solid : depth < solid) solid = depth;
    }
    return false;
}
