package dev.engine_room.flywheel.backend.engine.compute;

import dev.engine_room.flywheel.api.compute.GpuMemory;
import dev.engine_room.flywheel.backend.engine.far.FarRanges;
import dev.engine_room.flywheel.backend.util.AtomicBitSet;
import dev.engine_room.flywheel.lib.memory.MemoryBlock;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.util.Mth;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * The allocator over {@code flw_heap} and everything written to it from the CPU.
 *
 * <p>Any thread allocates, writes and frees until the frame's visual updates have joined; the render thread then
 * {@link #flush}es. Deleted memory keeps its address and contents through that flush, because dispatches recorded
 * before the deletion still use it. The GPU executes a frame's uploads after the previous frame's dispatches and draws,
 * so the address is free for reuse from then on.</p>
 */
public final class GpuHeap {
    /**
     * Allocation granularity in uints. The first unit is reserved: address 0 means no memory.
     */
    static final int UNIT = 4;
    private static final long INITIAL_BYTES = 1L << 16;
    private static final long UPLOAD_CHUNK_BYTES = 1L << 16;

    private final ComputeDevice device;
    private final FarRanges units = new FarRanges();
    private final List<@Nullable GpuMemoryImpl> memories = new ArrayList<>();
    private final IntArrayList freeIds = new IntArrayList();
    /**
     * Host memories with changed pages, by id.
     */
    private final AtomicBitSet changed = new AtomicBitSet();
    private final List<GpuMemoryImpl> fresh = new ArrayList<>();
    private final List<GpuMemoryImpl> deleted = new ArrayList<>();

    // Reserved ranges keep their address until the flush, so writers fill them outside the lock.
    private final List<MemoryBlock> uploadChunks = new ArrayList<>();
    private int uploadChunk;
    private long uploadChunkUsed;
    private final List<GpuMemoryImpl> uploadTargets = new ArrayList<>();
    // Source, heap offset and size in bytes of each.
    private final LongArrayList uploads = new LongArrayList();
    private int uploadPass;

    GpuHeap(ComputeDevice device) {
        this.device = device;
        units.allocate(1);
    }

    /**
     * The size of the GPU buffer, 0 before there is one.
     */
    public long byteCapacity() {
        return device.heapBytes();
    }

    synchronized boolean used() {
        return units.size() > 1;
    }

    synchronized GpuMemoryImpl allocate(int strideUints, int count, GpuMemory.Usage usage) {
        int size = Math.max(1, Mth.positiveCeilDiv(Math.multiplyExact(strideUints, count), UNIT));
        int address = Math.multiplyExact(units.allocate(size), UNIT);
        int id;
        if (freeIds.isEmpty()) {
            id = memories.size();
            memories.add(null);
        } else {
            id = freeIds.removeInt(freeIds.size() - 1);
        }
        var memory = new GpuMemoryImpl(this, id, address, size * UNIT, strideUints, count, usage);
        memories.set(id, memory);
        fresh.add(memory);
        if (usage == GpuMemory.Usage.HOST) changed.set(id);
        return memory;
    }

    synchronized void free(GpuMemoryImpl memory) {
        if (memory.deleted) return;
        memory.deleted = true;
        deleted.add(memory);
        if (memory.sortScratch != null) free(memory.sortScratch);
    }

    void hostChanged(GpuMemoryImpl memory) {
        changed.set(memory.id);
    }

    /**
     * @return where to write the {@code bytes} the next flush copies to {@code offset}
     */
    synchronized long reserveUpload(GpuMemoryImpl memory, long offset, long bytes) {
        while (uploadChunk < uploadChunks.size() && uploadChunks.get(uploadChunk).size() - uploadChunkUsed < bytes) {
            uploadChunk++;
            uploadChunkUsed = 0;
        }
        if (uploadChunk == uploadChunks.size()) {
            uploadChunks.add(MemoryBlock.malloc(Math.max(UPLOAD_CHUNK_BYTES, bytes)));
        }
        long source = uploadChunks.get(uploadChunk).ptr() + uploadChunkUsed;
        uploadChunkUsed += bytes + 15 & ~15;
        uploadTargets.add(memory);
        uploads.add(source);
        uploads.add(offset);
        uploads.add(bytes);
        return source;
    }

    /**
     * Whether there is anything to {@link #flush}.
     */
    synchronized boolean pending() {
        return !fresh.isEmpty() || !uploadTargets.isEmpty() || !changed.isEmpty() || !deleted.isEmpty();
    }

    /**
     * Records everything written since the last flush, then releases the memory deleted since.
     */
    synchronized void flush() {
        boolean created = device.heapBytes() == 0;
        device.ensureHeap(Math.max(INITIAL_BYTES, (long) units.size() * UNIT * Integer.BYTES));
        if (created) device.clear(0, UNIT * Integer.BYTES);
        for (int i = 0; i < fresh.size(); i++) {
            var memory = fresh.get(i);
            if (memory.usage != GpuMemory.Usage.HOST) device.clear(memory.byteOffset(), memory.bytes());
            if (memory.usage != GpuMemory.Usage.DEVICE) {
                device.recordHistory(memory.byteOffset(), memory.bytes(), true);
            }
        }
        flushUploads();
        for (int id = changed.nextSetBit(0); id >= 0; id = changed.nextSetBit(id + 1)) {
            flushHost(memories.get(id));
        }
        changed.clear();
        for (int i = 0; i < fresh.size(); i++) fresh.get(i).fresh = false;
        fresh.clear();
        for (int i = 0; i < deleted.size(); i++) {
            var memory = deleted.get(i);
            memories.set(memory.id, null);
            freeIds.add(memory.id);
            units.free(memory.address() / UNIT, memory.uints / UNIT);
            if (memory.host != null) memory.host.free();
        }
        deleted.clear();
    }

    private void flushUploads() {
        uploadPass++;
        for (int i = 0; i < uploadTargets.size(); i++) {
            var memory = uploadTargets.get(i);
            long source = uploads.getLong(i * 3);
            long offset = uploads.getLong(i * 3 + 1);
            long bytes = uploads.getLong(i * 3 + 2);
            if (memory.uploadPass == uploadPass && offset < memory.uploadEnd && offset + bytes > memory.uploadStart) {
                device.orderUploads();
                uploadPass++;
            }
            if (memory.uploadPass == uploadPass) {
                memory.uploadStart = Math.min(memory.uploadStart, offset);
                memory.uploadEnd = Math.max(memory.uploadEnd, offset + bytes);
            } else {
                memory.uploadPass = uploadPass;
                memory.uploadStart = offset;
                memory.uploadEnd = offset + bytes;
            }
            device.upload(source, offset, bytes);
        }
        uploadTargets.clear();
        uploads.clear();
        uploadChunk = 0;
        uploadChunkUsed = 0;
    }

    private void flushHost(GpuMemoryImpl memory) {
        var pages = memory.changed;
        for (int page = pages.nextSetBit(0); page >= 0; ) {
            int end = pages.nextClearBit(page);
            long start = (long) page << GpuMemoryImpl.LOG_2_PAGE_BYTES;
            long bytes = Math.min((long) end << GpuMemoryImpl.LOG_2_PAGE_BYTES, memory.bytes()) - start;
            device.upload(memory.host.ptr() + start, memory.byteOffset() + start, bytes);
            if (!memory.fresh) device.recordHistory(memory.byteOffset() + start, bytes, false);
            page = pages.nextSetBit(end);
        }
        pages.clear();
    }

    /**
     * The memory shaders write and draws read, as of the last flush.
     */
    public synchronized void forEachDrawn(RangeConsumer consumer) {
        for (int i = 0; i < memories.size(); i++) {
            var memory = memories.get(i);
            if (memory != null && !memory.fresh && memory.usage == GpuMemory.Usage.DEVICE_DRAWN) {
                consumer.accept(memory.byteOffset(), memory.bytes());
            }
        }
    }

    synchronized void delete() {
        for (int i = 0; i < memories.size(); i++) {
            var memory = memories.get(i);
            if (memory == null) continue;
            memory.deleted = true;
            if (memory.host != null) memory.host.free();
        }
        memories.clear();
        for (var chunk : uploadChunks) chunk.free();
        uploadChunks.clear();
    }

    public interface RangeConsumer {
        void accept(long offset, long bytes);
    }
}
