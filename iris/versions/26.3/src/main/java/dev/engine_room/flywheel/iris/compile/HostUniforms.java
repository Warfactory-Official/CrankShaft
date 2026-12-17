package dev.engine_room.flywheel.iris.compile;

import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.buffers.Std140SizeCalculator;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.engine_room.flywheel.compat.backend.UniformData;
import dev.engine_room.flywheel.compat.backend.UniformStorage;
import dev.engine_room.flywheel.compat.backend.UniformStorageOps;
import io.github.douira.glsl_transformer.ast.node.declaration.DeclarationMember;
import io.github.douira.glsl_transformer.ast.node.declaration.TypeAndInitDeclaration;
import io.github.douira.glsl_transformer.ast.node.external_declaration.FunctionDefinition;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.StorageQualifier;
import io.github.douira.glsl_transformer.ast.print.ASTPrinter;
import io.github.douira.glsl_transformer.ast.transform.ASTInjectionPoint;
import io.github.douira.glsl_transformer.ast.transform.JobParameters;
import io.github.douira.glsl_transformer.ast.transform.SingleASTTransformer;
import net.irisshaders.iris.gl.uniform.FloatSupplier;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.uniforms.SystemTimeUniforms;
import org.joml.Matrix4fc;
import org.joml.Vector2fc;
import org.joml.Vector3fc;
import org.joml.Vector3ic;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;

import java.nio.ByteBuffer;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * A host variant's own uniforms as one std140 block written per draw: Iris on Vulkan holds a program's loose draw
 * uniforms in at most 128 push-constant bytes. The block replaces the members' loose declarations in each stage that
 * declares one, with every member in registration order. Render thread.
 */
public final class HostUniforms {
    private final String block;
    private final Map<String, Member> members = new LinkedHashMap<>();
    private final Std140SizeCalculator size = new Std140SizeCalculator();
    private final SingleASTTransformer<JobParameters> transformer = GuestShaders.versionedTransformer();
    private @Nullable UniformStorage<Values> storage;
    private int frame;

    HostUniforms(String block) {
        this.block = block;
        transformer.setTransformation((tree, root) -> {
            boolean hosted = false;
            for (var member : root.nodeIndex.getStream(DeclarationMember.class).toList()) {
                String name = member.getName().getName();
                var registered = members.get(name);
                if (registered == null || member.hasAncestor(FunctionDefinition.class)) continue;
                var declaration = member.getAncestor(TypeAndInitDeclaration.class);
                var qualifier = declaration.getType().getTypeQualifier();
                if (qualifier == null || qualifier.getParts().stream().noneMatch(part -> part instanceof StorageQualifier
                        storage && storage.storageType == StorageQualifier.StorageType.UNIFORM)) continue;
                String type = ASTPrinter.printSimple(declaration.getType().getTypeSpecifier()).strip();
                if (!type.equals(registered.type())) {
                    throw new IllegalStateException("Host uniform " + name + " is declared " + type + ", hosted as "
                            + registered.type());
                }
                member.detachAndDelete();
                if (declaration.getMembers().isEmpty()) declaration.getParent().detachAndDelete();
                hosted = true;
            }
            if (hosted) tree.parseAndInjectNode(transformer, ASTInjectionPoint.BEFORE_DECLARATIONS, declaration());
        });
    }

    /**
     * The block's name, under which {@link #write} binds.
     */
    public String block() {
        return block;
    }

    public HostUniforms uniformMatrix(String name, Supplier<? extends Matrix4fc> value) {
        size.putMat4f();
        return add(name, "mat4", builder -> builder.putMat4f(value.get()));
    }

    public HostUniforms uniform3f(String name, Supplier<? extends Vector3fc> value) {
        size.putVec3();
        return add(name, "vec3", builder -> builder.putVec3(value.get()));
    }

    public HostUniforms uniform2f(String name, Supplier<? extends Vector2fc> value) {
        size.putVec2();
        return add(name, "vec2", builder -> builder.putVec2(value.get()));
    }

    public HostUniforms uniform3i(String name, Supplier<? extends Vector3ic> value) {
        size.putIVec3();
        return add(name, "ivec3", builder -> builder.putIVec3(value.get()));
    }

    public HostUniforms uniform1ui(String name, IntSupplier value) {
        size.putInt();
        return add(name, "uint", builder -> builder.putInt(value.getAsInt()));
    }

    public HostUniforms uniform1b(String name, BooleanSupplier value) {
        size.putInt();
        return add(name, "bool", builder -> builder.putInt(value.getAsBoolean() ? 1 : 0));
    }

    public HostUniforms uniform1f(String name, FloatSupplier value) {
        size.putFloat();
        return add(name, "float", builder -> builder.putFloat(value.getAsFloat()));
    }

    private HostUniforms add(String name, String type, Consumer<Std140Builder> write) {
        if (storage != null) throw new IllegalStateException("Host uniforms registered after the first write");
        if (members.put(name, new Member(type, write)) != null) {
            throw new IllegalStateException("Host uniform " + name + " registered twice");
        }
        return this;
    }

    /**
     * Iris's patched stages with the members' loose declarations replaced by the block.
     */
    public Map<PatchShaderType, String> hoist(Map<PatchShaderType, String> stages) {
        if (members.isEmpty()) return stages;
        var hoisted = new EnumMap<PatchShaderType, String>(PatchShaderType.class);
        stages.forEach((stage, source) -> hoisted.put(stage, transformer.transform(source)));
        return hoisted;
    }

    /**
     * The members' current values in this frame's uniform storage.
     */
    public GpuBufferSlice write() {
        // Iris's frame counter advances once per rendered frame.
        int counter = SystemTimeUniforms.COUNTER.getAsInt();
        if (storage == null) {
            storage = UniformStorageOps.create("flywheel:" + block, size.get(), 4);
        } else if (counter != frame) {
            storage.endFrame();
        }
        frame = counter;
        // JOML writes through the buffer's address: build off-heap, keep a heap copy for the storage's equality.
        try (var stack = MemoryStack.stackPush()) {
            var builder = Std140Builder.intoBuffer(stack.calloc(size.get()));
            members.values().forEach(member -> member.write().accept(builder));
            var built = builder.get();
            return storage.writeUniform(new Values(ByteBuffer.allocate(built.remaining()).put(built).flip()));
        }
    }

    public void close() {
        if (storage != null) storage.close();
        storage = null;
    }

    private String declaration() {
        var body = new StringBuilder("layout(std140) uniform ").append(block).append(" {");
        members.forEach((name, member) -> body.append(' ').append(member.type()).append(' ').append(name).append(';'));
        return body.append(" };").toString();
    }

    private record Member(String type, Consumer<Std140Builder> write) {
    }

    // Equal contents share a slot.
    private record Values(ByteBuffer data) implements UniformData {
        @Override
        public void write(ByteBuffer buffer) {
            buffer.put(data.duplicate());
        }
    }
}
