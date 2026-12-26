package dev.engine_room.flywheel.iris.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.engine_room.flywheel.iris.GuestProgramSamplers;
import io.github.douira.glsl_transformer.ast.node.declaration.InterfaceBlockDeclaration;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.StorageQualifier;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.TypeQualifier;
import io.github.douira.glsl_transformer.ast.query.Root;
import net.irisshaders.iris.pipeline.transform.Glsl;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.pipeline.transform.vulkan.VulkanShaderPatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * A guest program's engine storage blocks change per draw, which the per-frame storage heap cannot express: they move
 * from the heap's set to {@link GuestProgramSamplers#EXTERNAL_SET}.
 */
@Mixin(VulkanShaderPatcher.class)
abstract class VkStorageHeapMixin {
    @WrapOperation(method = "lowerStorageBufferHeap -> run()V", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/pipeline/transform/Glsl;hasStorage(Lio/github/douira/glsl_transformer/ast/node/type/qualifier/TypeQualifier;Lio/github/douira/glsl_transformer/ast/node/type/qualifier/StorageQualifier$StorageType;)Z"))
    private static boolean flywheel$drawStorage(TypeQualifier qualifier, StorageQualifier.StorageType storage,
                                                Operation<Boolean> original, @Local InterfaceBlockDeclaration block,
                                                @Local(argsOnly = true) Root root) {
        var external = GuestProgramSamplers.patching();
        if (!original.call(qualifier, storage)) return false;
        if (external == null || !external.contains(block.getBlockName().getName())) return true;
        int binding = Glsl.integer(Glsl.layout(qualifier, "binding").getExpression(), root);
        Glsl.setLayout(qualifier, "set", GuestProgramSamplers.EXTERNAL_SET);
        Glsl.setLayout(qualifier, "binding", GuestProgramSamplers.EXTERNAL_FIRST_BINDING + binding);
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
                            source.count(), GuestProgramSamplers.EXTERNAL_SET,
                            GuestProgramSamplers.EXTERNAL_FIRST_BINDING + source.binding(), source.originalBinding(),
                            source.stages(), source.access());
                }).toList(), lowered.pushUniforms());
    }
}
