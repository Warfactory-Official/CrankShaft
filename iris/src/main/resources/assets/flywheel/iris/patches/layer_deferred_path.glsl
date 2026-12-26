vec2 _flw_farRefraction(uint flw_farNode, ivec2 texel, vec2 texcoord, float flw_farBack, out vec4 flw_farPlane);

const uint FLW_FAR_PATH = 8u;

float _flw_farOpaqueDepth(ivec2 pixel) {
    return _FLW_FAR_OPAQUE;
}

_FLW_FAR_COLOR _flw_farOpaqueColor(ivec2 pixel) {
    return _FLW_FAR_OPAQUE_COLOR;
}

// Each rear surface refracts the composed image behind it: the path follows the nearest surface behind each one at
// its refraction target, then shades back to front. Surfaces past the path budget composite unshifted. The pack's
// own (filtered) read stands for the opaque surface while the path stays at its start.
_FLW_FAR_COLOR flw_farPath(ivec2 pixel, float front, vec4 plane, bool planar, _FLW_FAR_COLOR background) {
    ivec2 start = pixel;
    // The layer already stores its exact depth. Keep only its address and pixel for the return trip.
    uvec2 path[FLW_FAR_PATH];
    uint width = uint(screenSize.x);
    float depth, back;
    uint node = flw_farNearest(pixel, front, plane, planar, _flw_farOpaqueDepth(pixel), depth, back);
    uint count = 0u;
    for (; count < FLW_FAR_PATH && node != 0xffffffffu; count++) {
        path[count] = uvec2(node, uint(pixel.y) * width + uint(pixel.x));
        vec4 nodePlane;
        vec2 refracted = _flw_farRefraction(node, pixel, (vec2(pixel) + 0.5) / screenSize, back, nodePlane);
        ivec2 target = clamp(ivec2(refracted * screenSize), ivec2(0), ivec2(screenSize) - 1);
        front = depth;
        plane = nodePlane;
        planar = true;
        node = flw_farNearest(target, front, plane, true, _flw_farOpaqueDepth(target), depth, back);
        // A rejected offset continues at the original pixel against the new surface plane.
        if (target != pixel && (_FLW_REVERSED_DEPTH ? front <= depth : front >= depth)) {
            node = flw_farNearest(pixel, front, plane, true, _flw_farOpaqueDepth(pixel), depth, back);
        } else {
            pixel = target;
        }
    }
    _FLW_FAR_COLOR color = pixel == start ? background : _flw_farOpaqueColor(pixel);
    // Only exhausting the path budget leaves a tail to composite. Its nearest depth is already known.
    if (node != 0xffffffffu) color = flw_farComposite(pixel, front, plane, planar, color);
    back = depth;
    for (uint i = count; i > 0u; i--) {
        uvec2 entry = path[i - 1u];
        ivec2 texel = ivec2(entry.y % width, entry.y / width);
        color = _flw_farLayer(entry.x, texel, (vec2(texel) + 0.5) / screenSize, color, back);
        back = uintBitsToFloat(flw_nodes[entry.x].y);
    }
    return color;
}
