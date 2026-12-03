package dev.engine_room.flywheel.iris.experimental.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import dev.engine_room.flywheel.iris.compile.ExperimentalBindless;
import net.irisshaders.iris.pipeline.transform.PatchedShader;
import net.irisshaders.iris.vulkan.VulkanPackResources;
import net.irisshaders.iris.vulkan.VulkanShaderBindings;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Carries the shader's table declaration into the pipeline layouts Iris creates from its draw layout, including
 * asynchronous pipeline and library creation.
 */
@Mixin(VulkanShaderBindings.class)
abstract class ExperimentalVkShaderBindingsMixin {
    @Shadow
    @Final
    private VulkanPackResources pack;

    @ModifyExpressionValue(method = "<init>", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/vulkan/VulkanSamplerHeap;drawLayout(Ljava/util/List;)J"))
    private long flywheel$tableDrawLayout(long drawLayout, @Local(argsOnly = true) PatchedShader shader) {
        return ExperimentalBindless.declaresTable(shader.layout())
                ? pack.getSamplerHeap().flywheel$tableDrawLayout(drawLayout) : drawLayout;
    }
}
