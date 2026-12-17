#version 330
#extension GL_ARB_separate_shader_objects : require

layout(std140) uniform FarComposite {
    mat4 FarInverseProjection;
    mat4 ViewToHostClip;
    int HostZeroToOne;
};

uniform sampler2D FarColorSampler;
uniform sampler2D FarDepthSampler;

layout(location = 0) in vec2 texCoord;

layout(location = 0) out vec4 fragColor;

void main() {
    float depth = texture(FarDepthSampler, texCoord).r;
    // Reversed-Z, cleared to 0.
    if (depth == 0.0) {
        discard;
    }
    vec4 view = FarInverseProjection * vec4(texCoord * 2.0 - 1.0, depth, 1.0);
    vec4 clip = ViewToHostClip * vec4(view.xyz / view.w, 1.0);
    float ndc = clip.z / clip.w;
    gl_FragDepth = clamp(HostZeroToOne != 0 ? ndc : ndc * 0.5 + 0.5, 0.0, 1.0);
    fragColor = vec4(texture(FarColorSampler, texCoord).rgb, 1.0);
}
