package dev.engine_room.flywheel.backend.vk.shader;

import dev.engine_room.flywheel.backend.compile.NativeShaderPreprocessor;

import dev.engine_room.flywheel.backend.compile.TerrainOverlayPipelines;
import dev.engine_room.flywheel.backend.compile.component.ComputeSources;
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
    /**
     * The frame uniforms. The engine's own compute has the options, player and level blocks at the next three, a user's
     * compute program its arguments at {@link #COMPUTE_ARGS_UBO}.
     */
    public static final int FRAME_UBO = 16;
    public static final int COMPUTE_ARGS_UBO = 17;
    /**
     * The first of a sorted block's textures, in {@code sorted.glsl}'s order.
     */
    public static final int SORTED_TEXTURE = 44;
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
            Map.entry("_FlwFrameUniforms", FRAME_UBO),
            Map.entry(ComputeSources.ARGS_BLOCK_NAME, COMPUTE_ARGS_UBO),
            Map.entry("_FlwLineFrameUniforms", 41),
            Map.entry("_FlwOptionsUniforms", FRAME_UBO + 1),
            Map.entry("_FlwPlayerUniforms", FRAME_UBO + 2),
            Map.entry("_FlwLevelUniforms", FRAME_UBO + 3),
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
            Map.entry("_flw_instanceBounds", 43),
            Map.entry("_flw_sortedColor", SORTED_TEXTURE),
            Map.entry("_flw_sortedNearest", SORTED_TEXTURE + 1),
            Map.entry("_flw_sortedSamples0", SORTED_TEXTURE + 2),
            Map.entry("_flw_sortedSamples1", SORTED_TEXTURE + 3),
            Map.entry("_flw_sortedLayers", SORTED_TEXTURE + 4),
            Map.entry("_flw_sortedRange", SORTED_TEXTURE + 5),
            Map.entry("_flw_sortedAdditive0", SORTED_TEXTURE + 6),
            Map.entry("_flw_sortedAdditive1", SORTED_TEXTURE + 7),
            Map.entry("_flw_sortedTiles", SORTED_TEXTURE + 8));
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
    private static final Map<String, String> BUILT_INS = Map.of(
            "gl_InstanceID", "(gl_InstanceIndex - gl_BaseInstance)",
            "gl_BaseInstanceARB", "gl_BaseInstance",
            "gl_DrawIDARB", "gl_DrawID",
            "gl_VertexID", "gl_VertexIndex");
    private static final Pattern BUILT_IN = Pattern.compile("\\b(?:" + String.join("|", BUILT_INS.keySet()) + ")\\b");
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
        #if MC < 26.3
        var input = new Rewrite(glsl);
        input.directives();
        glsl = input.source.toString();
        #endif
        var out = new Rewrite(NativeShaderPreprocessor.preprocessKind(glsl, "flywheel:vulkan/" + stage.name().toLowerCase(),
                switch (stage) {
                    case VERTEX -> Shaderc.shaderc_vertex_shader;
                    case FRAGMENT -> Shaderc.shaderc_fragment_shader;
                    case COMPUTE -> Shaderc.shaderc_compute_shader;
                }, Map.of()));
        out.directives();

        // Match only the original tokens. None of the replacement expressions need another rewrite.
        out.replaceAll(BUILT_IN, match -> BUILT_INS.get(match.group()));

        if (far) {
            out.replaceAll(FAR_SSBO, match -> {
                int binding = out.binding(match);
                return binding < FAR_SSBO_LOW ? null
                        : "layout(std430, binding = " + (binding + FAR_SSBO_OFFSET) + ")";
            });
            out.replaceAll(FAR_IMAGE, match -> {
                String format = match.group(2);
                if (format.equals("rg16") && !VkCaps.STORAGE_IMAGE_EXTENDED_FORMATS_NEGOTIATED) format = "rg32f";
                return "layout(set = 0, binding = " + (out.binding(match) + FAR_IMAGE_BASE) + ", "
                        + format + ")";
            });
        }

        out.replaceAll(SSBO_LAYOUT, _ -> "layout(set = 0, std430,");

        out.replaceAll(UBO_BLOCK, match -> {
            var name = match.group(1);
            Integer b = far && name.equals("_FlwFar") ? Integer.valueOf(FAR_UBO) : UBO_BINDINGS.get(name);
            if (b == null) b = TerrainOverlayPipelines.fixedBinding(name);
            if (b == null) b = nativeBindings.get(name);
            return b == null ? null : "layout(std140, set = 0, binding = " + b + ") uniform " + name + " {";
        });

        out.replaceAll(SAMPLER_DECL, match -> {
            var type = match.group(1);
            var name = match.group(2);
            Integer unit = far ? FAR_SAMPLER_UNITS.get(name) : null;
            Integer b = unit != null ? Integer.valueOf(unit + FAR_SAMPLER_BASE) : SAMPLER_BINDINGS.get(name);
            if (b == null) b = TerrainOverlayPipelines.fixedBinding(name);
            if (b == null) b = nativeBindings.get(name);
            return b == null ? null : "layout(set = 0, binding = " + b + ") uniform " + type + " " + name + ";";
        });

        out.replaceAll(IMAGE_LAYOUT, match -> "layout(set = 0, binding = " + match.group(1) + ", r32f");

        if (stage == Stage.COMPUTE) out.foldPushConstants();
        out.decorateInterface(stage);
        return out.source.toString();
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
     * Bytes of the push-constant block {@link Rewrite#foldPushConstants} gathered from a compute stage.
     */
    public static int pushConstantBytes(String vulkanGlsl) {
        Matcher m = PUSH_MEMBER.matcher(vulkanGlsl);
        if (!m.find()) return 0;
        int bytes = 0;
        for (int i = m.start(1); i < m.end(1); i++) {
            if (vulkanGlsl.charAt(i) == ';') bytes += Integer.BYTES;
        }
        return bytes;
    }

    private static void declare(Map<Integer, Integer> bindings, String glsl, Pattern pattern, int type) {
        Matcher m = pattern.matcher(glsl);
        while (m.find()) {
            Integer previous = bindings.put(Integer.parseInt(glsl, m.start(1), m.end(1), 10), type);
            if (previous != null && previous != type) {
                throw new IllegalStateException("Binding " + m.group(1) + " declared with two descriptor types");
            }
        }
    }

    /**
     * One stage's ordered passes. A matcher always reads the previous pass while edits go into a second
     * buffer. Unchanged passes copy nothing, and only the final result becomes a String.
     */
    private static final class Rewrite {
        private CharSequence source;
        private StringBuilder target;
        private int copied;

        Rewrite(String source) {
            this.source = source;
        }

        // All patterns consume at least one character. A zero cursor means this pass has made no edits.
        private StringBuilder replace(int start, int end) {
            if (target == null) target = new StringBuilder(source.length() + 512);
            target.append(source, copied, start);
            copied = end;
            return target;
        }

        private void finishPass() {
            if (copied == 0) return;
            target.append(source, copied, source.length());
            var previous = source;
            source = target;
            target = previous instanceof StringBuilder buffer ? buffer : null;
            if (target != null) target.setLength(0);
            copied = 0;
        }

        private int binding(Matcher match) {
            return Integer.parseInt(source, match.start(1), match.end(1), 10);
        }

        private void replaceAll(Pattern pattern, Decorator decorator) {
            Matcher match = pattern.matcher(source);
            while (match.find()) {
                String replacement = decorator.decorate(match);
                if (replacement != null) replace(match.start(), match.end()).append(replacement);
            }
            finishPass();
        }

        private void directives() {
            Matcher version = VERSION_LINE.matcher(source);
            if (version.find() && !version.group().equals("#version 460")) {
                replace(version.start(), version.end()).append("#version 460");
                finishPass();
            }
            replaceAll(EXTENSION_LINE, _ -> "");
        }

        // Member order must match the host's vkCmdPushConstants offsets.
        private void foldPushConstants() {
            Matcher uniform = BARE_UNIFORM.matcher(source);
            if (!uniform.find()) return;
            var block = new StringBuilder("layout(push_constant) uniform _FlwDownsamplePush {\n");
            do {
                block.append("    ").append(source, uniform.start(1), uniform.end(1)).append(' ')
                     .append(source, uniform.start(2), uniform.end(2)).append(";\n");
                replace(uniform.start(), uniform.end());
            } while (uniform.find());
            block.append("};\n");
            var stripped = target;
            finishPass();
            Matcher version = VERSION_DIRECTIVE.matcher(stripped);
            stripped.insert(version.find() ? version.end() : 0, block);
        }

        private void decorateInterface(Stage stage) {
            Matcher match = INTERFACE_VAR.matcher(source);
            while (match.find()) {
                String name = match.group(5);
                boolean vertexInput = stage == Stage.VERTEX && source.charAt(match.start(3)) == 'i';
                Integer location = (vertexInput ? VERTEX_INPUT_LOCATIONS : VARYING_LOCATIONS).get(name);
                if (location == null) continue;

                // Preserve the indent and optional flat qualifier, normalizing separators after in/out.
                replace(match.end(1), match.end()).append("layout(location = ").append(location.intValue()).append(") ")
                        .append(source, match.end(1), match.end(3)).append(' ')
                        .append(source, match.start(4), match.end(4)).append(' ').append(name).append(';');
            }
            finishPass();
        }
    }

    public enum Stage {
        VERTEX, FRAGMENT, COMPUTE
    }

    private interface Decorator {
        String decorate(Matcher declaration);
    }
}
