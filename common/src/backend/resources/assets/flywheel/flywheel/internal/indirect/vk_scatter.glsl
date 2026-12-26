layout(local_size_x = 32) in;

struct CopyRange {
    uint source;
    uint destination;
    uint count;
};

layout(std430, binding = 0) restrict readonly buffer Copies {
    CopyRange copies[];
};

layout(std430, binding = 1) restrict readonly buffer Src {
    uint src[];
};

layout(std430, binding = 2) restrict writeonly buffer Dst {
    uint dst[];
};

uniform uint _flw_firstCopy;

void main() {
    CopyRange copy = copies[_flw_firstCopy + gl_WorkGroupID.x];
    for (uint i = gl_LocalInvocationID.x; i < copy.count; i += 32u) {
        dst[copy.destination + i] = src[copy.source + i];
    }
}
