package dev.engine_room.flywheel.iris.compile.patches;

import dev.engine_room.flywheel.iris.compile.GuestShaders;
import io.github.douira.glsl_transformer.ast.node.declaration.DeclarationMember;
import io.github.douira.glsl_transformer.ast.node.expression.ReferenceExpression;
import io.github.douira.glsl_transformer.ast.node.expression.binary.AssignmentExpression;
import io.github.douira.glsl_transformer.ast.node.expression.binary.MultiplicationExpression;
import io.github.douira.glsl_transformer.ast.node.external_declaration.FunctionDefinition;
import io.github.douira.glsl_transformer.ast.node.statement.terminal.ExpressionStatement;
import io.github.douira.glsl_transformer.ast.node.type.initializer.ExpressionInitializer;
import io.github.douira.glsl_transformer.ast.print.ASTPrinter;
import io.github.douira.glsl_transformer.ast.query.Root;
import io.github.douira.glsl_transformer.ast.transform.ASTInjectionPoint;
import io.github.douira.glsl_transformer.ast.transform.ASTParser;

public final class SundialTranslucent {
    public static final String MARKER = "_flw_sundialTranslucent";
    public static final String SHADOW_MARKER = "_flw_sundialShadowTranslucent";

    private SundialTranslucent() {
    }

    public static String shadowVertex(String vertex, String fragment) {
        // Sundial removes shadow classification in dimensions whose shadow fragment unconditionally discards.
        var parser = GuestShaders.versionedTransformer();
        var body = parser.parseSeparateTranslationUnit(fragment).getOneMainDefinitionBody();
        if (ASTPrinter.printSimple(body).replaceAll("\\s+", "").equals("{discard;}")) return vertex;
        parser.setTransformation((_, root) -> {
            int changed = 0;
            for (var member : root.nodeIndex.getStream(DeclarationMember.class).toList()) {
                if (!member.getName().getName().equals("isTransparent")) continue;
                if (!(member.getInitializer() instanceof ExpressionInitializer initializer)
                        || !(initializer.getExpression() instanceof MultiplicationExpression expression)
                        || !ASTPrinter.printSimple(expression.getRight()).contains("isWater")) {
                    throw new IllegalStateException("Sundial translucent shadow classification changed");
                }
                // The native translucent pass classifies by draw category, not the centre texel's alpha.
                initializer.setExpression(parser.parseExpression(root, ASTPrinter.printSimple(expression.getRight())));
                changed++;
            }
            if (changed != 1)
                throw new IllegalStateException("Sundial shadow program has no unique transparency classification");
        });
        return parser.transform(vertex);
    }

    private static String lightmap(Root root, ASTParser parser) {
        for (var identifier : root.identifierIndex.getStream("gl_MultiTexCoord1").toList()) {
            if (identifier.getParent() instanceof ReferenceExpression reference) {
                // Colorwheel light coordinates are texel-centred; restore the pack's native input units.
                reference.replaceByAndDelete(parser.parseExpression(root,
                        "vec4(_flw_contractLight * 256.0 - 8.0, 0.0, 1.0)"));
            }
        }
        FunctionDefinition main = root.nodeIndex.getStream(FunctionDefinition.class)
                                                .filter(function -> function.getFunctionPrototype().getName()
                                                                            .getName().equals("main"))
                                                .findFirst().orElseThrow();
        String remap = null;
        for (var statement : main.getBody().getStatements()) {
            if (statement instanceof ExpressionStatement expression
                    && expression.getExpression() instanceof AssignmentExpression assignment
                    && ASTPrinter.printSimple(assignment.getLeft()).replaceAll("\\s+", "").equals("texlmcoord.pq")) {
                remap = ASTPrinter.printSimple(assignment.getRight());
            }
        }
        if (remap == null || !remap.contains("_flw_contractLight")) {
            throw new IllegalStateException("Sundial translucent vertex program has no recognized lightmap mapping");
        }
        return remap;
    }

    public static String adapt(String vertex, String fragment) {
        var parser = GuestShaders.versionedTransformer();
        String remap = lightmap(parser.parseSeparateTranslationUnit(vertex).getRoot(), parser);
        parser.setTransformation((tree, root) -> {
            int changed = 0;
            for (var assignment : root.nodeIndex.getStream(AssignmentExpression.class).toList()) {
                if (!ASTPrinter.printSimple(assignment.getLeft()).replaceAll("\\s+", "").equals("rawData.lightmap")
                        || !ASTPrinter.printSimple(assignment.getRight()).replaceAll("\\s+", "")
                                      .equals("texlmcoord.pq")) continue;
                if (!(assignment.getParent() instanceof ExpressionStatement statement)) {
                    throw new IllegalStateException("Sundial translucent lightmap assignment changed shape");
                }
                statement.replaceByAndDelete(parser.parseStatement(root, """
                        {
                            float _flw_contractAo;
                            vec4 _flw_contractOverlay;
                            vec2 _flw_contractLight;
                            clrwl_computeFragment(albedoData, rawData.albedo, _flw_contractLight,
                                    _flw_contractAo, _flw_contractOverlay);
                            if (rawData.albedo.a <= 0.0) discard;
                            rawData.albedo.rgb = mix(rawData.albedo.rgb, _flw_contractOverlay.rgb, _flw_contractOverlay.a);
                            rawData.lightmap = %s;
                        }
                        """.formatted(remap)));
                changed++;
            }
            boolean captured = root.identifierIndex.has("flw_captureUnlit");
            if (captured) tree.parseAndInjectNode(parser, ASTInjectionPoint.BEFORE_DECLARATIONS,
                    "void flw_setCaptureUnlit(bool unlit);");
            int packed = 0;
            for (var statement : root.nodeIndex.getStream(ExpressionStatement.class).toList()) {
                String call = ASTPrinter.printSimple(statement).strip();
                if (!call.startsWith("packUpGbufferDataSolid(")) continue;
                if (captured) statement.replaceByAndDelete(parser.parseStatement(root,
                        "{ flw_setCaptureUnlit(_flw_isUnlit()); " + call + " }"));
                packed++;
            }
            if (packed != 1) throw new IllegalStateException("Sundial translucent material packing changed");
            if (changed != 1)
                throw new IllegalStateException("Sundial translucent fragment program has no unique material setup");
        });
        return parser.transform(fragment);
    }
}
