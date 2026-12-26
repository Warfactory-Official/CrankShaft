// Luminance-compressed mean, as the pack's own specular filters: single-sample fireflies do not dominate.
const float FLW_REAR_COMPRESSION = 0.25;

vec4 flw_rearRaw(uint node) {
    uvec2 slot = flw_nodes[node + _FLW_REAR_SLOT].xy;
    return vec4(unpackHalf2x16(slot.x), unpackHalf2x16(slot.y));
}

vec3 flw_rearPosition(ivec2 pixel, uint node) {
    return _FLW_REAR_POSITION;
}

vec3 flw_rearNormal(ivec2 pixel, uint node) {
    return _FLW_REAR_NORMAL;
}

vec4 flw_rearCompress(vec4 value) {
    return vec4(value.rgb * pow(length(value.rgb) + 1e-13, FLW_REAR_COMPRESSION - 1.0), value.a);
}

vec4 flw_rearExpand(vec4 value) {
    return vec4(value.rgb * pow(length(value.rgb) + 1e-13, 1.0 / FLW_REAR_COMPRESSION - 1.0), value.a);
}

const uint FLW_REAR_FILTER_LAYERS = 4u;

// Each 8x8 group shares the two most common rear surfaces and a two-pixel border.
// Two 48-byte entries per texel fit in 13.5 KiB. Extra layers follow the same list in storage.
const int FLW_REAR_STRIDE = 12;
const int FLW_REAR_AREA = FLW_REAR_STRIDE * FLW_REAR_STRIDE;
struct FlwRearSurface {
    vec3 position;
    uint node;
    vec3 normal;
    uint next;
    vec4 radiance;
};
shared FlwRearSurface flw_rearTile[2 * FLW_REAR_AREA];

uint flw_rearNext(ivec2 pixel, uint node) {
    if (node == 0xffffffffu) return node;
    float front = texelFetch(depthtex0, pixel, 0).x;
    float opaque = _FLW_REAR_OPAQUE;
    for (; node != 0xffffffffu; node = flw_nodes[node].x) {
        float depth = uintBitsToFloat(flw_nodes[node].y);
        if (depth != front && (_FLW_REVERSED_DEPTH ? depth > opaque : depth < opaque)) return node;
    }
    return node;
}

FlwRearSurface flw_rearRead(ivec2 pixel, uint node) {
    return FlwRearSurface(flw_rearPosition(pixel, node), node, flw_rearNormal(pixel, node),
            flw_rearNext(pixel, flw_nodes[node].x), flw_rearCompress(flw_rearRaw(node)));
}

void flw_rearCache(ivec2 pixel, int index) {
    uint head = 0xffffffffu;
    if (all(lessThan(uvec2(pixel), uvec2(screenSize)))) {
        head = _FLW_REAR_HEADS[uint(pixel.y) * uint(screenSize.x) + uint(pixel.x)];
    }
    uint first = flw_rearNext(pixel, head);
    if (first == 0xffffffffu) {
        flw_rearTile[index].node = first;
        return;
    }
    FlwRearSurface surface = flw_rearRead(pixel, first);
    flw_rearTile[index] = surface;
    if (surface.next != 0xffffffffu)
        flw_rearTile[index + FLW_REAR_AREA] = flw_rearRead(pixel, surface.next);
}

FlwRearSurface flw_rearSurface(ivec2 pixel, int index, uint layer, uint node) {
    if (layer == 0u) return flw_rearTile[index];
    if (layer == 1u) return flw_rearTile[index + FLW_REAR_AREA];
    return flw_rearRead(pixel, node);
}

// Pick the closest coplanar surface at each tap, keeping the original far-to-near tie order.
void flw_rearFilter(ivec2 pixel, int index, FlwRearSurface surface) {
    vec4 sum = surface.radiance;
    float weights = 1.0;
    for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
        if (x == 0 && y == 0) continue;
        int tap = index + 2 * (y * FLW_REAR_STRIDE + x);
        float nearest = 0.03;
        vec4 radiance;
        uint other = flw_rearTile[tap].node;
        for (uint layer = 0u; other != 0xffffffffu; layer++) {
            FlwRearSurface candidate = flw_rearSurface(pixel + 2 * ivec2(x, y), tap, layer, other);
            float distance = abs(dot(surface.normal, candidate.position - surface.position));
            if (distance < nearest && dot(surface.normal, candidate.normal) > 0.9) {
                nearest = distance;
                radiance = candidate.radiance;
            }
            other = candidate.next;
        }
        if (nearest < 0.03) {
            float weight = exp(-float(x * x + y * y));
            sum += radiance * weight;
            weights += weight;
        }
    }
    vec4 filtered = flw_rearExpand(sum / weights);
    flw_nodes[surface.node + _FLW_REAR_SLOT].zw = uvec2(packHalf2x16(filtered.rg), packHalf2x16(filtered.ba));
}

void main() {
    if (!flw_oitActive || flw_overflow != 0u || flw_maxLayers == 0u) return;
    _FLW_REAR_ORIGIN
    ivec2 origin = flw_origin - 2;
    for (int index = int(gl_LocalInvocationIndex); index < FLW_REAR_AREA; index += 64) {
        flw_rearCache(origin + ivec2(index % FLW_REAR_STRIDE, index / FLW_REAR_STRIDE), index);
    }
    barrier();

    ivec2 pixel = flw_origin + ivec2(gl_LocalInvocationID.xy);
    int index = (int(gl_LocalInvocationID.y) + 2) * FLW_REAR_STRIDE + int(gl_LocalInvocationID.x) + 2;
    uint node = flw_rearTile[index].node;
    for (uint layer = 0u; node != 0xffffffffu; layer++) {
        if (layer < FLW_REAR_FILTER_LAYERS) {
            FlwRearSurface surface = flw_rearSurface(pixel, index, layer, node);
            flw_rearFilter(pixel, index, surface);
            node = surface.next;
        } else {
            flw_nodes[node + _FLW_REAR_SLOT].zw = flw_nodes[node + _FLW_REAR_SLOT].xy;
            node = flw_rearNext(pixel, flw_nodes[node].x);
        }
    }
}
