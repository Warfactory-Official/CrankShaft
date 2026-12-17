package dev.engine_room.flywheel.iris.mixin;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import dev.engine_room.flywheel.iris.IndirectCommands;
import net.irisshaders.iris.vulkan.VulkanCommandBridge;
import net.irisshaders.iris.vulkan.VulkanWorldCommands;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(VulkanWorldCommands.class)
abstract class VkIndirectCountMixin implements IndirectCommands {
    @Override
    public void flywheel$drawIndexedIndirect(GpuBufferSlice commands, int count, int stride) {
        VK10.vkCmdDrawIndexedIndirect(VulkanCommandBridge.commandBuffer(),
                ((VulkanGpuBuffer) commands.buffer()).vkBuffer(), commands.offset(), count, stride);
    }

    @Override
    public void flywheel$drawIndexedIndirectCount(GpuBufferSlice commands, GpuBufferSlice count, int maximum) {
        VK12.vkCmdDrawIndexedIndirectCount(VulkanCommandBridge.commandBuffer(),
                ((VulkanGpuBuffer) commands.buffer()).vkBuffer(), commands.offset(),
                ((VulkanGpuBuffer) count.buffer()).vkBuffer(), count.offset(), maximum, 20);
    }
}
