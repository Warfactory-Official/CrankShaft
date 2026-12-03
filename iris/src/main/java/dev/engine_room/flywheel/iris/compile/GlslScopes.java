package dev.engine_room.flywheel.iris.compile;

import io.github.douira.glsl_transformer.ast.node.abstract_node.ASTNode;
import io.github.douira.glsl_transformer.ast.node.declaration.Declaration;
import io.github.douira.glsl_transformer.ast.node.declaration.TypeAndInitDeclaration;
import io.github.douira.glsl_transformer.ast.node.expression.ReferenceExpression;
import io.github.douira.glsl_transformer.ast.node.expression.unary.FunctionCallExpression;
import io.github.douira.glsl_transformer.ast.node.external_declaration.FunctionDefinition;
import io.github.douira.glsl_transformer.ast.node.statement.CompoundStatement;
import io.github.douira.glsl_transformer.ast.node.statement.loop.ForLoopStatement;
import io.github.douira.glsl_transformer.ast.node.statement.terminal.DeclarationStatement;
import io.github.douira.glsl_transformer.ast.query.Root;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Name resolution for rewrites of a pack's shaders: its call graph, and its globals, whose rewrites must leave
 * references bound to parameters and locals.
 */
public final class GlslScopes {
    private GlslScopes() {
    }

    /**
     * {@code entry} and every function it calls, directly or through others.
     */
    public static Set<FunctionDefinition> reachable(Root root, String entry) {
        var functions = root.nodeIndex.getStream(FunctionDefinition.class).toList();
        var byName = functions.stream().collect(Collectors.groupingBy(
                candidate -> candidate.getFunctionPrototype().getName().getName()));
        var calls = root.nodeIndex.getStream(FunctionCallExpression.class).toList();
        Set<FunctionDefinition> reachable = new HashSet<>();
        var queued = new ArrayList<>(byName.get(entry));
        for (int i = 0; i < queued.size(); i++) {
            var caller = queued.get(i);
            if (!reachable.add(caller)) continue;
            for (var call : calls) {
                if (call.hasAncestor(caller) && call.getFunctionName() != null) {
                    queued.addAll(byName.getOrDefault(call.getFunctionName().getName(), List.of()));
                }
            }
        }
        return reachable;
    }

    /**
     * Whether {@code reference} binds to the global of its name: no parameter of its function and no local declared
     * before it in an enclosing scope shadows it. A declarator's scope begins after its initializer.
     */
    static boolean global(ReferenceExpression reference) {
        String name = reference.getIdentifier().getName();
        var function = reference.getAncestor(FunctionDefinition.class);
        if (function == null) return true;
        if (function.getFunctionPrototype().getParameters().stream()
                    .anyMatch(parameter -> parameter.getName() != null && parameter.getName().getName().equals(name))) {
            return false;
        }
        ASTNode child = reference;
        for (var parent = reference.getParent(); parent != function; child = parent, parent = parent.getParent()) {
            if (parent instanceof CompoundStatement block) {
                for (var statement : block.getStatements()) {
                    if (statement == child) {
                        if (statement instanceof DeclarationStatement declaration
                                && declaredBefore(declaration.getDeclaration(), name, reference)) return false;
                        break;
                    }
                    if (statement instanceof DeclarationStatement declaration
                            && declaredBefore(declaration.getDeclaration(), name, null)) return false;
                }
            } else if (parent instanceof ForLoopStatement loop && loop.getInitDeclaration() != null
                    && declaredBefore(loop.getInitDeclaration(), name, child == loop.getInitDeclaration()
                    ? reference : null)) {
                return false;
            }
        }
        return true;
    }

    // Members up to the one containing `reference` (all members when null).
    private static boolean declaredBefore(Declaration declaration, String name, @Nullable ASTNode reference) {
        if (!(declaration instanceof TypeAndInitDeclaration typed)) return false;
        for (var member : typed.getMembers()) {
            if (reference != null && reference.hasAncestor(member)) return false;
            if (member.getName().getName().equals(name)) return true;
        }
        return false;
    }
}
