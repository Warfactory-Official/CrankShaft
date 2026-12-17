// Terrain and vanilla depth in far reversed-Z, MIN-reduced 2x2 into the pyramid's level 0.
layout(local_size_x=8, local_size_y=8) in;
layout(binding=11) uniform sampler2D terrainDepth;
layout(binding=12) uniform sampler2D vanillaDepth;
layout(binding=0, r32f) writeonly uniform image2D farDepth;
uniform mat4 terrainToFar;
uniform mat4 vanillaToFar;
uniform vec2 vanillaScale;
uniform vec2 sourceSize;
uniform bool terrainZeroToOne;
uniform bool vanillaZeroToOne;
uniform bool hasVanilla;
uniform float terrainClear;
uniform float vanillaClear;
float convertedDepth(ivec2 at) {
    if (any(greaterThanEqual(at, ivec2(sourceSize)))) return 0.0;
    vec2 uv = (vec2(at) + 0.5) / sourceSize;
    vec2 vanillaUv = uv * vanillaScale;
    float nearDepth = hasVanilla ? textureLod(vanillaDepth, vanillaUv, 0.0).r : vanillaClear;
    float lodDepth = texelFetch(terrainDepth, at, 0).r;
    float result = 0.0;
    if (nearDepth != vanillaClear) {
        vec4 clip = vanillaToFar * vec4(uv * 2.0 - 1.0,
                vanillaZeroToOne ? nearDepth : nearDepth * 2.0 - 1.0, 1.0);
        result = clip.z / clip.w;
    } else if (lodDepth != terrainClear) {
        vec4 clip = terrainToFar * vec4(uv * 2.0 - 1.0,
                terrainZeroToOne ? lodDepth : lodDepth * 2.0 - 1.0, 1.0);
        result = clip.z / clip.w;
    }
    return clamp(result, 0.0, 1.0);
}
void main() {
    ivec2 at = ivec2(gl_GlobalInvocationID.xy);
    if (any(greaterThanEqual(at, imageSize(farDepth)))) return;
    ivec2 base = at * 2;
    float depth00 = convertedDepth(base);
    float depth01 = convertedDepth(base + ivec2(0, 1));
    float depth10 = convertedDepth(base + ivec2(1, 0));
    float depth11 = convertedDepth(base + ivec2(1, 1));
    imageStore(farDepth, at, vec4(min(min(depth00, depth01), min(depth10, depth11))));
}
