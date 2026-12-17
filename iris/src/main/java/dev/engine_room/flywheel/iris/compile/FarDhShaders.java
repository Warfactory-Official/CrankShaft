package dev.engine_room.flywheel.iris.compile;

import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly.RawSource;
import io.github.douira.glsl_transformer.ast.node.TranslationUnit;
import io.github.douira.glsl_transformer.ast.node.declaration.DeclarationMember;
import io.github.douira.glsl_transformer.ast.node.declaration.TypeAndInitDeclaration;
import io.github.douira.glsl_transformer.ast.node.expression.ReferenceExpression;
import io.github.douira.glsl_transformer.ast.node.expression.binary.BinaryExpression;
import io.github.douira.glsl_transformer.ast.node.expression.binary.GreaterThanEqualExpression;
import io.github.douira.glsl_transformer.ast.node.expression.binary.GreaterThanExpression;
import io.github.douira.glsl_transformer.ast.node.expression.binary.LessThanExpression;
import io.github.douira.glsl_transformer.ast.node.expression.binary.LessThanEqualExpression;
import io.github.douira.glsl_transformer.ast.node.expression.binary.MultiplicationAssignmentExpression;
import io.github.douira.glsl_transformer.ast.node.expression.unary.FunctionCallExpression;
import io.github.douira.glsl_transformer.ast.node.expression.unary.GroupingExpression;
import io.github.douira.glsl_transformer.ast.node.expression.unary.MemberAccessExpression;
import io.github.douira.glsl_transformer.ast.node.external_declaration.DeclarationExternalDeclaration;
import io.github.douira.glsl_transformer.ast.node.statement.selection.SelectionStatement;
import io.github.douira.glsl_transformer.ast.node.statement.terminal.DiscardStatement;
import io.github.douira.glsl_transformer.ast.node.type.initializer.ExpressionInitializer;
import io.github.douira.glsl_transformer.ast.query.Root;
import io.github.douira.glsl_transformer.ast.transform.ASTInjectionPoint;
import io.github.douira.glsl_transformer.ast.transform.JobParameters;
import io.github.douira.glsl_transformer.ast.transform.SingleASTTransformer;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Supplies DH's decoded vertex inputs from one retained surface pixel; the pack keeps both shader stages.
 */
public final class FarDhShaders {
    private static final SingleASTTransformer<JobParameters> TRANSFORMER = GuestShaders.versionedTransformer();
    private static final SingleASTTransformer<JobParameters> FRAGMENT = GuestShaders.versionedTransformer();
    private static final Set<String> VANILLA_DEPTH = Set.of("depthtex0", "depthtex1");
    // irisOffsetData, irisUvNormal: Iris 1.12.
    private static final Set<String> ATTRIBUTES = Set.of("vPosition", "iris_color", "irisExtra", "irisOffsetData",
            "irisUvNormal");
    #if MC >= 26.3
    // 26.3: Iris 1.12 binds the pixel list as an engine storage block on either backend. Retained surfaces carry their
    // own normal and no DH model quads: no normal decode, no texel discard.
    private static final String PIXELS = "layout(std430) readonly buffer _FlwFarPixels { uint _flw_farPixels[]; };";
    private static final String PIXEL = "_flw_farPixels[gl_InstanceID]";
    private static final String INIT = "irisOffsetData = uvec4(0u); irisUvNormal = uvec4(0u); iris_ModelUv = vec2(0.0);"
            + " iris_UsesModelUv = 0u;";
    #else
    private static final String PIXELS = "uniform usamplerBuffer _flw_farPixels;";
    private static final String PIXEL = "texelFetch(_flw_farPixels, gl_InstanceID).r";
    private static final String INIT = "";
    #endif
    private static final String INPUTS = """
            uniform sampler2D _flw_farColor;
            uniform sampler2D _flw_farNormal;
            uniform sampler2D _flw_farLight;
            uniform sampler2D _flw_farDepth;
            %s
            uniform usampler2D _flw_farMaterial;
            uniform mat4 _flw_farInverseProjection;
            uniform mat4 _flw_farViewToWorld;
            uniform float _flw_farMainRadius;
            vec3 _flw_farCenter;
            vec3 _flw_farPosition(vec2 uv, float depth, vec3 center, vec3 viewNormal, ivec2 size,
                    mat4 inverseProjection, mat4 viewToWorld);
            void _flw_farInit() {
                ivec2 size = textureSize(_flw_farDepth, 0);
                uint pixel = %s;
                ivec2 at = ivec2(int(pixel) %% size.x, int(pixel) / size.x);
                vec2 uv = (vec2(at) + 0.5) / vec2(size);
                float depth = texelFetch(_flw_farDepth, at, 0).r;
                vec4 view = _flw_farInverseProjection * vec4(uv * 2.0 - 1.0,
                        depth, 1.0);
                vec3 center = view.xyz / view.w;
                _flw_farCenter = (_flw_farViewToWorld * vec4(center, 1.0)).xyz;
                vec3 normal = normalize(texelFetch(_flw_farNormal, at, 0).xyz * 2.0 - 1.0);
                vec3 viewNormal = inverse(mat3(_flw_farViewToWorld)) * normal;
                vec3 corner = _flw_farPosition(uv, depth, center, viewNormal, size,
                        _flw_farInverseProjection, _flw_farViewToWorld);
                vec3 world = (_flw_farViewToWorld * vec4(corner, 1.0)).xyz;
                vec4 light = texelFetch(_flw_farLight, at, 0);
                uvec4 material = texelFetch(_flw_farMaterial, at, 0);
                _vert_position = world;
                _vert_normal = normal;
                _vert_color = vec4(texelFetch(_flw_farColor, at, 0).rgb, 1.0);
                _vert_tex_light_coord = mix(light.xy + 1.0 / 32.0, vec2(15.5 / 16.0), light.z);
                dhMaterialId = int((material.w >> 25u) & 15u);
                iris_vBlockPos = world;
                iris_TexId = uvec2(0u);
                %s
            }
            """.formatted(PIXELS, PIXEL, INIT);
    private static final String QUAD_POSITION = """
            const vec2 _flw_farCorners[4] = vec2[4](
                    vec2(-0.5, -0.5), vec2(0.5, -0.5), vec2(0.5, 0.5),
                    vec2(-0.5, 0.5));
            vec3 _flw_farPosition(vec2 uv, float depth, vec3 center, vec3 viewNormal, ivec2 size,
                    mat4 inverseProjection, mat4 viewToWorld) {
                vec2 cornerUv = uv + _flw_farCorners[gl_VertexID] / vec2(size);
                vec4 projected = inverseProjection * vec4(cornerUv * 2.0 - 1.0, depth, 1.0);
                vec3 ray = projected.xyz / projected.w;
                return ray * (dot(viewNormal, center) / dot(viewNormal, ray));
            }
            """;

    static {
        TRANSFORMER.setTransformation((tree, root) -> {
            for (var external : tree.getChildren()) {
                if (external instanceof DeclarationExternalDeclaration declaration
                        && declaration.getDeclaration() instanceof TypeAndInitDeclaration typed
                        && typed.getMembers().size() == 1
                        && ATTRIBUTES.contains(typed.getMembers().getFirst().getName().getName())) {
                    typed.getType().setTypeQualifier(null);
                }
            }
            #if MC >= 26.3
            // 26.3: the pixel list is a storage block; Iris 1.12 resolves DH's near clip only afterwards, and retained
            // surfaces draw unclipped.
            GuestShaders.requireFarVersion(tree);
            root.rename("clipDistance", "_flw_farClipDistance");
            #endif
            for (var call : root.nodeIndex.getStream(FunctionCallExpression.class).toList()) {
                if (call.getFunctionName() != null && call.getFunctionName().getName().equals("_vert_init")) {
                    call.replaceByAndDelete(TRANSFORMER.parseExpression(root, "_flw_farInit()"));
                }
            }
            Compilation library = new Compilation();
            library.appendComponent(new RawSource("far_dh_inputs", INPUTS));
            library.appendComponent(new RawSource("far_dh_position", QUAD_POSITION));
            injectLibrary(TRANSFORMER, tree, ASTInjectionPoint.BEFORE_FUNCTIONS, library);
            tree.appendMainFunctionBody(TRANSFORMER,
                    "if (_flw_farMainRadius > 0.0 && length(_flw_farCenter.xz) > _flw_farMainRadius) gl_Position = vec4(2.0, 2.0, 2.0, 1.0);");
        });
        FRAGMENT.setTransformation((tree, root) -> {
            #if MC >= 26.3
            GuestShaders.requireFarVersion(tree);
            root.rename("clipDistance", "_flw_farClipDistance");
            #endif
            var farReferences = root.nodeIndex.getStream(ReferenceExpression.class)
                                              .filter(reference -> reference.getIdentifier().getName().equals("far")
                                                      && GlslScopes.global(reference))
                                              .toList();
            // The pack's LoD handoff, which the main pass lifts: a cut at a distance from far, and a cut where main depth
            // holds vanilla geometry; inside vanilla's radius the retained surface stands for that geometry and tests
            // main depth itself. A variable initialised from either (BSL's minDist, fullDepth) carries the same cut.
            var handoffReferences = derived(root, farReferences);
            var vanillaReferences = derived(root, root.nodeIndex.getStream(ReferenceExpression.class)
                                                                 .filter(reference -> VANILLA_DEPTH.contains(
                                                                         reference.getIdentifier().getName())
                                                                         && GlslScopes.global(reference))
                                                                 .toList());
            var comparisons = List.<Class<? extends BinaryExpression>>of(LessThanExpression.class,
                                          LessThanEqualExpression.class, GreaterThanExpression.class, GreaterThanEqualExpression.class)
                                  .stream().flatMap(type -> root.nodeIndex.getStream(type)).toList();
            Set<SelectionStatement> cuts = Collections.newSetFromMap(new IdentityHashMap<>());
            for (var discard : root.nodeIndex.getStream(DiscardStatement.class).toList()) {
                var selection = discard.getAncestor(SelectionStatement.class);
                if (selection == null || !(discard == selection.getIfTrue()
                        || discard.hasAncestor(selection.getIfTrue()))) continue;
                var condition = selection.getCondition();
                boolean handoff = vanillaReferences.stream().anyMatch(
                        reference -> reference == condition || reference.hasAncestor(condition))
                        || comparisons.stream().anyMatch(comparison -> {
                    if (!(comparison == condition || comparison.hasAncestor(condition))) return false;
                    var threshold = comparison instanceof LessThanExpression || comparison instanceof LessThanEqualExpression
                            ? comparison.getRight() : comparison.getLeft();
                    return handoffReferences.stream().anyMatch(
                            reference -> reference == threshold || reference.hasAncestor(threshold));
                });
                if (handoff) cuts.add(selection);
            }
            // A lifted cut skips its whole branch: Bliss returns after its discard.
            for (var cut : cuts) {
                var condition = cut.getCondition();
                var lifted = (BinaryExpression) FRAGMENT.parseExpression(root,
                        "_flw_farMainRadius <= 0.0 && (_flw_farCut)");
                condition.replaceBy(lifted);
                ((GroupingExpression) lifted.getRight()).getOperand().replaceByAndDelete(condition);
            }
            for (var call : root.nodeIndex.getStream(FunctionCallExpression.class).toList()) {
                if (call.getFunctionName() == null || !call.getFunctionName().getName().equals("smoothstep")
                        || call.getParameters().size() != 3) continue;
                boolean nearHandoff = call.getParameters().subList(0, 2).stream().allMatch(parameter ->
                        handoffReferences.stream().anyMatch(
                                reference -> reference == parameter || reference.hasAncestor(parameter)));
                var multiply = call.getAncestor(MultiplicationAssignmentExpression.class);
                if (!nearHandoff || multiply == null
                        || !(multiply.getLeft() instanceof MemberAccessExpression alpha)
                        || !Set.of("a", "w").contains(alpha.getMember().getName())) continue;
                var replacement = (FunctionCallExpression) FRAGMENT.parseExpression(root,
                        "_flw_farHandoff(_flw_farAlpha)");
                call.replaceBy(replacement);
                replacement.getParameters().getFirst().replaceByAndDelete(call);
            }
            Compilation library = new Compilation();
            library.appendComponent(new RawSource("far_dh_handoff", """
                    uniform float _flw_farMainRadius;
                    float _flw_farHandoff(float alpha) {
                        return _flw_farMainRadius > 0.0 ? 1.0 : alpha;
                    }
                    """));
            injectLibrary(FRAGMENT, tree, ASTInjectionPoint.BEFORE_DECLARATIONS, library);
        });
    }

    #if MC >= 26.3
    /**
     * 26.3: Iris 1.12's {@code dhProjection} pair is a frame uniform; the variant takes it per draw under these names.
     */
    public static final String DH_PROJECTION = "_flw_farDhProjection";
    public static final String DH_PROJECTION_INVERSE = "_flw_farDhProjectionInverse";
    private static final SingleASTTransformer<JobParameters> PROJECTION = GuestShaders.versionedTransformer();

    static {
        PROJECTION.setTransformation((tree, root) -> {
            root.rename("dhProjection", DH_PROJECTION);
            root.rename("dhProjectionInverse", DH_PROJECTION_INVERSE);
        });
    }
    #endif

    private FarDhShaders() {
    }

    // {@code sources} and every reference to a variable initialised from one of them.
    private static List<ReferenceExpression> derived(Root root, List<ReferenceExpression> sources) {
        var names = root.nodeIndex.getStream(DeclarationMember.class)
                                  .filter(member -> member.getInitializer() instanceof ExpressionInitializer initializer
                                          && sources.stream().anyMatch(reference -> reference.hasAncestor(initializer)))
                                  .map(member -> member.getName().getName()).collect(Collectors.toSet());
        return root.nodeIndex.getStream(ReferenceExpression.class)
                             .filter(reference -> sources.contains(reference)
                                     || names.contains(reference.getIdentifier().getName()))
                             .toList();
    }

    private static void injectLibrary(SingleASTTransformer<JobParameters> parser, TranslationUnit target,
                                      ASTInjectionPoint point, Compilation source) {
        source.version(ShaderAssembly.glslVersion());
        var library = parser.parseTranslationUnit(target.getRoot(), source.assembledSource());
        target.injectNodes(point,
                library.getChildren().stream().map(node -> node.cloneInto(target.getRoot())).toList());
        library.detachAndDelete();
    }

    public static String vertex(String patchedVertex) {
        return TRANSFORMER.transform(patchedVertex);
    }

    public static String fragment(String patchedFragment) {
        return FRAGMENT.transform(patchedFragment);
    }
    #if MC >= 26.3

    /**
     * A stage after Iris's DH uniform patch, with {@link #DH_PROJECTION} and {@link #DH_PROJECTION_INVERSE}.
     */
    public static String drawProjection(String stage) {
        return PROJECTION.transform(stage);
    }
    #endif
}
