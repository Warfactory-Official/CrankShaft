#include "flywheel:internal/indirect/draw_command.glsl"

// One list of instances sorted by view depth, from far to near, and the screen tiles its instances may touch.
struct SortedList {
    MeshDrawCommand command;
    // Inclusive.
    uint minX;
    uint minY;
    uint maxX;
    uint maxY;
    // Where the index buffer holds each slot's tiles: x and y, each the first in the low half and the last in the high.
    uint rects;
};

const uint _FLW_SORTED_TILE_SHIFT = 4u;
// In place of an instance that shows nowhere.
const uint _FLW_SORTED_DROPPED = 0xFFFFFFFFu;
