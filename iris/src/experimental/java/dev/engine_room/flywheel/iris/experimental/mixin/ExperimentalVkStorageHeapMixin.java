package dev.engine_room.flywheel.iris.experimental.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.engine_room.flywheel.iris.experimental.GuestProgramSamplers;
import io.github.douira.glsl_transformer.ast.node.declaration.InterfaceBlockDeclaration;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.StorageQualifier;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.TypeQualifier;
import io.github.douira.glsl_transformer.ast.query.Root;
import net.irisshaders.iris.pipeline.transform.Glsl;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.pipeline.transform.vulkan.VulkanShaderPatcher;
import net.irisshaders.iris.samplers.SamplerHeapLayout;
import net.irisshaders.iris.samplers.VulkanHeapLayout;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * A guest program's engine storage blocks change per draw, which the per-frame storage heap cannot express: they move
 * from the heap's set to the push-descriptor draw set, past the draw resources' bindings.
 */
@Mixin(VulkanShaderPatcher.class)
abstract class ExperimentalVkStorageHeapMixin {
    @WrapOperation(method = "lambda$lowerStorageBufferHeap$1", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/pipeline/transform/Glsl;hasStorage(Lio/github/douira/glsl_transformer/ast/node/type/qualifier/TypeQualifier;Lio/github/douira/glsl_transformer/ast/node/type/qualifier/StorageQualifier$StorageType;)Z"))
    private static boolean flywheel$drawStorage(TypeQualifier qualifier, StorageQualifier.StorageType storage,
                                                Operation<Boolean> original, @Local InterfaceBlockDeclaration block,
                                                @Local(argsOnly = true) Root root) {
        var external = GuestProgramSamplers.patching();
        if (!original.call(qualifier, storage)) return false;
        if (external == null || !external.contains(block.getBlockName().getName())) return true;
        int binding = Glsl.integer(Glsl.layout(qualifier, "binding").getExpression(), root);
        Glsl.setLayout(qualifier, "set", SamplerHeapLayout.DRAW_DESCRIPTOR_SET);
        Glsl.setLayout(qualifier, "binding", VulkanHeapLayout.DRAW_BUFFER_BINDING + binding);
        return false;
    }

    @ModifyReturnValue(method = "lowerStorageBufferHeap", at = @At("RETURN"))
    private static ShaderResourceLayout flywheel$drawStorage(ShaderResourceLayout lowered,
                                                             @Local(argsOnly = true) ShaderResourceLayout resources) {
        var external = GuestProgramSamplers.patching();
        if (external == null) return lowered;
        var discovered = resources.descriptors().stream()
                                  .collect(Collectors.toMap(ShaderResourceLayout.Descriptor::name, Function.identity()));
        return new ShaderResourceLayout(lowered.uniformBufferSize(), lowered.uniforms(), lowered.descriptors().stream()
                .map(descriptor -> {
                    if (!GuestProgramSamplers.external(external, descriptor)) return descriptor;
                    var source = discovered.get(descriptor.name());
                    return new ShaderResourceLayout.Descriptor(source.name(), source.kind(), source.type(),
                            source.count(), SamplerHeapLayout.DRAW_DESCRIPTOR_SET,
                            VulkanHeapLayout.DRAW_BUFFER_BINDING + source.binding(), source.originalBinding(),
                            source.stages(), source.access());
                }).toList(), lowered.pushUniforms());
    }
}
