package dev.engine_room.flywheel.iris.experimental.mixin;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import dev.engine_room.flywheel.backend.vk.descriptor.VkBindlessTable;
import dev.engine_room.flywheel.iris.experimental.IndirectCommands;
import dev.engine_room.flywheel.iris.experimental.TextureTableCommands;
import net.irisshaders.iris.vulkan.VulkanCommandBridge;
import net.irisshaders.iris.vulkan.VulkanGraphicsShader;
import net.irisshaders.iris.vulkan.VulkanWorldCommands;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(VulkanWorldCommands.class)
abstract class ExperimentalVkIndirectCountMixin implements IndirectCommands, TextureTableCommands {
    @Shadow
    @Final
    private boolean owned;
    @Shadow
    private VulkanGraphicsShader.Pipeline pipeline;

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

    @Override
    public void flywheel$bindTextureTable(int set) {
        var shader = (ExperimentalVkShaderPipelineAccessor) pipeline;
        // bindPipeline resolved the variant this pass binds.
        var bound = owned ? shader.flywheel$pipeline() : shader.flywheel$minecraftPipeline();
        VkBindlessTable.bind(VulkanCommandBridge.commandBuffer(), bound.layout(), set);
    }
}
