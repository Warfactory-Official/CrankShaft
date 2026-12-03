package dev.engine_room.flywheel.iris.compile;

import dev.engine_room.flywheel.backend.vk.VkContext;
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
import io.github.douira.glsl_transformer.ast.transform.ASTInjectionPoint;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Experimental Iris's table variant of a guest program ({@link ProgramKey#withBindless}): pack albedo samplers read the
 * texture table at the draw command's slot (Vulkan: flywheel's descriptor table, declared after Iris's patch by
 * {@code ExperimentalBindless.declareTable}; GL: the handle table), and Iris's albedo-derived uniforms become flat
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
    static @Nullable Conversion convert(String vertex, String fragment) {
        boolean vulkan = VkContext.isVulkanHost();
        Stage convertedFragment = stage(fragment, null, vulkan);
        if (convertedFragment == null) return null;
        Stage convertedVertex = stage(vertex, convertedFragment, vulkan);
        if (convertedVertex == null) return null;
        return new Conversion(convertedVertex.source(), convertedFragment.source(), convertedVertex.assignments());
    }

    /**
     * {@code fragment}: converted fragment stage, which the vertex stage feeds; {@code null} converts the fragment.
     */
    private static @Nullable Stage stage(String source, @Nullable Stage fragment, boolean vulkan) {
        boolean vertex = fragment != null;
        String table = vulkan ? "_flw_textures[nonuniformEXT(" + (vertex ? VERTEX_SLOT : "_flw_guestTexIndex") + ")]"
                : vertex ? "sampler2D(_flw_textureHandles[" + VERTEX_SLOT + "])" : "sampler2D(_flw_guestAlbedoHandle)";
        Map<String, String> fragmentVaryings = vertex ? fragment.varyings() : Map.of();
        boolean[] result = new boolean[2];
        Map<String, String> varyings = new LinkedHashMap<>();
        Map<String, String> assignments = new LinkedHashMap<>();
        var parser = GuestShaders.versionedTransformer();
        parser.setTransformation((tree, root) -> {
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
                        result[1] = true;
                        return;
                    }
                    if (sampler) {
                        albedo.add(member);
                        continue;
                    }
                    varyings.put(name, type);
                    ExternalDeclaration varying = parser.parseExternalDeclaration(root,
                            (vertex ? "flat out " : "flat in ") + type + " " + name + ";");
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
                            result[1] = true;
                            return;
                        }
                        references.add(reference);
                    } else if (identifier.getParent() != member
                            && !(identifier.getParent() instanceof FunctionCallExpression)) {
                        result[1] = true;
                        return;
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
            result[0] = !references.isEmpty();
            String slot = vulkan ? "uint _flw_guestTexIndex" : "uvec2 _flw_guestAlbedoHandle";
            List<String> declarations = new ArrayList<>();
            if (vertex) {
                for (var entry : fragmentVaryings.entrySet()) {
                    if (varyings.containsKey(entry.getKey())) continue;
                    if (root.identifierIndex.has(entry.getKey())) {
                        result[1] = true;
                        return;
                    }
                    declarations.add("flat out " + entry.getValue() + " " + entry.getKey() + ";");
                    varyings.put(entry.getKey(), entry.getValue());
                }
                if (!vulkan && (result[0] || fragment.sampled())) declarations.add(HANDLES);
                if (!varyings.isEmpty()) declarations.add(INFO);
                if (fragment.sampled()) declarations.add("flat out " + slot + ";");
                declarations.add("uint " + VERTEX_SLOT + ";");
                // After the guest vertex entry's _flw_guestVertex().
                assignments.put(VERTEX_SLOT, "_flw_drawCommands[_flw_baseDraw + uint(gl_DrawIDARB)]"
                        + ".packedTexIndices & 0xFFFFu");
                if (fragment.sampled()) {
                    if (vulkan) assignments.put("_flw_guestTexIndex", VERTEX_SLOT);
                    else assignments.put("_flw_guestAlbedoHandle", "_flw_textureHandles[" + VERTEX_SLOT + "]");
                }
                varyings.forEach((name, type) -> assignments.put(name, type + "(" + ALBEDO_UNIFORMS.get(name) + ")"));
            } else if (result[0]) {
                declarations.add("flat in " + slot + ";");
            }
            if (!vulkan && result[0]) {
                GuestShaders.preamble(parser, tree,
                        compilation -> compilation.requireExtension("GL_ARB_bindless_texture"));
            }
            for (String declaration : declarations) {
                tree.injectNode(ASTInjectionPoint.BEFORE_DECLARATIONS,
                        parser.parseExternalDeclaration(root, declaration));
            }
        });
        String transformed = parser.transform(source);
        if (result[1]) return null;
        return new Stage(transformed, result[0], varyings, assignments);
    }

    private static boolean uniform(@Nullable TypeQualifier qualifier) {
        return qualifier != null && qualifier.getParts().stream().anyMatch(part -> part instanceof StorageQualifier
                storage && storage.storageType == StorageQualifier.StorageType.UNIFORM);
    }

    /**
     * Converted pack stages; {@code assignments}: the guest vertex entry's, in order.
     */
    record Conversion(String vertex, String fragment, Map<String, String> assignments) {
    }

    private record Stage(String source, boolean sampled, Map<String, String> varyings,
                         Map<String, String> assignments) {
    }
}
