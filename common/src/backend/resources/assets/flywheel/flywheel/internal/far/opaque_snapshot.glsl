layout(local_size_x=8,local_size_y=8) in;
layout(binding=16) uniform sampler2D _flw_farRawSource;
layout(binding=0,r32f) writeonly uniform image2D _flw_farRawSnapshot;
void main() {
    ivec2 at=ivec2(gl_GlobalInvocationID.xy);
    if(any(greaterThanEqual(at,imageSize(_flw_farRawSnapshot)))) return;
    imageStore(_flw_farRawSnapshot,at,vec4(texelFetch(_flw_farRawSource,at,0).r));
}
