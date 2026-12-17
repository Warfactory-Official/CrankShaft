#moj_import <minecraft:projection.glsl>
#moj_import <minecraft:dynamictransforms.glsl>
#moj_import <minecraft:fog.glsl>
#moj_import <minecraft:light.glsl>
#include "flywheel:internal/fog_coordinates.glsl"
#include "flywheel:internal/render_origin.glsl"

#define flw_view ModelViewMat

// Names + order match InternalVertex.VERTEX_FORMAT; UV1 is in the format for byte-layout alignment but unused.
#ifdef _FLW_FAR_RAW_OIT
layout(location=0) in vec3 Position;
layout(location=1) in vec4 Color;
layout(location=2) in vec2 UV0;
layout(location=4) in uvec2 UV2;
layout(location=5) in vec3 Normal;
#else
in vec3 Position;
in vec4 Color;
in vec2 UV0;
in uvec2 UV2; // light (RG16_UINT)
in vec3 Normal;
#endif

out vec4 flw_vertexPos;
out vec3 flw_vertexNormal;
vec4 flw_vertexColor;
vec2 flw_vertexTexCoord;
ivec2 flw_vertexOverlay;
vec2 flw_vertexLight;

out vec4 vertexColor;
out vec2 texCoord0;
out vec2 lightCoord;
flat out ivec2 overlayCoord;
#if defined(_FLW_CRUMBLING) || defined(_FLW_FAR_BAKE) || defined(_FLW_FAR_SURFACE) || defined(_FLW_FAR_IRIS_CAPTURE)
// Their fragment stages write no fogged colour.
float sphericalVertexDistance;
float cylindricalVertexDistance;
#else
out float sphericalVertexDistance;
out float cylindricalVertexDistance;
#endif

flat out uvec2 _flw_packedMaterial;

// GL: raw-bound at 11 per MultiDraw (trySetup hoist); instancing/crumbling use pass.setUniform. VK: set 0, bind 21.
#if __VERSION__ >= 420
layout(std140, binding = 11) uniform _FlwInstanceDraw {
#else
layout(std140) uniform _FlwInstanceDraw {
#endif
    uvec2 _flw_drawPackedMaterial;
    float flw_systemSeconds;
    float flw_glintSpeedOption;
    float flw_glintStrengthOption;
    uint _flw_drawItemTag;
    float flw_partialTick;
    float flw_renderTicks;
    float flw_renderSeconds;
    uint flw_gameMillis;
};

out vec2 _flw_clipData;

#if defined(_FLW_CRUMBLING) || defined(_FLW_FAR)
// No crumbling or far fragment stage reads the OIT view depth.
float flw_oitViewZ;
#else
out float flw_oitViewZ;
#endif

#ifdef FLW_EMBEDDED
mat4 _flw_modelMatrix;
mat3 _flw_normalMatrix;
#endif

// Crumbling: project onto the nearest axis face so cracks tile 1:1 with the block grid.
#ifdef _FLW_CRUMBLING
out vec2 _flw_crumblingTexCoord;

const int _FLW_FACE_DOWN = 0;
const int _FLW_FACE_UP = 1;
const int _FLW_FACE_NORTH = 2;
const int _FLW_FACE_SOUTH = 3;
const int _FLW_FACE_WEST = 4;
const int _FLW_FACE_EAST = 5;

// based on net.minecraftforge.client.ForgeHooksClient.getNearestStable (dot(normal, axis) == normal.axis)
int _flw_getNearestFacing(vec3 normal) {
    float maxAlignment = -2.0;
    int face = _FLW_FACE_NORTH;
    if (-normal.y > maxAlignment) { maxAlignment = -normal.y; face = _FLW_FACE_DOWN; }
    if (normal.y > maxAlignment)  { maxAlignment = normal.y;  face = _FLW_FACE_UP; }
    if (-normal.z > maxAlignment) { maxAlignment = -normal.z; face = _FLW_FACE_NORTH; }
    if (normal.z > maxAlignment)  { maxAlignment = normal.z;  face = _FLW_FACE_SOUTH; }
    if (-normal.x > maxAlignment) { maxAlignment = -normal.x; face = _FLW_FACE_WEST; }
    if (normal.x > maxAlignment)  { maxAlignment = normal.x;  face = _FLW_FACE_EAST; }
    return face;
}

vec2 _flw_getCrumblingTexCoord() {
    switch (_flw_getNearestFacing(flw_vertexNormal)) {
        case _FLW_FACE_DOWN:  return vec2(flw_vertexPos.x, -flw_vertexPos.z);
        case _FLW_FACE_UP:    return vec2(flw_vertexPos.x, flw_vertexPos.z);
        case _FLW_FACE_NORTH: return vec2(-flw_vertexPos.x, -flw_vertexPos.y);
        case _FLW_FACE_SOUTH: return vec2(flw_vertexPos.x, -flw_vertexPos.y);
        case _FLW_FACE_WEST:  return vec2(-flw_vertexPos.z, -flw_vertexPos.y);
        case _FLW_FACE_EAST:  return vec2(flw_vertexPos.z, -flw_vertexPos.y);
    }
    return vec2(-flw_vertexPos.x, -flw_vertexPos.y);
}
#endif
