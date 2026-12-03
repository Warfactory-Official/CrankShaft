#moj_import <minecraft:fog.glsl>

#ifdef _FLW_MESH_PER_PRIMITIVE
// Two attribute slots (mesh output memory bounds mesh-stage occupancy): tint + spherical fog, atlas uv + cylindrical fog.
layout(location = 0) in vec4 _flw_meshTintFog;
layout(location = 1) in vec3 _flw_meshUvFog;
layout(location = 13) perprimitiveEXT in float flw_chunkVisibility;
#else
in float sphericalVertexDistance;
in float cylindricalVertexDistance;
in vec4 vertexColor;
in float flw_chunkVisibility; // per-section chunk-load fade (vanilla ChunkVisibility), from the resident vis buffer
in vec2 texCoord0;
#endif

uniform sampler2D Sampler0; // block atlas

out vec4 fragColor;

void main() {
#ifdef _FLW_MESH_PER_PRIMITIVE
    // Locals, not #defines: fog.glsl's apply_fog PARAMETERS reuse these names, so a macro would mangle them.
    vec4 vertexColor = vec4(_flw_meshTintFog.rgb, 1.0);
    vec2 texCoord0 = _flw_meshUvFog.xy;
    float sphericalVertexDistance = _flw_meshTintFog.w;
    float cylindricalVertexDistance = _flw_meshUvFog.z;
#endif
    vec4 color = flw_sampleAtlas(Sampler0, texCoord0) * vertexColor;
    if (color.a < 0.5) {
        discard;
    }
    color = mix(FogColor * vec4(1.0, 1.0, 1.0, color.a), color, flw_chunkVisibility);
    color = apply_fog(color, sphericalVertexDistance, cylindricalVertexDistance,
            FogEnvironmentalStart, FogEnvironmentalEnd,
            FogRenderDistanceStart, FogRenderDistanceEnd, FogColor);

    fragColor = color;
}
