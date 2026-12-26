package dev.engine_room.flywheel.iris.compile;

import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import io.github.douira.glsl_transformer.ast.node.TranslationUnit;
import io.github.douira.glsl_transformer.ast.node.Identifier;
import io.github.douira.glsl_transformer.ast.node.declaration.DeclarationMember;
import io.github.douira.glsl_transformer.ast.node.declaration.TypeAndInitDeclaration;
import io.github.douira.glsl_transformer.ast.node.expression.ReferenceExpression;
import io.github.douira.glsl_transformer.ast.node.expression.unary.FunctionCallExpression;
import io.github.douira.glsl_transformer.ast.node.external_declaration.DeclarationExternalDeclaration;
import io.github.douira.glsl_transformer.ast.node.external_declaration.ExternalDeclaration;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.StorageQualifier;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.TypeQualifier;
import io.github.douira.glsl_transformer.ast.node.type.specifier.FunctionPrototype;
import io.github.douira.glsl_transformer.ast.print.ASTPrinter;
import io.github.douira.glsl_transformer.ast.query.Root;
import io.github.douira.glsl_transformer.ast.transform.ASTInjectionPoint;
import io.github.douira.glsl_transformer.ast.transform.ASTParser;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Iris 1.12's table variant of a guest program ({@link ProgramKey#withBindless}): pack albedo samplers read the
 * texture table at the draw command's slot (Vulkan: flywheel's descriptor table, declared after Iris's patch by
 * {@code GuestBindless.declareTable}; GL: the handle table), and Iris's albedo-derived uniforms become flat
 * varyings fed from {@link GuestTextureInfo}. Fragment slot: Vulkan descriptor index, GL handle ({@code sampler2D}
 * varyings fail Iris's layout transform).
 */
final class GuestAlbedoTable {
    private static final Set<String> ALBEDO = Set.of("tex", "texture", "gtexture", "u_MainSampler", "Sampler0");
    private static final Map<String, String> ALBEDO_UNIFORMS = Map.of(
            "atlasSize", "_flw_guestTextureInfo[_flw_guestVertexTexIndex * 2u].xy",
            "gtextureSize", "_flw_guestTextureInfo[_flw_guestVertexTexIndex * 2u].zw",
            "gtextureId", "_flw_guestTextureInfo[_flw_guestVertexTexIndex * 2u + 1u].x");
    private static final String HANDLES = "layout(std430) restrict readonly buffer _FlwTextureHandles "
            + "{ uvec2 _flw_textureHandles[]; };";
    private static final String INFO = "layout(std430) restrict readonly buffer _FlwGuestTextureInfo "
            + "{ ivec4 _flw_guestTextureInfo[]; };";
    private static final String VERTEX_SLOT = "_flw_guestVertexTexIndex";

    private GuestAlbedoTable() {
    }

    /**
     * {@code null}: Iris's albedo binding stays (an albedo name not a plain global {@code sampler2D}; Vulkan: albedo
     * passed to a pack function, whose sampler parameters Iris lowers to heap indices).
     */
    static @Nullable Conversion convert(String vertex, @Nullable String geometry, String fragment) {
        boolean vulkan = VkContext.isVulkanHost();
        var target = geometry == null ? Target.FRAGMENT : Target.AFTER_GEOMETRY;
        var convertedFragment = stage(fragment, target, null, vulkan);
        if (convertedFragment == null) return null;
        var downstream = convertedFragment;
        if (geometry != null) {
            downstream = stage(geometry, Target.GEOMETRY, convertedFragment, vulkan);
            if (downstream == null) return null;
            geometry = downstream.source();
        }
        var convertedVertex = stage(vertex, Target.VERTEX, downstream, vulkan);
        if (convertedVertex == null) return null;
        return new Conversion(convertedVertex.source(), geometry, convertedFragment.source(),
                convertedVertex.assignments());
    }

    private enum Target {
        VERTEX, GEOMETRY, FRAGMENT, AFTER_GEOMETRY
    }

    private static @Nullable Stage stage(String source, Target target, @Nullable Stage next, boolean vulkan) {
        boolean vertex = target == Target.VERTEX;
        boolean geometry = target == Target.GEOMETRY;
        String index = vulkan ? "_flw_guestTexIndex" : "_flw_guestAlbedoHandle";
        String slotType = vulkan ? "uint" : "uvec2";
        String slot = slotType + " " + index;
        String input = geometry ? index + "[0]" : index;
        String table = vulkan ? "_flw_textures[nonuniformEXT(" + (vertex ? VERTEX_SLOT : input) + ")]"
                : vertex ? "sampler2D(_flw_textureHandles[" + VERTEX_SLOT + "])" : "sampler2D(" + input + ")";
        Map<String, String> fragmentVaryings = next == null ? Map.of() : next.varyings();
        Map<String, String> varyings = new LinkedHashMap<>();
        Map<String, String> assignments = new LinkedHashMap<>();
        var parser = GuestShaders.versionedTransformer();
        var tree = parser.parseSeparateTranslationUnit(source);
        var root = tree.getRoot();
        List<DeclarationMember> albedo = new ArrayList<>();
        for (ExternalDeclaration external : List.copyOf(tree.getChildren())) {
            if (!(external instanceof DeclarationExternalDeclaration declaration)
                    || !(declaration.getDeclaration() instanceof TypeAndInitDeclaration typed)
                    || !uniform(typed.getType().getTypeQualifier())) {
                continue;
            }
            String type = ASTPrinter.printSimple(typed.getType().getTypeSpecifier()).strip();
            for (DeclarationMember member : List.copyOf(typed.getMembers())) {
                String name = member.getName().getName();
                boolean sampler = ALBEDO.contains(name);
                if (!sampler && !ALBEDO_UNIFORMS.containsKey(name)) continue;
                if (member.getArraySpecifier() != null || sampler && !type.equals("sampler2D")
                        || !type.equals(fragmentVaryings.getOrDefault(name, type))) {
                    return null;
                }
                if (sampler) {
                    albedo.add(member);
                    continue;
                }
                varyings.put(name, type);
                if (geometry) root.replaceReferenceExpressions(parser, name, name + "[0]");
                ExternalDeclaration varying = parser.parseExternalDeclaration(root,
                        (vertex ? "flat out " : "flat in ") + type + " " + name + (geometry ? "[];" : ";"));
                if (typed.getMembers().size() == 1) {
                    external.replaceByAndDelete(varying);
                } else {
                    member.detachAndDelete();
                    tree.injectNode(ASTInjectionPoint.BEFORE_DECLARATIONS, varying);
                }
            }
        }
        Set<String> functions = vulkan ? root.nodeIndex.getStream(FunctionPrototype.class)
                                                       .map(prototype -> prototype.getName().getName())
                                                       .collect(Collectors.toSet()) : Set.of();
        List<ReferenceExpression> references = new ArrayList<>();
        for (DeclarationMember member : albedo) {
            for (Identifier identifier : root.identifierIndex.getStream(member.getName().getName()).toList()) {
                if (identifier.getParent() instanceof ReferenceExpression reference) {
                    if (reference.getParent() instanceof FunctionCallExpression call
                            && call.getFunctionName() != null
                            && functions.contains(call.getFunctionName().getName())) {
                        return null;
                    }
                    references.add(reference);
                } else if (identifier.getParent() != member
                        && !(identifier.getParent() instanceof FunctionCallExpression)) {
                    return null;
                }
            }
        }
        for (DeclarationMember member : albedo) {
            var typed = (TypeAndInitDeclaration) member.getParent();
            if (typed.getMembers().size() == 1) typed.getParent().detachAndDelete();
            else member.detachAndDelete();
        }
        for (ReferenceExpression reference : references) {
            reference.replaceByAndDelete(parser.parseExpression(root, table));
        }
        boolean sampled = !references.isEmpty();
        List<String> declarations = new ArrayList<>();
        if (next != null) {
            for (var entry : fragmentVaryings.entrySet()) {
                if (varyings.containsKey(entry.getKey())) continue;
                if (root.identifierIndex.has(entry.getKey())) return null;
                String varying = entry.getValue() + " " + entry.getKey();
                declarations.add(geometry ? "flat in " + varying + "[];" : "flat out " + varying + ";");
                varyings.put(entry.getKey(), entry.getValue());
            }
        }
        if (vertex) {
            if (!vulkan && (sampled || next.sampled())) declarations.add(HANDLES);
            if (!varyings.isEmpty()) declarations.add(INFO);
            if (next.sampled()) declarations.add("flat out " + slot + ";");
            declarations.add("uint " + VERTEX_SLOT + ";");
            assignments.put(VERTEX_SLOT, "_flw_drawCommands[_flw_baseDraw + uint(gl_DrawIDARB)]"
                    + ".packedTexIndices & 0xFFFFu");
            if (next.sampled()) {
                assignments.put(index, vulkan ? VERTEX_SLOT : "_flw_textureHandles[" + VERTEX_SLOT + "]");
            }
            varyings.forEach((name, type) -> assignments.put(name, type + "(" + ALBEDO_UNIFORMS.get(name) + ")"));
        } else if (geometry) {
            if (sampled && vulkan && !VkCaps.GEOMETRY_SHADER_NEGOTIATED) return null;
            if (sampled || next.sampled()) declarations.add("flat in " + slot + "[];");
            var outputs = new LinkedHashMap<>(fragmentVaryings);
            if (next.sampled()) outputs.put(index, slotType);
            if (!outputs.isEmpty()) forward(tree, root, parser, outputs, declarations);
        } else if (sampled) {
            declarations.add("flat in " + slot + ";");
        }
        if (!vulkan && sampled) {
            GuestShaders.preamble(parser, tree,
                    compilation -> compilation.requireExtension("GL_ARB_bindless_texture"));
        }
        for (String declaration : declarations) {
            tree.injectNode(ASTInjectionPoint.BEFORE_DECLARATIONS,
                    parser.parseExternalDeclaration(root, declaration));
        }
        if (target == Target.AFTER_GEOMETRY) {
            // Geometry inputs and outputs need distinct names in the same shader.
            for (String name : varyings.keySet()) root.rename(name, forwarded(name));
            if (sampled) root.rename(index, forwarded(index));
        }
        boolean usesSlot = sampled || geometry && next.sampled();
        return new Stage(ASTPrinter.print(parser.getPrintType(), tree), usesSlot, varyings, assignments);
    }

    private static String forwarded(String name) {
        return "_flw_geometryOut" + name;
    }

    // Every vertex in a primitive belongs to one draw. EmitVertex invalidates its outputs, including
    // flat varyings, so copy from the first input again for each emitted vertex (voxel copies included).
    private static void forward(TranslationUnit tree, Root root, ASTParser parser,
                                Map<String, String> outputs, List<String> declarations) {
        root.rename("EmitVertex", "_flw_emitWithTexture");
        var body = new StringBuilder("void _flw_emitWithTexture() {\n");
        outputs.forEach((name, type) -> {
            declarations.add("flat out " + type + " " + forwarded(name) + ";");
            body.append(forwarded(name)).append(" = ").append(name).append("[0];\n");
        });
        tree.parseAndInjectNode(parser, ASTInjectionPoint.BEFORE_FUNCTIONS, "void _flw_emitWithTexture();");
        tree.parseAndInjectNode(parser, ASTInjectionPoint.END, body.append("EmitVertex();\n}").toString());
    }

    private static boolean uniform(@Nullable TypeQualifier qualifier) {
        return qualifier != null && qualifier.getParts().stream().anyMatch(part -> part instanceof StorageQualifier
                storage && storage.storageType == StorageQualifier.StorageType.UNIFORM);
    }

    /**
     * Converted pack stages; {@code assignments}: the guest vertex entry's, in order.
     */
    record Conversion(String vertex, @Nullable String geometry, String fragment, Map<String, String> assignments) {
    }

    private record Stage(String source, boolean sampled, Map<String, String> varyings,
                         Map<String, String> assignments) {
    }
}
