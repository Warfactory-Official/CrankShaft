package dev.engine_room.flywheel.backend.engine.compute;

import dev.engine_room.flywheel.backend.compile.ComputePrograms;
import dev.engine_room.flywheel.backend.compile.VkComputePrograms;
import dev.engine_room.flywheel.backend.compile.component.ComputeSources;
import dev.engine_room.flywheel.backend.engine.indirect.BufferBindings;
import dev.engine_room.flywheel.backend.engine.uniform.Uniforms;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkCmd;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.buffer.VkBuffer;
import dev.engine_room.flywheel.backend.vk.buffer.VkHostRing;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkComputePipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTMeshShader;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.function.LongConsumer;

import static org.lwjgl.vulkan.VK12.*;

/**
 * One device-local heap, shared by the frames in flight: barriers order this frame's writes after the reads of the
 * frames before it. The frame's commands start with its first clear, upload or dispatch.
 */
public final class VkComputeDevice extends ComputeDevice {
    private static final int HEAP_USAGE = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT
            | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
    private static final int COPY_REGIONS = 256;

    private final VkDescriptorWriter writer = new VkDescriptorWriter();
    private final VkHostRing staging = new VkHostRing(VK_BUFFER_USAGE_TRANSFER_SRC_BIT, 1 << 18, 16);
    private final VkHostRing arguments = new VkHostRing(VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, 1 << 16, ARGS_STRIDE);
    private final VkBufferCopy.Buffer copies = VkBufferCopy.calloc(COPY_REGIONS);
    /**
     * Every stage reading the heap or instances in a draw or cull.
     */
    private final int drawStages = VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_VERTEX_SHADER_BIT
            | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | (VkCaps.MESH_SHADER_NEGOTIATED
            ? EXTMeshShader.VK_PIPELINE_STAGE_TASK_SHADER_BIT_EXT | EXTMeshShader.VK_PIPELINE_STAGE_MESH_SHADER_BIT_EXT
            : 0);
    private @Nullable VkBuffer heap;
    private @Nullable VkCommandBuffer commands;
    private int copyCount;
    private long copySource;
    /**
     * Clears or copies no barrier follows yet.
     */
    private boolean transfers;
    /**
     * Clears no barrier follows yet, which copies overwrite.
     */
    private boolean clears;
    private @Nullable VkComputePipeline bound;
    /**
     * The frame's argument blocks in host memory.
     */
    private long argumentBlocks;
    /**
     * The whole heap as of the last command.
     */
    private @Nullable VkBuffer snapshot;
    private boolean snapshotCurrent;

    private VkBuffer objects;
    private VkBuffer descriptors;
    private VkBuffer uniforms;

    /**
     * The frame's buffers.
     */
    public void frame(VkBuffer objects, VkBuffer descriptors, VkBuffer uniforms) {
        this.objects = objects;
        this.descriptors = descriptors;
        this.uniforms = uniforms;
    }

    /**
     * Null before there is a heap.
     */
    public @Nullable VkBuffer heap() {
        return heap;
    }

    private VkCommandBuffer commands() {
        if (commands == null) {
            commands = VkContext.beginCommands();
            VkContext.pushLabel(commands, "flywheel:vk/compute");
            VkCmd.memoryBarrier(commands, drawStages | VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT
                            | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_READ_BIT
                            | VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
            snapshotCurrent = false;
        }
        return commands;
    }

    private void orderTransfers() {
        if (!transfers) return;
        transfers = clears = false;
        VkCmd.memoryBarrier(commands(), VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
    }

    @Override
    public long heapBytes() {
        return heap == null ? 0 : heap.sizeBytes();
    }

    @Override
    protected void ensureHeap(long bytes) {
        if (heap == null) {
            heap = new VkBuffer(HEAP_USAGE, bytes, true);
            return;
        }
        long old = heap.vkBuffer();
        long oldBytes = heap.sizeBytes();
        if (oldBytes >= bytes) return;
        var cmd = commands();
        orderTransfers();
        heap.ensureCapacityDiscard(bytes);
        try (var stack = MemoryStack.stackPush()) {
            var region = VkBufferCopy.calloc(1, stack);
            region.get(0).set(0, 0, oldBytes);
            vkCmdCopyBuffer(cmd, old, heap.vkBuffer(), region);
        }
        transfers = true;
        orderTransfers();
    }

    @Override
    protected void clear(long offset, long bytes) {
        vkCmdFillBuffer(commands(), heap.vkBuffer(), offset, bytes, 0);
        transfers = clears = true;
    }

    @Override
    protected void upload(long source, long offset, long bytes) {
        long target = staging.allocate(bytes);
        MemoryUtil.memCopy(source, target, bytes);
        if (copyCount > 0 && (copySource != staging.buffer() || copyCount == COPY_REGIONS)) flushCopies();
        copySource = staging.buffer();
        copies.get(copyCount++).set(staging.offset(), offset, bytes);
    }

    private void flushCopies() {
        if (copyCount == 0) return;
        if (clears) orderTransfers();
        copies.limit(copyCount);
        vkCmdCopyBuffer(commands(), copySource, heap.vkBuffer(), copies);
        copies.clear();
        copyCount = 0;
        transfers = true;
    }

    @Override
    protected void orderUploads() {
        flushCopies();
        orderTransfers();
    }

    private void endTransfers() {
        flushCopies();
        if (!transfers) return;
        transfers = clears = false;
        VkCmd.memoryBarrier(commands(), VK_PIPELINE_STAGE_TRANSFER_BIT, drawStages, VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
    }

    @Override
    protected void beginDispatches(long args, int count) {
        commands();
        endTransfers();
        argumentBlocks = args;
        bound = null;
    }

    private void bind(ComputePrograms.Build program, int args, VkBuffer storage) {
        var pipeline = ((VkComputePrograms.Build) program).pipeline();
        if (pipeline != bound) {
            vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.handle());
            bound = pipeline;
        }
        // One by one: a uniform buffer may be as small as 16 KiB.
        MemoryUtil.memCopy(argumentBlocks + (long) args * ARGS_STRIDE, arguments.allocate(ComputeSources.ARGS_BYTES),
                ComputeSources.ARGS_BYTES);
        writer.storage(BufferBindings.HEAP_COMPUTE, heap)
              .storage(BufferBindings.OBJECTS_COMPUTE, storage)
              .uniform(VkShaderTransform.COMPUTE_ARGS_UBO, arguments.buffer(), arguments.offset(),
                      ComputeSources.ARGS_BYTES);
        Uniforms.bind(writer, VkShaderTransform.FRAME_UBO, uniforms.vkBuffer());
        writer.flush(commands, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.layout());
    }

    @Override
    protected void dispatch(ComputePrograms.Build program, int args, int groupsX, int groupsY, int groupsZ) {
        bind(program, args, objects);
        vkCmdDispatch(commands, groupsX, groupsY, groupsZ);
    }

    @Override
    protected void dispatchIndirect(ComputePrograms.Build program, int args, long groupsOffset) {
        bind(program, args, objects);
        vkCmdDispatchIndirect(commands, heap.vkBuffer(), groupsOffset);
    }

    @Override
    protected void publish(ComputePrograms.Build program, int args, int groups) {
        bind(program, args, descriptors);
        vkCmdDispatch(commands, groups, 1, 1);
    }

    @Override
    protected void barrier(boolean last) {
        int stages = VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT;
        int access = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_INDIRECT_COMMAND_READ_BIT;
        if (last) {
            stages |= drawStages | VK_PIPELINE_STAGE_TRANSFER_BIT;
            access |= VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT;
        }
        VkCmd.memoryBarrier(commands, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, stages, VK_ACCESS_SHADER_WRITE_BIT, access);
    }

    @Override
    protected void end() {
        endTransfers();
        if (commands == null) return;
        VkContext.popLabel(commands);
        VkContext.submitCommands(commands);
        commands = null;
    }

    @Override
    protected void read(long offset, long bytes, LongConsumer consumer) {
        end();
        if (!snapshotCurrent) {
            if (snapshot == null) snapshot = new VkBuffer(VK_BUFFER_USAGE_TRANSFER_DST_BIT, heap.sizeBytes());
            else snapshot.ensureCapacityDiscard(heap.sizeBytes());
            var cmd = VkContext.beginCommands();
            VkCmd.memoryBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_ACCESS_TRANSFER_READ_BIT);
            try (var stack = MemoryStack.stackPush()) {
                var region = VkBufferCopy.calloc(1, stack);
                region.get(0).set(0, 0, heap.sizeBytes());
                vkCmdCopyBuffer(cmd, heap.vkBuffer(), snapshot.vkBuffer(), region);
            }
            VkCmd.memoryBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
            VkContext.submitCommands(cmd);
            VkContext.encoder().submit();
            VkContext.device().graphicsQueue().waitIdle();
            snapshotCurrent = true;
        }
        consumer.accept(snapshot.mappedAddress() + offset);
    }

    @Override
    protected void endReads() {
        if (snapshot != null) snapshot.delete();
        snapshot = null;
        snapshotCurrent = false;
    }

    @Override
    protected void delete() {
        endReads();
        staging.delete();
        arguments.delete();
        copies.free();
        if (heap != null) heap.delete();
    }
}
