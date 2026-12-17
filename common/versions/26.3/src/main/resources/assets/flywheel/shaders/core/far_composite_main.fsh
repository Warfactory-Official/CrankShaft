#version 330
#extension GL_ARB_separate_shader_objects : require

layout(std140) uniform FarCompositeMain {
    mat4 FarInverseProjection;
    mat4 ViewToMainClip;
    // Camera relative.
    mat4 MainInverseViewProjection;
    float VanillaRadius;
};

uniform sampler2D FarColorSampler;
uniform sampler2D FarDepthSampler;
// The main depth as vanilla left it: zero-to-one reversed-Z, 0 where nothing drew.
uniform sampler2D MainDepthSampler;

layout(location = 0) in vec2 texCoord;

layout(location = 0) out vec4 fragColor;

// Far pixels where vanilla drew within its radius, re-projected into the main depth that tests them nearer. Elsewhere
// the host composited them; past the radius main depth may hold LoD depth.
void main() {
    float depth = texture(FarDepthSampler, texCoord).r;
    float vanilla = texture(MainDepthSampler, texCoord).r;
    vec4 surface = MainInverseViewProjection * vec4(texCoord * 2.0 - 1.0, vanilla, 1.0);
    if (depth == 0.0 || vanilla == 0.0 || length(surface.xz / surface.w) >= VanillaRadius) {
        discard;
    }
    vec4 view = FarInverseProjection * vec4(texCoord * 2.0 - 1.0, depth, 1.0);
    vec4 clip = ViewToMainClip * vec4(view.xyz / view.w, 1.0);
    gl_FragDepth = clamp(clip.z / clip.w, 0.0, 1.0);
    fragColor = vec4(texture(FarColorSampler, texCoord).rgb, 1.0);
}
