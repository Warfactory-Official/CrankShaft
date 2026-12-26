package dev.engine_room.flywheel.iris.mixin;

import dev.engine_room.flywheel.backend.vk.VkCaps;
import net.irisshaders.iris.vulkan.VulkanStorageBuffer;
import org.lwjgl.vulkan.VK12;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * Engine compute programs bind the guest's Iris buffers, through descriptor buffers where the device has them.
 */
@Mixin(VulkanStorageBuffer.class)
abstract class VkStorageBufferUsageMixin {
    @ModifyArg(method = "allocate", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/VkBufferCreateInfo;usage(I)Lorg/lwjgl/vulkan/VkBufferCreateInfo;"))
    private static int flywheel$shaderDeviceAddress(int usage) {
        return VkCaps.DESCRIPTOR_BUFFER_NEGOTIATED ? usage | VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT : usage;
    }
}
