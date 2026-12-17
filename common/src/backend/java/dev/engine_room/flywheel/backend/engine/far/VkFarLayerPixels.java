package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.engine_room.flywheel.backend.compile.VkAsyncBuilds;
import dev.engine_room.flywheel.backend.engine.BindlessSlots;
import dev.engine_room.flywheel.backend.vk.VkCmd;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkComputePipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderCompiler;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.ArrayList;
import java.util.List;

/**
 * Vulkan implementation of the grouping service: its kernels record into Minecraft's command stream between the
 * capture that wrote the hits and the host pass that draws the commands. Render thread, outside any pass.
 */
final class VkFarLayerPixels extends FarLayerPixels {
    private static final int SHADER_ACCESS = VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT;
    private final VkAsyncBuilds.Build<VkComputePipeline> count = kernel("count", COUNT, HIT_BINDING, 0);
    private final VkAsyncBuilds.Build<VkComputePipeline> prefix = kernel("prefix", PREFIX, 0, 2);
    private final VkAsyncBuilds.Build<VkComputePipeline> scatter = kernel("scatter", SCATTER, HIT_BINDING, 0, 2,
            MAPPING_BINDING);
    private final VkServiceBuffer commands = new VkServiceBuffer();
    private final VkServiceBuffer mapping = new VkServiceBuffer();
    private final VkServiceBuffer cursors = new VkServiceBuffer();
    private final VkDescriptorWriter writer = new VkDescriptorWriter();
    private int materials;

    private static VkAsyncBuilds.Build<VkComputePipeline> kernel(String name, String source, int... storage) {
        String glsl = "#version 450\n" + source;
        return VkAsyncBuilds.request(() -> {
            List<VkDescriptorLayout.Binding> bindings = new ArrayList<>();
            for (int binding : storage) {
                bindings.add(new VkDescriptorLayout.Binding(binding, VkDescriptorLayout.TYPE_STORAGE_BUFFER,
                        VkDescriptorLayout.STAGE_COMPUTE));
            }
            var layout = new VkDescriptorLayout(bindings, 0, 0);
            return new VkComputePipeline(layout, VkShaderCompiler.compileModule("far_layer_" + name, glsl,
                    VkShaderCompiler.KIND_COMPUTE));
        }, VkComputePipeline::delete);
    }

    @Override
    public boolean ready() {
        return count.result() != null && prefix.result() != null && scatter.result() != null;
    }

    @Override
    public void prepare(GpuBuffer hits, int maximumHits) {
        materials = BindlessSlots.count();
        // Exact ranges of at least one slot: the prefix pass walks every command the binding holds.
        long commandBytes = Math.max(materials, 1) * (long) COMMAND_BYTES;
        long cursorBytes = Math.max(materials, 1) * (long) Integer.BYTES;
        long mappingBytes = Math.max(maximumHits, 1) * (long) Integer.BYTES;
        mapping.ensure(mappingBytes);
        commands.ensure(commandBytes);
        cursors.ensure(cursorBytes);
        long hitBuffer = VkContext.buffer(hits);
        int groups = (maximumHits + 255) / 256;
        var cmd = VkContext.beginCommands();
        // The capture's hits, and the previous window's host draws of these buffers.
        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT | VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_MEMORY_WRITE_BIT | VK10.VK_ACCESS_MEMORY_READ_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT | SHADER_ACCESS);
        VK10.vkCmdFillBuffer(cmd, commands.vk(), 0, commandBytes, 0);
        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT, SHADER_ACCESS);
        dispatch(cmd, count.result(), groups, writer.storage(HIT_BINDING, hitBuffer, 0, hits.size())
                                                    .storage(0, commands.vk(), 0, commandBytes));
        dispatch(cmd, prefix.result(), 1, writer.storage(0, commands.vk(), 0, commandBytes)
                                                .storage(2, cursors.vk(), 0, cursorBytes));
        dispatch(cmd, scatter.result(), groups, writer.storage(HIT_BINDING, hitBuffer, 0, hits.size())
                                                      .storage(0, commands.vk(), 0, commandBytes)
                                                      .storage(2, cursors.vk(), 0, cursorBytes)
                                                      .storage(MAPPING_BINDING, mapping.vk(), 0, mappingBytes));
        VkCmd.publish(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT);
        VkContext.submitCommands(cmd);
    }

    // Each kernel waits for the one before.
    private static void dispatch(VkCommandBuffer cmd, VkComputePipeline kernel, int groups, VkDescriptorWriter bound) {
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, kernel.handle());
        bound.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, kernel.layout());
        VK10.vkCmdDispatch(cmd, groups, 1, 1);
        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT, SHADER_ACCESS);
    }

    @Override
    public GpuBuffer commands() {
        return commands.gpuBuffer();
    }

    @Override
    public GpuBuffer mapping() {
        return mapping.gpuBuffer();
    }

    @Override
    public int materials() {
        return materials;
    }

    @Override
    public void close() {
        for (var kernel : List.of(count, prefix, scatter)) VkAsyncBuilds.TRACKER.release(kernel);
        commands.delete();
        mapping.delete();
        cursors.delete();
    }
}
