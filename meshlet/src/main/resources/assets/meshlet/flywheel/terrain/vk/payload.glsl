// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2023-2026 Cortex and Nvidium contributors
// Copyright (C) 2026 movblock

#ifndef MESHLET_VK_TASK_PAYLOAD_GLSL
#define MESHLET_VK_TASK_PAYLOAD_GLSL

#define TASK_SECTIONS 32u

// The mesh stage rebuilds the facing tables from the section record: a small payload keeps task workgroups in flight.
struct TerrainSectionTask {
    uint groupEnd; // inclusive running mesh-workgroup count over the task workgroup's sections
    uint sectionId;
    float chunkVisibility;
};

struct TerrainTaskPayload {
    uint64_t geoAddr;
    uint slot;
    TerrainSectionTask sections[TASK_SECTIONS];
};

taskPayloadSharedEXT TerrainTaskPayload payload;

#endif
