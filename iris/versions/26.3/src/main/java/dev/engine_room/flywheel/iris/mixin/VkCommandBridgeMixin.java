package dev.engine_room.flywheel.iris.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorHeap;
import net.irisshaders.iris.vulkan.VulkanCommandBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Iris records into Minecraft's command buffer through this bridge, binding classic descriptor sets that end the
 * engine's descriptor-buffer binding.
 */
@Mixin(VulkanCommandBridge.class)
abstract class VkCommandBridgeMixin {
    @Inject(method = "encoder", at = @At("HEAD"))
    private static void flywheel$foreignRecording(CallbackInfoReturnable<VulkanCommandEncoder> cir) {
        VkDescriptorHeap.notifyForeignBind();
    }
}
