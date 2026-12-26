package dev.engine_room.flywheel.backend.engine.compute;

import dev.engine_room.flywheel.api.compute.GpuMemory;
import dev.engine_room.flywheel.backend.util.AtomicBitSet;
import dev.engine_room.flywheel.lib.memory.MemoryBlock;
import org.jspecify.annotations.Nullable;

import java.util.function.LongConsumer;

public final class GpuMemoryImpl implements GpuMemory {
    static final int LOG_2_PAGE_BYTES = 8;

    final int id;
    final int strideBytes;
    final Usage usage;
    /**
     * Rounded up to {@link GpuHeap#UNIT}.
     */
    final int uints;
    /**
     * {@link Usage#HOST}'s copy.
     */
    final @Nullable MemoryBlock host;
    /**
     * Pages of {@link #host} written since the last flush.
     */
    final @Nullable AtomicBitSet changed;
    private final GpuHeap heap;
    private final int address;
    private final int count;
    /**
     * Until the first flush.
     */
    boolean fresh = true;
    boolean deleted;
    /**
     * What {@link GpuHeap#flush} has uploaded since the last {@link ComputeDevice#orderUploads}.
     */
    int uploadPass;
    long uploadStart;
    long uploadEnd;
    @Nullable GpuMemoryImpl sortScratch;

    GpuMemoryImpl(GpuHeap heap, int id, int address, int uints, int strideUints, int count, Usage usage) {
        this.heap = heap;
        this.id = id;
        this.address = address;
        this.uints = uints;
        this.count = count;
        this.usage = usage;
        strideBytes = strideUints * Integer.BYTES;
        if (usage == Usage.HOST) {
            host = MemoryBlock.calloc(uints, Integer.BYTES);
            changed = new AtomicBitSet();
            // Sized for good here: growing it would race with setChanged.
            changed.set(0, pageOf(bytes() - 1) + 1);
        } else {
            host = null;
            changed = null;
        }
    }

    private static int pageOf(long bytes) {
        return (int) (bytes >>> LOG_2_PAGE_BYTES);
    }

    long byteOffset() {
        return (long) address * Integer.BYTES;
    }

    long byteOffset(int index) {
        return byteOffset() + (long) index * strideBytes;
    }

    long bytes() {
        return (long) uints * Integer.BYTES;
    }

    @Override
    public int address() {
        return address;
    }

    @Override
    public int count() {
        return count;
    }

    @Override
    public long ptr(int index) {
        return host.ptr() + (long) index * strideBytes;
    }

    @Override
    public void setChanged(int index, int count) {
        if (count == 0) return;
        long start = (long) index * strideBytes;
        int first = pageOf(start);
        int last = pageOf(start + (long) count * strideBytes - 1);
        if (first == last) changed.set(first);
        else changed.set(first, last + 1);
        heap.hostChanged(this);
    }

    @Override
    public void upload(int index, int count, LongConsumer writer) {
        if (count == 0) return;
        if (usage == Usage.HOST) {
            writer.accept(ptr(index));
            setChanged(index, count);
        } else {
            writer.accept(heap.reserveUpload(this, byteOffset(index), (long) count * strideBytes));
        }
    }

    @Override
    public void delete() {
        heap.free(this);
    }
}
