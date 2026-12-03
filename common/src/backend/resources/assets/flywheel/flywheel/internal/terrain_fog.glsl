// Render-distance fog distance of terrain drawn in Sodium's place; Sodium's spherical render fog option rounds it
// like the environmental distance. `position` is camera-relative.
float flw_terrainRenderFogDistance(vec3 position) {
#ifdef _FLW_TERRAIN_SPHERICAL_FOG
    return length(position);
#else
    return max(length(position.xz), abs(position.y));
#endif
}
