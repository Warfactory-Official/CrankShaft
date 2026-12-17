#undef main

layout(std140) uniform TerrainOverlayFrame {
    mat4 TerrainClipToRelative;
};

#if defined(_FLW_TERRAIN_EXPLICIT_VARYINGS) || defined(_FLW_VK)
layout(location = 6) out vec3 _flw_terrainPosition;
layout(location = 7) flat out uint _flw_terrainReceiver;
#else
out vec3 _flw_terrainPosition;
flat out uint _flw_terrainReceiver;
#endif
#if defined(_FLW_VK_BDA) || defined(_FLW_TRANSLUCENT_INSTANCED)
layout(buffer_reference, std430, buffer_reference_align = 4) restrict readonly buffer _FlwReceiverRef {
    // Word 0 counts the ids after it.
    uint words[];
};
#else
uniform usamplerBuffer TerrainReceiverIds;
#endif

void main() {
    _flw_terrainVertexBase();
    #ifdef _FLW_TERRAIN_BASE_POSITION
    _flw_terrainPosition = _flw_terrainBasePosition;
    #else
    vec4 position = TerrainClipToRelative * gl_Position;
    _flw_terrainPosition = position.xyz / position.w;
    #endif
    _flw_terrainReceiver = 0u;
    #if defined(_FLW_VK_BDA) || defined(_FLW_TRANSLUCENT_INSTANCED)
    #ifdef _FLW_TRANSLUCENT_INSTANCED
    uint drawBase = uint(gl_InstanceIndex) * 8u;
    uvec2 address = uvec2(_flw_translucentDraw[drawBase + 6u], _flw_translucentDraw[drawBase + 7u]);
    #else
    uvec2 address = _flw_drawData[gl_InstanceIndex]._ddPad;
    #endif
    _FlwReceiverRef receivers = _FlwReceiverRef(address);
    // Every lane loads in range: a false bound test does not stop the load.
    bool stored = uint(gl_VertexIndex) < receivers.words[0];
    uint receiver = receivers.words[stored ? uint(gl_VertexIndex) + 1u : 0u];
    _flw_terrainReceiver = stored ? receiver : 0u;
    #elif defined(_FLW_TERRAIN_FACE_RECEIVERS)
    // Vertex-pulled sections: one receiver per face, stored at the face's first texel.
    int receiverIndex = BufferStartOffsets.x + (gl_VertexIndex >> 2) * PER_FACE_INCREMENT + 1;
    if (receiverIndex < textureSize(TerrainReceiverIds)) _flw_terrainReceiver = texelFetch(TerrainReceiverIds, receiverIndex).r;
    #else
    if (gl_VertexID + 1 < textureSize(TerrainReceiverIds)) _flw_terrainReceiver = texelFetch(TerrainReceiverIds, gl_VertexID + 1).r;
    #endif
}
