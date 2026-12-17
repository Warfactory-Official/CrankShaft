package dev.engine_room.flywheel.iris.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import dev.engine_room.flywheel.iris.DepthClamps;
import net.irisshaders.iris.vulkan.VulkanGraphicsPipeline;
import org.lwjgl.vulkan.VkPipelineRasterizationStateCreateInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(VulkanGraphicsPipeline.class)
abstract class VkDepthClampMixin {
    #if MC >= 26.4
    @ModifyExpressionValue(method = "<init>(Lorg/lwjgl/vulkan/VkDevice;Lnet/irisshaders/iris/vulkan/VulkanSamplerHeap;Ljava/util/Map;[IILjava/util/List;Ljava/util/List;Ljava/util/BitSet;Lnet/irisshaders/iris/vulkan/VulkanGraphicsPipeline$WorldState;ILnet/irisshaders/iris/vulkan/VulkanGraphicsPipeline$ShaderLibrary;J)V", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/VkPipelineRasterizationStateCreateInfo;lineWidth(F)Lorg/lwjgl/vulkan/VkPipelineRasterizationStateCreateInfo;"))
    #else
    @ModifyExpressionValue(method = "<init>(Lorg/lwjgl/vulkan/VkDevice;Lnet/irisshaders/iris/vulkan/VulkanSamplerHeap;Ljava/util/Map;[IILjava/util/List;Ljava/util/List;Ljava/util/BitSet;Lnet/irisshaders/iris/vulkan/VulkanGraphicsPipeline$WorldState;ILnet/irisshaders/iris/vulkan/VulkanGraphicsPipeline$ShaderLibrary;JZ)V", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/VkPipelineRasterizationStateCreateInfo;lineWidth(F)Lorg/lwjgl/vulkan/VkPipelineRasterizationStateCreateInfo;"))
    #endif
    private VkPipelineRasterizationStateCreateInfo flywheel$depthClamp(VkPipelineRasterizationStateCreateInfo raster,
                                                                     @Local(name = "state") RenderPipeline carrier) {
        return raster.depthClampEnable(DepthClamps.clamps(carrier));
    }
}
