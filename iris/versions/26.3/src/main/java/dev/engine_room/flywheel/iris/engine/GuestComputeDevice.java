package dev.engine_room.flywheel.iris.engine;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.engine_room.flywheel.backend.compile.ComputePrograms;
import dev.engine_room.flywheel.backend.compile.GlComputePrograms;
import dev.engine_room.flywheel.backend.compile.IndirectPrograms;
import dev.engine_room.flywheel.backend.compile.VkCompilationTasks;
import dev.engine_room.flywheel.backend.compile.VkComputePrograms;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.compile.component.ComputeSources;
import dev.engine_room.flywheel.backend.engine.compute.ComputeDevice;
import dev.engine_room.flywheel.backend.engine.compute.ComputeScheduler;
import dev.engine_room.flywheel.backend.engine.compute.GpuHeap;
import dev.engine_room.flywheel.backend.engine.indirect.BufferBindings;
import dev.engine_room.flywheel.backend.engine.indirect.InstanceTypeIds;
import dev.engine_room.flywheel.backend.engine.indirect.StagingBuffer;
import dev.engine_room.flywheel.backend.engine.indirect.WrittenRanges;
import dev.engine_room.flywheel.backend.engine.uniform.Uniforms;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.gl.buffer.GlBuffer;
import dev.engine_room.flywheel.backend.gl.buffer.GlBufferType;
import dev.engine_room.flywheel.backend.gl.buffer.GlBufferUsage;
import dev.engine_room.flywheel.backend.gl.shader.GlProgram;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkCmd;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.buffer.VkBuffer;
import dev.engine_room.flywheel.backend.vk.buffer.VkHostRing;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkComputePipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import dev.engine_room.flywheel.iris.compile.GuestPipelines;
import dev.engine_room.flywheel.lib.memory.MemoryBlock;
import dev.engine_room.flywheel.lib.util.ShaderWarmupRegistry;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.irisshaders.iris.Iris;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL45C;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.util.function.LongConsumer;

/**
 * The heap as an Iris storage buffer, which the cull and the pack's programs read by name. The dispatches are the
 * engine's own programs and commands: Iris orders each of its dispatches after the last, and keeps a program that fails
 * to compile until it fails the next pack load.
 */
abstract class GuestComputeDevice extends ComputeDevice {
    protected final InstanceArena arena;
    protected @Nullable GpuBuffer heap;
    protected GpuBufferSlice frameUniforms;
    private boolean motion;

    /**
     * The heap as draws read it last frame, at the same addresses.
     */
    private @Nullable GpuBuffer history;
    private final WrittenRanges written = new WrittenRanges();
    private boolean historyReset;
    // Offset and size.
    private final LongArrayList freshRanges = new LongArrayList();
    private final GpuHeap.RangeConsumer recordDrawn = written::record;
    private final GpuHeap.RangeConsumer copyToHistory = this::copyToHistory;

    private GuestComputeDevice(InstanceArena arena) {
        this.arena = arena;
    }

    /**
     * Null where the engine has no programs: a Vulkan device without dynamic rendering still runs the guest.
     */
    static @Nullable GuestComputeDevice create(InstanceArena arena) {
        if (VkContext.isVulkanHost()) {
            var programs = VkPrograms.get();
            return programs == null ? null : new Vk(arena, programs);
        }
        var programs = IndirectPrograms.get();
        return programs == null ? null : new Gl(arena, programs);
    }

    /**
     * What building the resources left unbuilt, on the program set all packs share. After the pack's own programs:
     * they tell whether it reads motion vectors.
     */
    static void warm() {
        var kernels = GuestPipelines.velocityDemanded() ? new ComputeScheduler.Kernel[]{ComputeScheduler.Kernel.MOTION}
                : new ComputeScheduler.Kernel[0];
        if (VkContext.isVulkanHost()) {
            var programs = VkPrograms.get();
            if (programs == null) return;
            var jobs = programs.compute().warmJobs(kernels);
            if (!jobs.isEmpty()) VkCompilationTasks.run(jobs);
        } else if (IndirectPrograms.get() != null) {
            IndirectPrograms.get().compute().warm(kernels);
            // Uploads: instances may read memory that no program writes.
            if (InstanceTypeIds.readsHeap() || !ShaderWarmupRegistry.computePrograms().isEmpty()) {
                IndirectPrograms.get().getScatterProgram();
            }
        }
    }

    abstract ComputePrograms programs();

    abstract long maxHeapBytes();

    /**
     * Records the uploads so far.
     */
    abstract void flushUploads();

    /**
     * Before {@link dev.engine_room.flywheel.backend.engine.compute.ComputeScheduler#execute}.
     */
    void frameUniforms(GpuBufferSlice uniforms) {
        frameUniforms = uniforms;
    }

    GpuBufferSlice heapSlice() {
        return heap.slice();
    }

    /**
     * The heap of the previous frame, or this frame's while none is kept.
     */
    GpuBufferSlice historySlice() {
        return (history == null ? heap : history).slice();
    }

    @Override
    public final long heapBytes() {
        return heap == null ? 0 : heap.size();
    }

    @Override
    protected void ensureHeap(long bytes) {
        if (heapBytes() >= bytes) return;
        heap = grow(heap, Math.max(bytes, Math.min(heapBytes() * 2, maxHeapBytes())), "flywheel guest compute heap");
    }

    private static GpuBuffer grow(@Nullable GpuBuffer old, long bytes, String name) {
        GpuBuffer next = Iris.getRenderBackend().createStorageBuffer(name, bytes, null);
        if (old != null) {
            RenderSystem.getDevice().createCommandEncoder().copyToBuffer(old.slice(), next.slice(0, old.size()));
            Iris.getRenderBackend().retire(old::close);
        }
        return next;
    }

    @Override
    protected final boolean describesPages() {
        return false;
    }

    @Override
    protected final boolean tracksMotion() {
        return motion;
    }

    @Override
    protected final int movedUnitBytes() {
        return InstanceArena.MOVED_UNIT_BYTES;
    }

    @Override
    protected final int noPastWords() {
        return arena.movedWords();
    }

    @Override
    protected void beginHistory(boolean keep, GpuHeap memories) {
        motion = keep;
        if (!keep || heap == null) {
            releaseHistory();
            written.clear();
            freshRanges.clear();
        } else if (history == null) {
            written.clear();
            history = grow(null, heap.size(), "flywheel guest previous compute heap");
            copyToHistory(0, heap.size());
        } else {
            memories.forEachDrawn(recordDrawn);
            written.copy(copyToHistory);
        }
    }

    private void copyToHistory(long offset, long bytes) {
        RenderSystem.getDevice().createCommandEncoder().copyToBuffer(heap.slice(offset, bytes),
                history.slice(offset, bytes));
    }

    @Override
    protected final void resetHistory() {
        historyReset = true;
    }

    @Override
    protected final void recordHistory(long offset, long bytes, boolean fresh) {
        if (history == null) return;
        if (fresh) {
            freshRanges.add(offset);
            freshRanges.add(bytes);
        } else {
            written.record(offset, bytes);
        }
    }

    @Override
    protected final void orderUploads() {
        flushUploads();
    }

    @Override
    protected void end() {
        flushUploads();
        if (history != null && (historyReset || !freshRanges.isEmpty())) {
            if (history.size() < heap.size()) {
                history = grow(history, heap.size(), "flywheel guest previous compute heap");
            }
            if (historyReset) copyToHistory(0, heap.size());
            else for (int i = 0; i < freshRanges.size(); i += 2) {
                copyToHistory(freshRanges.getLong(i), freshRanges.getLong(i + 1));
            }
            freshRanges.clear();
        }
        historyReset = false;
    }

    private void releaseHistory() {
        if (history != null) Iris.getRenderBackend().retire(history::close);
        history = null;
    }

    @Override
    protected void delete() {
        endReads();
        releaseHistory();
        if (heap != null) Iris.getRenderBackend().retire(heap::close);
    }

    /**
     * Iris and Minecraft bind every block of their programs themselves, so these bindings need no restoring.
     */
    private static final class Gl extends GuestComputeDevice {
        private static final int BARRIER = GL45C.GL_SHADER_STORAGE_BARRIER_BIT | GL45C.GL_COMMAND_BARRIER_BIT;
        // Only batched copies go through it, which own their memory.
        private static final long STAGING_BYTES = 1L << 16;

        private final IndirectPrograms programs;
        private final GlBuffer arguments = new GlBuffer(GlBufferUsage.STREAM_DRAW);
        private final GlBuffer readback = new GlBuffer(GlBufferUsage.STREAM_READ);
        private @Nullable StagingBuffer staging;
        private @Nullable MemoryBlock readbackMemory;
        private boolean uploading;
        private boolean dispatching;

        private Gl(InstanceArena arena, IndirectPrograms programs) {
            super(arena);
            this.programs = programs;
            programs.acquire();
        }

        private static int handle(GpuBuffer buffer) {
            return ((com.mojang.renderpearl.backend.opengl.GlBuffer) buffer).handle();
        }

        @Override
        ComputePrograms programs() {
            return programs.compute();
        }

        @Override
        long maxHeapBytes() {
            return GlCompat.MAX_SHADER_STORAGE_BLOCK_SIZE;
        }

        @Override
        protected void beginHistory(boolean keep, GpuHeap memories) {
            if (staging != null) staging.reclaim();
            super.beginHistory(keep, memories);
        }

        @Override
        protected void clear(long offset, long bytes) {
            flushUploads();
            GL45C.glClearNamedBufferSubData(handle(heap), GL45C.GL_R32UI, offset, bytes, GL45C.GL_RED_INTEGER,
                    GL45C.GL_UNSIGNED_INT, (ByteBuffer) null);
        }

        @Override
        protected void upload(long source, long offset, long bytes) {
            if (staging == null) staging = new StagingBuffer(STAGING_BYTES, programs);
            staging.enqueueBatchedCopy(source, bytes, handle(heap), offset);
            uploading = true;
        }

        @Override
        void flushUploads() {
            if (!uploading) return;
            uploading = false;
            staging.flush();
            GL45C.glMemoryBarrier(BARRIER | GL45C.GL_BUFFER_UPDATE_BARRIER_BIT);
        }

        @Override
        protected void ensureHeap(long bytes) {
            // Enqueued uploads name the buffer that growth replaces.
            if (heapBytes() < bytes) flushUploads();
            super.ensureHeap(bytes);
        }

        @Override
        protected void beginDispatches(long args, int count) {
            flushUploads();
            dispatching = true;
            GlCompat.pushDebugGroup("flywheel:iris/compute");
            arguments.upload(args, (long) count * ARGS_STRIDE);
            // The draws and culls before still read what the dispatches overwrite.
            GL45C.glMemoryBarrier(BARRIER);
            bindStorage(BufferBindings.HEAP_COMPUTE, heap);
            if (arena.buffer() != null) bindStorage(BufferBindings.OBJECTS_COMPUTE, arena.buffer());
            GL45C.glBindBufferRange(GL45C.GL_UNIFORM_BUFFER, Uniforms.FRAME_INDEX, handle(frameUniforms.buffer()),
                    frameUniforms.offset(), frameUniforms.length());
        }

        private static void bindStorage(int binding, GpuBuffer buffer) {
            GL45C.glBindBufferBase(GL45C.GL_SHADER_STORAGE_BUFFER, binding, handle(buffer));
        }

        private void bind(ComputePrograms.Build program, int args) {
            ((GlComputePrograms.Build) program).linked().bind();
            GL45C.glBindBufferRange(GL45C.GL_UNIFORM_BUFFER, ComputeSources.ARGS_BINDING_GL, arguments.handle(),
                    (long) args * ARGS_STRIDE, ComputeSources.ARGS_BYTES);
        }

        @Override
        protected void dispatch(ComputePrograms.Build program, int args, int groupsX, int groupsY, int groupsZ) {
            bind(program, args);
            GL45C.glDispatchCompute(groupsX, groupsY, groupsZ);
        }

        @Override
        protected void dispatchIndirect(ComputePrograms.Build program, int args, long groupsOffset) {
            bind(program, args);
            GlBufferType.DISPATCH_INDIRECT_BUFFER.bind(handle(heap));
            GL45C.glDispatchComputeIndirect(groupsOffset);
        }

        @Override
        protected void publish(ComputePrograms.Build program, int args, int groups) {
            bindStorage(BufferBindings.MOVED_COMPUTE, arena.movedBuffer());
            dispatch(program, args, groups, 1, 1);
        }

        @Override
        protected void barrier(boolean last) {
            GL45C.glMemoryBarrier(last ? BARRIER | GL45C.GL_BUFFER_UPDATE_BARRIER_BIT : BARRIER);
        }

        @Override
        protected void end() {
            if (dispatching) GlCompat.popDebugGroup();
            dispatching = false;
            super.end();
            GlProgram.unbind();
        }

        @Override
        protected void read(long offset, long bytes, LongConsumer consumer) {
            flushUploads();
            if (readbackMemory == null) readbackMemory = MemoryBlock.malloc(bytes);
            else if (readbackMemory.size() < bytes) readbackMemory = readbackMemory.realloc(bytes);
            // NVIDIA (621.47): a buffer that also supplied an indirect dispatch's group counts reads back stale.
            readback.upload(0, bytes);
            GL45C.glCopyNamedBufferSubData(handle(heap), readback.handle(), offset, 0, bytes);
            GL45C.nglGetNamedBufferSubData(readback.handle(), 0, bytes, readbackMemory.ptr());
            consumer.accept(readbackMemory.ptr());
        }

        @Override
        protected void endReads() {
            if (readbackMemory == null) return;
            readback.upload(0, 0);
            readbackMemory.free();
            readbackMemory = null;
        }

        @Override
        protected void delete() {
            super.delete();
            readback.delete();
            arguments.delete();
            if (staging != null) staging.delete();
            programs.release();
        }
    }

    /**
     * Synchronizes through Iris, whose passes, dispatches and buffer copies wait only for accesses it knows of. Iris
     * binds its pipeline and sets anew for every dispatch and pass.
     */
    private static final class Vk extends GuestComputeDevice {
        private static final long COMPUTE_STAGES = KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
                | KHRSynchronization2.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT_KHR;
        private static final long COMPUTE_READS = KHRSynchronization2.VK_ACCESS_2_UNIFORM_READ_BIT_KHR
                | KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR
                | KHRSynchronization2.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT_KHR;
        private static final int COPY_REGIONS = 256;

        private final VkPrograms programs;
        private final VkDescriptorWriter writer = new VkDescriptorWriter();
        private final VkHostRing staging = new VkHostRing(VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT, 1 << 18, 16);
        private final VkHostRing arguments = new VkHostRing(VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, 1 << 16,
                ARGS_STRIDE);
        /**
         * The frame's argument blocks in host memory.
         */
        private long argumentBlocks;
        private final VkBufferCopy.Buffer copies = VkBufferCopy.calloc(COPY_REGIONS);
        private int copyCount;
        private long copySource;
        /**
         * Clears since the last synchronization, disjoint among themselves.
         */
        private boolean clearing;
        private @Nullable VkCommandBuffer commands;
        private @Nullable VkComputePipeline bound;
        /**
         * The whole heap as of the last write.
         */
        private @Nullable VkBuffer snapshot;
        private boolean snapshotCurrent;

        private Vk(InstanceArena arena, VkPrograms programs) {
            super(arena);
            this.programs = programs;
            programs.acquire();
        }

        @Override
        ComputePrograms programs() {
            return programs.compute();
        }

        @Override
        long maxHeapBytes() {
            return VkCaps.MAX_STORAGE_BUFFER_RANGE;
        }

        @Override
        protected void clear(long offset, long bytes) {
            flushUploads();
            if (!clearing) {
                Iris.getRenderBackend().sync(KHRSynchronization2.VK_PIPELINE_STAGE_2_CLEAR_BIT_KHR, 0,
                        KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR);
                clearing = true;
            }
            VK10.vkCmdFillBuffer(VkContext.encoder().commandBuffer(), VkContext.buffer(heap), offset, bytes, 0);
            snapshotCurrent = false;
        }

        @Override
        protected void upload(long source, long offset, long bytes) {
            MemoryUtil.memCopy(source, staging.allocate(bytes), bytes);
            if (copyCount > 0 && (copySource != staging.buffer() || copyCount == COPY_REGIONS)) flushUploads();
            copySource = staging.buffer();
            copies.get(copyCount++).set(staging.offset(), offset, bytes);
            snapshotCurrent = false;
        }

        @Override
        void flushUploads() {
            if (copyCount == 0) return;
            clearing = false;
            Iris.getRenderBackend().sync(KHRSynchronization2.VK_PIPELINE_STAGE_2_COPY_BIT_KHR,
                    KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR,
                    KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR);
            copies.limit(copyCount);
            VK10.vkCmdCopyBuffer(VkContext.encoder().commandBuffer(), copySource, VkContext.buffer(heap), copies);
            copies.clear();
            copyCount = 0;
        }

        private static void syncDispatches() {
            Iris.getRenderBackend().sync(COMPUTE_STAGES, COMPUTE_READS,
                    KHRSynchronization2.VK_ACCESS_2_SHADER_WRITE_BIT_KHR);
        }

        @Override
        protected void beginDispatches(long args, int count) {
            flushUploads();
            clearing = false;
            argumentBlocks = args;
            commands = VkContext.beginCommands();
            VkContext.pushLabel(commands, "flywheel:iris/compute");
            syncDispatches();
            bound = null;
            snapshotCurrent = false;
        }

        private void bind(ComputePrograms.Build program, int args) {
            var pipeline = ((VkComputePrograms.Build) program).pipeline();
            if (pipeline != bound) {
                VK10.vkCmdBindPipeline(commands, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.handle());
                bound = pipeline;
            }
            storage(BufferBindings.HEAP_COMPUTE, heap);
            if (arena.buffer() != null) storage(BufferBindings.OBJECTS_COMPUTE, arena.buffer());
            // One by one: a uniform buffer may be as small as 16 KiB.
            MemoryUtil.memCopy(argumentBlocks + (long) args * ARGS_STRIDE,
                    arguments.allocate(ComputeSources.ARGS_BYTES), ComputeSources.ARGS_BYTES);
            writer.uniform(VkShaderTransform.FRAME_UBO, frameUniforms)
                  .uniform(VkShaderTransform.COMPUTE_ARGS_UBO, arguments.buffer(), arguments.offset(),
                          ComputeSources.ARGS_BYTES);
        }

        private void storage(int binding, GpuBuffer buffer) {
            writer.storage(binding, VkContext.buffer(buffer), 0, buffer.size());
        }

        private void flushDescriptors() {
            writer.flush(commands, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, bound.layout());
        }

        @Override
        protected void dispatch(ComputePrograms.Build program, int args, int groupsX, int groupsY, int groupsZ) {
            bind(program, args);
            flushDescriptors();
            VK10.vkCmdDispatch(commands, groupsX, groupsY, groupsZ);
        }

        @Override
        protected void dispatchIndirect(ComputePrograms.Build program, int args, long groupsOffset) {
            bind(program, args);
            flushDescriptors();
            VK10.vkCmdDispatchIndirect(commands, VkContext.buffer(heap), groupsOffset);
        }

        @Override
        protected void publish(ComputePrograms.Build program, int args, int groups) {
            bind(program, args);
            storage(BufferBindings.MOVED_COMPUTE, arena.movedBuffer());
            flushDescriptors();
            VK10.vkCmdDispatch(commands, groups, 1, 1);
        }

        @Override
        protected void barrier(boolean last) {
            // Everything after the last step synchronizes with Iris itself.
            if (!last) syncDispatches();
        }

        @Override
        protected void end() {
            if (commands != null) {
                VkContext.popLabel(commands);
                VkContext.submitCommands(commands);
                commands = null;
            }
            clearing = false;
            super.end();
        }

        @Override
        protected void read(long offset, long bytes, LongConsumer consumer) {
            flushUploads();
            if (!snapshotCurrent) {
                if (snapshot == null) snapshot = new VkBuffer(VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, heap.size());
                else snapshot.ensureCapacityDiscard(heap.size());
                Iris.getRenderBackend().sync(KHRSynchronization2.VK_PIPELINE_STAGE_2_COPY_BIT_KHR,
                        KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR, 0);
                var cmd = VkContext.encoder().commandBuffer();
                try (var stack = MemoryStack.stackPush()) {
                    var region = VkBufferCopy.calloc(1, stack);
                    region.get(0).set(0, 0, heap.size());
                    VK10.vkCmdCopyBuffer(cmd, VkContext.buffer(heap), snapshot.vkBuffer(), region);
                }
                VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_HOST_BIT,
                        VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_HOST_READ_BIT);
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
            super.delete();
            staging.delete();
            arguments.delete();
            copies.free();
            programs.release();
        }
    }
}
