package dev.engine_room.flywheel.backend.vk.shader;

import dev.engine_room.flywheel.backend.compile.NativeShaderPreprocessor;

import dev.engine_room.flywheel.backend.compile.TerrainOverlayPipelines;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import org.lwjgl.util.shaderc.Shaderc;

import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * draw-parameter built-ins ({@code gl_InstanceIndex} already includes {@code firstInstance}, so the GL
 * {@code gl_BaseInstanceARB + gl_InstanceID} pattern must collapse, not rename -- built-ins can't be remapped
 * with {@code #define}, the {@code gl_} namespace is reserved), explicit {@code set}/{@code binding} on every
 * resource, and explicit interface locations.
 */
public final class VkShaderTransform {
    private static final Map<String, Integer> UBO_BINDINGS = Map.ofEntries(
            Map.entry("Projection", 16),
            Map.entry("DynamicTransforms", 17),
            Map.entry("Fog", 18),
            Map.entry("Lighting", 19),
            Map.entry("Globals", 20),
            Map.entry("_FlwInstanceDraw", 21),
            Map.entry("_FlwRenderOrigin", 22),
            Map.entry("_FlwEmbedDraw", 23),
            Map.entry("ChunkSection", 21),
            #if MC >= 26.3
            Map.entry("TerrainUniform", 42),
            #endif
            Map.entry("_FlwFrameUniforms", 16),
            Map.entry("_FlwLineFrameUniforms", 41),
            Map.entry("_FlwOptionsUniforms", 17),
            Map.entry("_FlwPlayerUniforms", 18),
            Map.entry("_FlwLevelUniforms", 19),
            Map.entry("_FlwMlabUniforms", 26));
    private static final Map<String, Integer> SAMPLER_BINDINGS = Map.ofEntries(
            Map.entry("Sampler0", 10),
            Map.entry("Sampler1", 11),
            Map.entry("Sampler2", 12),
            Map.entry("TerrainOverlayLightmap", 12),
            Map.entry("_flw_crumblingTex", 13),
            Map.entry("_flw_depthPyramid", 10),
            Map.entry("depth_tex", 10),
            Map.entry("_flw_depthRange", 14),
            Map.entry("_flw_blueNoise", 15),
            Map.entry("_flw_coefficients0", 24),
            Map.entry("_flw_coefficients1", 25),
            Map.entry("_flw_coefficients2", 26),
            Map.entry("_flw_coefficients3", 27),
            Map.entry("_flw_accumulate", 28),
            Map.entry("_flw_layerColor", 29),
            Map.entry("_flw_layerDepth", 30),
            Map.entry("_flw_opaqueDepth", 31),
            Map.entry("_flw_layerColor1", 32),
            Map.entry("_flw_layerDepth1", 33),
            Map.entry("_flw_layerColor2", 34),
            Map.entry("_flw_layerDepth2", 35),
            Map.entry("_flw_layerColor3", 36),
            Map.entry("_flw_layerDepth3", 37),
            Map.entry("_flw_emission", 38),
            Map.entry("_flw_mlabNearest", 39),
            Map.entry("_flw_instanceBounds", 43));
    private static final Map<String, Integer> VERTEX_INPUT_LOCATIONS = Map.of(
            "Position", 0, "Color", 1, "UV0", 2, "UV1", 3, "UV2", 4, "Normal", 5,
            "ChunkPosition", 6, "ChunkVisibility", 7);
    private static final Map<String, Integer> VARYING_LOCATIONS = Map.ofEntries(
            Map.entry("vertexColor", 0),
            Map.entry("texCoord0", 1),
            Map.entry("lightCoord", 2),
            Map.entry("overlayCoord", 3),
            Map.entry("sphericalVertexDistance", 4),
            Map.entry("cylindricalVertexDistance", 5),
            Map.entry("flw_vertexPos", 6),
            Map.entry("flw_vertexNormal", 7),
            Map.entry("_flw_packedMaterial", 8),
            Map.entry("flw_oitViewZ", 9),
            Map.entry("_flw_clipData", 10),
            Map.entry("_flw_ids", 11),
            Map.entry("_flw_crumblingTexCoord", 12),
            Map.entry("flw_chunkVisibility", 13),
            Map.entry("_flw_texIndex", 14),
            Map.entry("_flw_farPosition", 15),
            Map.entry("_flw_farMaterialKey", 16),
            Map.entry("_flw_farLayerQ", 17),
            Map.entry("_flw_farLayerIdentity", 18),
            Map.entry("_flw_farTileSlot", 0),
            Map.entry("_flw_farEye", 1),
            Map.entry("_flw_farToClip", 2),
            Map.entry("_flw_farShade", 6),
            Map.entry("_flw_farRotation", 7),
            Map.entry("_flw_farTexel", 10),
            Map.entry("_flw_farClipDistances", 19),
            Map.entry("_flw_farIrisPart", 20),
            Map.entry("_flw_farLayerPartSlot", 0),
            Map.entry("_flw_farLayerWorld", 1),
            Map.entry("_flw_staticUv", 0),
            Map.entry("_flw_staticColor", 1),
            Map.entry("_flw_staticNormal", 2),
            Map.entry("_flw_staticLight", 3),
            Map.entry("_flw_staticOverlay", 4),
            Map.entry("_flw_staticMaterial", 5),
            Map.entry("_flw_farTextureSlot", 6),
            Map.entry("_flw_staticWorld", 7),
            Map.entry("_flw_staticClipPosition", 8),
            Map.entry("_flw_staticClipExtent", 9),
            Map.entry("_flw_staticSectionClip", 10),
            Map.entry("_flw_terrainPosition", 6),
            Map.entry("_flw_terrainReceiver", 7),
            Map.entry("flw_vertexAlpha", 0),
            Map.entry("vertexPerFaceColorBack", 0),
            Map.entry("vertexPerFaceColorFront", 2),
            Map.entry("lightMapColor", 3),
            Map.entry("overlayColor", 6),
            Map.entry("fragColor", 0));
    // GL_KHR_shader_subgroup_* and GL_ARB_fragment_shader_interlock are excluded from the drop: glslang gates their built-ins behind the extension directive even under Vulkan targets (they are NOT core at 460).
    private static final Pattern EXTENSION_LINE = Pattern.compile(
            "(?m)^\\s*#extension\\s+GL_(?!KHR_shader_subgroup|ARB_fragment_shader_interlock)(ARB|NV|KHR)_\\w+\\s*:.*$");
    private static final Pattern VERSION_LINE = Pattern.compile("(?m)^\\s*#version\\s+\\d+(\\s+core)?\\s*$");
    private static final Pattern SSBO_LAYOUT = Pattern.compile("layout\\(\\s*std430\\s*,");
    private static final Pattern UBO_BLOCK = Pattern.compile(
            "(?:layout\\(\\s*std140\\s*(?:,\\s*binding\\s*=\\s*\\w+\\s*)?\\)\\s+)?uniform\\s+(\\w+)\\s*\\{");
    private static final Pattern SAMPLER_DECL = Pattern.compile(
            "(?:layout\\([^)]*\\)\\s+)?uniform\\s+([iu]?sampler\\w+)\\s+(\\w+)\\s*;");
    // shaderc can serialize a component's first declaration after a preceding semicolon.
    private static final Pattern INTERFACE_VAR = Pattern.compile(
            "(?m)(?:^|(?<=;))(\\s*)(flat\\s+)?(in|out)\\s+(\\w+)\\s+(\\w+)\\s*;");
    private static final Pattern IMAGE_LAYOUT = Pattern.compile("layout\\(\\s*binding\\s*=\\s*(\\d+)\\s*,\\s*r32f");
    private static final Pattern BARE_UNIFORM = Pattern.compile(
            "(?m)^[ \\t]*uniform\\s+(uint|int|float)\\s+(\\w+)\\s*;[ \\t]*$");
    private static final Pattern VERSION_DIRECTIVE = Pattern.compile("(?m)^#version[^\\n]*\\n");
    private static final Pattern FAR_SSBO = Pattern.compile("layout\\(\\s*std430\\s*,\\s*binding\\s*=\\s*(\\d+)\\s*\\)");
    private static final Pattern FAR_IMAGE = Pattern.compile("layout\\(\\s*binding\\s*=\\s*(\\d+)\\s*,\\s*(\\w+)\\s*\\)");
    private static final Pattern DECLARED_BUFFER = Pattern.compile(
            "layout\\(set = 0, std430,\\s*binding\\s*=\\s*(\\d+)\\s*\\)[^;{]*?\\bbuffer\\b");
    private static final Pattern DECLARED_BLOCK = Pattern.compile(
            "layout\\(std140, set = 0, binding = (\\d+)\\) uniform \\w+ \\{");
    private static final Pattern DECLARED_SAMPLER = Pattern.compile(
            "layout\\((?:set = 0, )?binding\\s*=\\s*(\\d+)\\s*\\) uniform [iu]?sampler");
    private static final Pattern DECLARED_INPUT = Pattern.compile(
            "layout\\(input_attachment_index\\s*=\\s*\\d+,\\s*set\\s*=\\s*0,\\s*binding\\s*=\\s*(\\d+)\\)\\s*uniform\\s+"
                    + "subpassInput");
    private static final Pattern DECLARED_IMAGE = Pattern.compile(
            "layout\\(set = 0, binding = (\\d+), \\w+\\)[^;]*?\\b[iu]?image\\w*\\s+\\w+\\s*;");
    private static final Pattern PUSH_MEMBER = Pattern.compile(
            "layout\\(push_constant\\) uniform _FlwDownsamplePush \\{([^}]*)}");
    /**
     * Far resources whose GL numbers collide in Vulkan's single set-0 namespace: SSBOs from {@link #FAR_SSBO_LOW} up
     * move by {@link #FAR_SSBO_OFFSET}; image units by {@link #FAR_IMAGE_BASE}; far sampler units by
     * {@link #FAR_SAMPLER_BASE}.
     */
    public static final int FAR_SSBO_LOW = 10;
    public static final int FAR_SSBO_OFFSET = 80;
    public static final int FAR_IMAGE_BASE = 48;
    public static final int FAR_SAMPLER_BASE = 56;
    public static final int FAR_UBO = 44;
    private static final Map<String, Integer> FAR_SAMPLER_UNITS = Map.ofEntries(
            Map.entry("_flw_farOcclusionDepth", 10),
            Map.entry("_flw_farScratchDepth", 12),
            Map.entry("_flw_farAtlasColor", 13),
            Map.entry("_flw_farAtlasAux", 14),
            Map.entry("_flw_farAtlasNormal", 15),
            Map.entry("_flw_farAtlasMaterial", 16),
            Map.entry("_flw_layerAlbedo", 10),
            Map.entry("_flw_layerNormals", 11),
            Map.entry("_flw_layerLight", 12),
            Map.entry("_flw_layerDepthInterval", 13),
            Map.entry("_flw_layerMaterials", 14),
            Map.entry("_flw_layerSurface", 15),
            Map.entry("_flw_staticAlbedo", 10),
            Map.entry("_flw_staticOverlayTexture", 11),
            Map.entry("_flw_staticLightmap", 12),
            Map.entry("_flw_staticTerrainDepth", 13),
            Map.entry("_flw_staticHostCoverage", 14),
            Map.entry("_flw_farRawOpaque", 16),
            Map.entry("_flw_farRawSource", 16),
            Map.entry("_flw_farWaterColor", 30),
            Map.entry("_flw_farWaterDepth", 31));

    private VkShaderTransform() {
    }

    public static String toVulkan(String glsl, Stage stage) {
        return toVulkan(glsl, stage, false, Map.of());
    }

    /**
     * {@link #toVulkan} of a far shader (internal/far, far rows and impostors), its GL bindings moved apart. Without
     * {@code shaderStorageImageExtendedFormats}, {@code rg16} storage images become {@code rg32f}.
     */
    public static String toVulkanFar(String glsl, Stage stage) {
        return toVulkan(glsl, stage, true, Map.of());
    }

    /**
     * {@link #toVulkanFar} of a far producer around a native stage, whose own uniform blocks and samplers take
     * {@code nativeBindings} by name.
     */
    public static String toVulkanFar(String glsl, Stage stage, Map<String, Integer> nativeBindings) {
        return toVulkan(glsl, stage, true, nativeBindings);
    }

    private static String toVulkan(String glsl, Stage stage, boolean far, Map<String, Integer> nativeBindings) {
        #if MC >= 26.3
        String out = NativeShaderPreprocessor.preprocessKind(glsl, "flywheel:vulkan/" + stage.name().toLowerCase(),
                switch (stage) {
                    case VERTEX -> Shaderc.shaderc_vertex_shader;
                    case FRAGMENT -> Shaderc.shaderc_fragment_shader;
                    case COMPUTE -> Shaderc.shaderc_compute_shader;
                }, Map.of());
        #else
        String out = VERSION_LINE.matcher(glsl).replaceFirst("#version 460");
        out = EXTENSION_LINE.matcher(out).replaceAll("");
        out = NativeShaderPreprocessor.preprocessKind(out, "flywheel:vulkan/" + stage.name().toLowerCase(),
                switch (stage) {
                    case VERTEX -> Shaderc.shaderc_vertex_shader;
                    case FRAGMENT -> Shaderc.shaderc_fragment_shader;
                    case COMPUTE -> Shaderc.shaderc_compute_shader;
                }, Map.of());
        #endif

        out = VERSION_LINE.matcher(out).replaceFirst("#version 460");
        out = EXTENSION_LINE.matcher(out).replaceAll("");

        // Order matters: rewrite gl_InstanceID before the ARB renames so it captures the pre-rename token.
        out = replaceToken(out, "gl_InstanceID", "(gl_InstanceIndex - gl_BaseInstance)");
        out = replaceToken(out, "gl_BaseInstanceARB", "gl_BaseInstance");
        out = replaceToken(out, "gl_DrawIDARB", "gl_DrawID");
        out = replaceToken(out, "gl_VertexID", "gl_VertexIndex");

        if (far) {
            out = decorateBlocks(out, FAR_SSBO, match -> {
                int binding = Integer.parseInt(match.group(1));
                return binding < FAR_SSBO_LOW ? null
                        : "layout(std430, binding = " + (binding + FAR_SSBO_OFFSET) + ")";
            });
            out = decorateBlocks(out, FAR_IMAGE, match -> {
                String format = match.group(2);
                if (format.equals("rg16") && !VkCaps.STORAGE_IMAGE_EXTENDED_FORMATS_NEGOTIATED) format = "rg32f";
                return "layout(set = 0, binding = " + (Integer.parseInt(match.group(1)) + FAR_IMAGE_BASE) + ", "
                        + format + ")";
            });
        }

        out = SSBO_LAYOUT.matcher(out).replaceAll("layout(set = 0, std430,");

        out = decorateBlocks(out, UBO_BLOCK, match -> {
            var name = match.group(1);
            Integer b = far && name.equals("_FlwFar") ? Integer.valueOf(FAR_UBO) : UBO_BINDINGS.get(name);
            if (b == null) b = TerrainOverlayPipelines.fixedBinding(name);
            if (b == null) b = nativeBindings.get(name);
            return b == null ? null : "layout(std140, set = 0, binding = " + b + ") uniform " + name + " {";
        });

        out = decorateBlocks(out, SAMPLER_DECL, match -> {
            var type = match.group(1);
            var name = match.group(2);
            Integer unit = far ? FAR_SAMPLER_UNITS.get(name) : null;
            Integer b = unit != null ? Integer.valueOf(unit + FAR_SAMPLER_BASE) : SAMPLER_BINDINGS.get(name);
            if (b == null) b = TerrainOverlayPipelines.fixedBinding(name);
            if (b == null) b = nativeBindings.get(name);
            return b == null ? null : "layout(set = 0, binding = " + b + ") uniform " + type + " " + name + ";";
        });

        out = IMAGE_LAYOUT.matcher(out).replaceAll("layout(set = 0, binding = $1, r32f");

        if (stage == Stage.COMPUTE) {
            out = foldPushConstants(out);
        }

        out = decorateInterface(out, stage);

        return out;
    }

    /**
     * The set-0 descriptors a transformed stage declares, binding to {@code VkDescriptorLayout} type.
     */
    public static Map<Integer, Integer> declaredBindings(String vulkanGlsl) {
        var bindings = new TreeMap<Integer, Integer>();
        declare(bindings, vulkanGlsl, DECLARED_BUFFER, VkDescriptorLayout.TYPE_STORAGE_BUFFER);
        declare(bindings, vulkanGlsl, DECLARED_BLOCK, VkDescriptorLayout.TYPE_UNIFORM_BUFFER);
        declare(bindings, vulkanGlsl, DECLARED_SAMPLER, VkDescriptorLayout.TYPE_COMBINED_IMAGE_SAMPLER);
        declare(bindings, vulkanGlsl, DECLARED_IMAGE, VkDescriptorLayout.TYPE_STORAGE_IMAGE);
        declare(bindings, vulkanGlsl, DECLARED_INPUT, VkDescriptorLayout.TYPE_INPUT_ATTACHMENT);
        return bindings;
    }

    /**
     * Bytes of the push-constant block {@link #foldPushConstants} gathered from a compute stage.
     */
    public static int pushConstantBytes(String vulkanGlsl) {
        Matcher m = PUSH_MEMBER.matcher(vulkanGlsl);
        return m.find() ? (int) m.group(1).chars().filter(c -> c == ';').count() * Integer.BYTES : 0;
    }

    private static void declare(Map<Integer, Integer> bindings, String glsl, Pattern pattern, int type) {
        Matcher m = pattern.matcher(glsl);
        while (m.find()) {
            Integer previous = bindings.put(Integer.parseInt(m.group(1)), type);
            if (previous != null && previous != type) {
                throw new IllegalStateException("Binding " + m.group(1) + " declared with two descriptor types");
            }
        }
    }

    private static String replaceToken(String src, String token, String replacement) {
        return src.replaceAll("\\b" + Pattern.quote(token) + "\\b", Matcher.quoteReplacement(replacement));
    }

    // Collect bare scalar uniforms into one push_constant block placed after #version; member order = source order, matching the host's vkCmdPushConstants offsets.
    private static String foldPushConstants(String src) {
        Matcher m = BARE_UNIFORM.matcher(src);
        StringBuilder members = new StringBuilder();
        boolean any = false;
        while (m.find()) {
            members.append("    ").append(m.group(1)).append(' ').append(m.group(2)).append(";\n");
            any = true;
        }
        if (!any) {
            return src;
        }
        String stripped = BARE_UNIFORM.matcher(src).replaceAll("");
        String block = "layout(push_constant) uniform _FlwDownsamplePush {\n" + members + "};\n";
        Matcher v = VERSION_DIRECTIVE.matcher(stripped);
        if (v.find()) {
            return stripped.substring(0, v.end()) + block + stripped.substring(v.end());
        }
        return block + stripped;
    }

    private static String decorateBlocks(String src, Pattern pattern, Decorator decorator) {
        Matcher m = pattern.matcher(src);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String replacement = decorator.decorate(m);
            m.appendReplacement(sb,
                    replacement == null ? Matcher.quoteReplacement(m.group()) : Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String decorateInterface(String src, Stage stage) {
        Matcher m = INTERFACE_VAR.matcher(src);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String indent = m.group(1);
            String flat = m.group(2) == null ? "" : m.group(2);
            String dir = m.group(3);
            String type = m.group(4);
            String name = m.group(5);

            Integer location = locationFor(stage, dir, name);
            if (location == null) {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group()));
                continue;
            }
            String decorated = indent + "layout(location = " + location + ") " + flat + dir + " " + type + " " + name + ";";
            m.appendReplacement(sb, Matcher.quoteReplacement(decorated));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static Integer locationFor(Stage stage, String dir, String name) {
        if (stage == Stage.VERTEX && dir.equals("in")) {
            return VERTEX_INPUT_LOCATIONS.get(name);
        }
        return VARYING_LOCATIONS.get(name);
    }

    public enum Stage {
        VERTEX, FRAGMENT, COMPUTE
    }

    private interface Decorator {
        String decorate(Matcher declaration);
    }
}
