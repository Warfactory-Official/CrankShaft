float flw_rearTapDepth;

// The neighbour's traced surface nearest in depth to the one being filtered, as its layer; none (~0u) leaves the tap
// what a pixel without that layer holds: no reflection.
uint flw_rearTap(vec2 coord) {
    ivec2 tap = clamp(ivec2(coord * screenSize), ivec2(0), ivec2(screenSize) - 1);
    float front = texelFetch(depthtex0, tap, 0).r;
    float opaque = texelFetch(depthtex1, tap, 0).r;
    uint nearest = 0xffffffffu;
    float distance = 3.0e38;
    for (uint node = flw_heads[uint(tap.y) * uint(screenSize.x) + uint(tap.x)]; node != 0xffffffffu;
    node = flw_nodes[node].x) {
        float depth = uintBitsToFloat(flw_nodes[node].y);
        if (depth == front || (_FLW_REVERSED_DEPTH ? depth <= opaque : depth >= opaque)) continue;
        if (abs(depth - flw_rearTapDepth) < distance) {
            distance = abs(depth - flw_rearTapDepth);
            nearest = node;
        }
    }
    return nearest;
}

vec4 _flw_rearTapValue(vec2 coord) {
    uint node = flw_rearTap(coord);
    if (node == 0xffffffffu) return vec4(0.0);
    uvec4 slot = flw_nodes[node + 2u];
    return vec4(unpackHalf2x16(slot.x), unpackHalf2x16(slot.y));
}

vec3 _flw_rearTapNormals(vec2 coord) {
    uint node = flw_rearTap(coord);
    return node == 0xffffffffu ? GetNormals(coord) : DecodeNormal(_FLW_ATTRIBUTES.xy);
}

void main() {
    ivec2 pixel = ivec2(gl_GlobalInvocationID.xy);
    if (!flw_oitActive || flw_overflow != 0u || any(greaterThanEqual(pixel, ivec2(screenSize)))) return;
    // The packed-HDR fragment of this list pixel.
    _flw_fragCoord = vec4(vec2(pixel) + 0.5 + HalfScreen * screenSize, 0.5, 1.0);
    _FLW_PIXEL_GLOBALS
    vec2 coord = (vec2(pixel) + 0.5) / screenSize;
    bool inputs = false;
    float front = texelFetch(depthtex0, pixel, 0).r;
    float opaque = texelFetch(depthtex1, pixel, 0).r;
    float back = opaque;
    for (uint node = flw_heads[uint(pixel.y) * uint(screenSize.x) + uint(pixel.x)]; node != 0xffffffffu;
    node = flw_nodes[node].x) {
        float depth = uintBitsToFloat(flw_nodes[node].y);
        if (_FLW_REVERSED_DEPTH ? depth <= opaque : depth >= opaque) continue;
        if (depth != front) {
            if (!inputs) _flw_vertexInputs();
            inputs = true;
            flw_rearTapDepth = depth;
            vec4 filtered = _flw_rearFilter(node, pixel, coord, back);
            flw_nodes[node + 2u].zw = uvec2(packHalf2x16(filtered.rg), packHalf2x16(filtered.ba));
        }
        back = depth;
    }
}
