#include "flywheel:internal/terrain_region_input.glsl"

#ifndef _FLW_GUEST_MESH_SCENE
#define _FLW_GUEST_MESH_SCENE

struct _FlwGuestVertex { uint words[_FLW_VERTEX_WORDS]; };
#ifdef _FLW_CACHE_RECOVERY
#define _FLW_HISTORY_TYPE uvec4
#else
#define _FLW_HISTORY_TYPE uint
#endif
struct _FlwGuestArena { restrict _FlwGuestVertex * geometry; restrict _FLW_HISTORY_TYPE * visibility; };
struct _FlwGuestRun { uvec4 draw; uvec4 dispatch; };
#ifdef _FLW_TERRAIN_OVERLAYS
struct _FlwGuestReceivers { restrict uint * ids; };
#endif

layout(std140, binding = 7) uniform _FlwGuestMeshScene {
    restrict readonly uvec4 * _flw_regionInput;
    restrict uint * _flw_commands;
    restrict uvec2 * _flw_drawCounts;
    restrict readonly _FlwGuestArena * _flw_geometryPointers;
    restrict _FlwGuestRun * _flw_runs;
    uint _flw_taskCull;
    uint _flw_taskPhase;
    ivec2 _flw_viewSize;
    restrict uint * _flw_compactedCommands;
#ifdef _FLW_TERRAIN_OVERLAYS
    restrict readonly _FlwGuestReceivers * _flw_receiverPointers;
#endif
};

#ifdef _FLW_TERRAIN_OVERLAYS
uint _flw_terrainReceiverAt(uint slot, uint vertex) {
    restrict uint * ids = _flw_receiverPointers[slot].ids;
    // Every lane loads in range: a false bound test does not stop the load.
    bool stored = vertex < ids[0];
    uint id = ids[stored ? vertex + 1u : 0u];
    return stored ? id : 0u;
}
#endif

uniform int _flw_commandBase;

#ifdef _FLW_TASK_CULL
#define _FLW_TASK_CULL_FIELDS restrict _FLW_HISTORY_TYPE * visibility; uint visibleQuads[_FLW_TASK_QUADS / _FLW_MESH_QUADS]; uint meshlets[_FLW_TASK_QUADS / _FLW_MESH_QUADS]; vec4 positions[_FLW_TASK_QUADS * 4];
#else
#define _FLW_TASK_CULL_FIELDS
#endif

#define _FLW_TASK_FIELDS \
    uint regionSlot; \
    uint baseVertex; \
    uint sourceBaseVertex; \
    uint quadCount; \
    uint firstQuad; \
    restrict _FlwGuestVertex * geometry; \
    _FLW_TASK_CULL_FIELDS

#endif
