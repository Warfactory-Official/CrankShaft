package dev.engine_room.flywheel.backend.engine.compute;

import dev.engine_room.flywheel.backend.compile.ComputePrograms;
import dev.engine_room.flywheel.backend.compile.GlComputePrograms;
import dev.engine_room.flywheel.backend.compile.component.ComputeSources;
import dev.engine_room.flywheel.backend.engine.indirect.BufferBindings;
import dev.engine_room.flywheel.backend.engine.indirect.ObjectStorage;
import dev.engine_room.flywheel.backend.engine.indirect.ResizableStorageBuffer;
import dev.engine_room.flywheel.backend.engine.indirect.StagingBuffer;
import dev.engine_room.flywheel.backend.engine.indirect.WrittenRanges;
import dev.engine_room.flywheel.backend.engine.uniform.FrameUniforms;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.gl.buffer.GlBuffer;
import dev.engine_room.flywheel.backend.gl.buffer.GlBufferType;
import dev.engine_room.flywheel.backend.gl.buffer.GlBufferUsage;
import dev.engine_room.flywheel.lib.memory.MemoryBlock;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import org.jspecify.annotations.Nullable;

import java.nio.ByteBuffer;
import java.util.function.LongConsumer;

import static org.lwjgl.opengl.GL45C.*;

/**
 * Uploads through the draw manager's staging buffer, which it flushes between {@link ComputeScheduler#upload} and
 * {@link ComputeScheduler#execute}.
 */
public final class GlComputeDevice extends ComputeDevice {
    private static final int LAST_BARRIER = GL_SHADER_STORAGE_BARRIER_BIT | GL_COMMAND_BARRIER_BIT
            | GL_BUFFER_UPDATE_BARRIER_BIT;

    private final StagingBuffer staging;
    private final ObjectStorage objects;
    private final GlBuffer arguments = new GlBuffer(GlBufferUsage.STREAM_DRAW);
    private @Nullable ResizableStorageBuffer heap;
    private boolean uploading;
    private boolean dispatching;
    private int movedInstances;
    private int noPastWords;
    private final GlBuffer readback = new GlBuffer(GlBufferUsage.STREAM_READ);
    private @Nullable MemoryBlock readbackMemory;

    /**
     * The heap as draws read it last frame, at the same addresses.
     */
    private @Nullable ResizableStorageBuffer history;
    private final WrittenRanges written = new WrittenRanges();
    private boolean historyReset;
    // Offset and size.
    private final LongArrayList freshRanges = new LongArrayList();
    private final GpuHeap.RangeConsumer recordDrawn = written::record;

    public GlComputeDevice(StagingBuffer staging, ObjectStorage objects) {
        this.staging = staging;
        this.objects = objects;
    }

    /**
     * 0 before there is a heap.
     */
    public int heapHandle() {
        return heap == null ? 0 : heap.handle();
    }

    /**
     * The heap of the previous frame, or this frame's while none is kept.
     */
    public int historyHandle() {
        return history == null ? heapHandle() : history.handle();
    }

    /**
     * @param buffer      where {@link #publish} marks the slots shown both last frame and this one, 0 for nowhere
     * @param noPastWords how many words later it marks those shown only this frame
     */
    public void movedInstances(int buffer, int noPastWords) {
        movedInstances = buffer;
        this.noPastWords = noPastWords;
    }

    @Override
    protected int noPastWords() {
        return noPastWords;
    }

    @Override
    public long heapBytes() {
        return heap == null ? 0 : heap.capacity();
    }

    @Override
    protected void ensureHeap(long bytes) {
        if (heap == null) heap = new ResizableStorageBuffer();
        if (heap.capacity() < bytes) {
            heap.ensureCapacity(Math.max(bytes, Math.min(heap.capacity() * 2, GlCompat.MAX_SHADER_STORAGE_BLOCK_SIZE)));
        }
    }

    @Override
    protected void clear(long offset, long bytes) {
        glClearNamedBufferSubData(heap.handle(), GL_R32UI, offset, bytes, GL_RED_INTEGER, GL_UNSIGNED_INT,
                (ByteBuffer) null);
    }

    @Override
    protected void upload(long source, long offset, long bytes) {
        staging.enqueueBatchedCopy(source, bytes, heap.handle(), offset);
        uploading = true;
    }

    @Override
    protected void orderUploads() {
        staging.flush();
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT | GL_BUFFER_UPDATE_BARRIER_BIT);
        uploading = false;
    }

    @Override
    protected boolean tracksMotion() {
        return movedInstances != 0;
    }

    @Override
    protected void beginHistory(boolean keep, GpuHeap memories) {
        if (!keep || heap == null) {
            if (history != null) {
                history.delete();
                history = null;
            }
            written.clear();
            freshRanges.clear();
            return;
        }
        if (history == null) {
            history = new ResizableStorageBuffer();
            history.ensureCapacity(heap.capacity());
            written.clear();
            glCopyNamedBufferSubData(heap.handle(), history.handle(), 0, 0, heap.capacity());
        } else {
            memories.forEachDrawn(recordDrawn);
            written.copy(heap.handle(), history.handle());
        }
    }

    @Override
    protected void resetHistory() {
        historyReset = true;
    }

    @Override
    protected void recordHistory(long offset, long bytes, boolean fresh) {
        if (history == null) return;
        if (fresh) {
            freshRanges.add(offset);
            freshRanges.add(bytes);
        } else {
            written.record(offset, bytes);
        }
    }

    @Override
    protected void beginDispatches(long args, int count) {
        dispatching = true;
        GlCompat.pushDebugGroup("flywheel:gl/compute");
        FrameUniforms.bind();
        arguments.upload(args, (long) count * ARGS_STRIDE);
        bindStorage(BufferBindings.HEAP_COMPUTE, heap.handle());
        bindStorage(BufferBindings.OBJECTS_COMPUTE, objects.objectBuffer.handle());
    }

    private static void bindStorage(int binding, int buffer) {
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, binding, buffer);
    }

    private void bind(ComputePrograms.Build program, int args) {
        ((GlComputePrograms.Build) program).linked().bind();
        glBindBufferRange(GL_UNIFORM_BUFFER, ComputeSources.ARGS_BINDING_GL, arguments.handle(),
                (long) args * ARGS_STRIDE, ComputeSources.ARGS_BYTES);
    }

    @Override
    protected void dispatch(ComputePrograms.Build program, int args, int groupsX, int groupsY, int groupsZ) {
        bind(program, args);
        glDispatchCompute(groupsX, groupsY, groupsZ);
    }

    @Override
    protected void dispatchIndirect(ComputePrograms.Build program, int args, long groupsOffset) {
        bind(program, args);
        GlBufferType.DISPATCH_INDIRECT_BUFFER.bind(heap.handle());
        glDispatchComputeIndirect(groupsOffset);
    }

    @Override
    protected void publish(ComputePrograms.Build program, int args, int groups) {
        bindStorage(BufferBindings.OBJECTS_COMPUTE, objects.frameDescriptorBuffer.handle());
        if (movedInstances != 0) bindStorage(BufferBindings.MOVED_COMPUTE, movedInstances);
        dispatch(program, args, groups, 1, 1);
    }

    @Override
    protected void barrier(boolean last) {
        glMemoryBarrier(last ? LAST_BARRIER : GL_SHADER_STORAGE_BARRIER_BIT | GL_COMMAND_BARRIER_BIT);
    }

    @Override
    protected void end() {
        if (dispatching) GlCompat.popDebugGroup();
        dispatching = false;
        uploading = false;
        if (history != null) updateHistory();
        historyReset = false;
    }

    private void updateHistory() {
        if (freshRanges.isEmpty() && !historyReset) return;
        if (history.capacity() < heap.capacity()) history.ensureCapacity(heap.capacity());
        if (historyReset) glCopyNamedBufferSubData(heap.handle(), history.handle(), 0, 0, heap.capacity());
        else for (int i = 0; i < freshRanges.size(); i += 2) {
            long offset = freshRanges.getLong(i);
            glCopyNamedBufferSubData(heap.handle(), history.handle(), offset, offset, freshRanges.getLong(i + 1));
        }
        freshRanges.clear();
    }

    @Override
    protected void read(long offset, long bytes, LongConsumer consumer) {
        if (uploading) orderUploads();
        if (readbackMemory == null) readbackMemory = MemoryBlock.malloc(bytes);
        else if (readbackMemory.size() < bytes) readbackMemory = readbackMemory.realloc(bytes);
        // NVIDIA (621.47): reading a buffer that also supplied an indirect dispatch's group counts returns its contents
        // from before that dispatch, whatever the barrier. Copies are right.
        readback.upload(0, bytes);
        glCopyNamedBufferSubData(heap.handle(), readback.handle(), offset, 0, bytes);
        nglGetNamedBufferSubData(readback.handle(), 0, bytes, readbackMemory.ptr());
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
        endReads();
        readback.delete();
        arguments.delete();
        if (heap != null) heap.delete();
        if (history != null) history.delete();
    }
}
