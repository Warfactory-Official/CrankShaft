package dev.engine_room.flywheel.iris.engine;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.engine_room.flywheel.lib.memory.MemoryBlock;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.irisshaders.iris.Iris;

import org.lwjgl.system.MemoryUtil;

import java.util.BitSet;
import java.util.TreeMap;

/**
 * Render-thread GPU storage with coalesced free ranges and growth-preserved contents.
 */
final class InstanceArena implements AutoCloseable {
    /**
     * What a moved bit stands for: allocations and instance strides are multiples of it.
     */
    static final int MOVED_UNIT_BYTES = 16;
    static final int MOVED_WORD_BYTES = Integer.SIZE * MOVED_UNIT_BYTES;

    private final TreeMap<Long, Long> free = new TreeMap<>();
    // Offset and size.
    private final LongArrayList given = new LongArrayList();
    private GpuBuffer buffer;
    private long end;
    private GpuBuffer history;
    private GpuBuffer moved;
    private final BitSet movedSlots = new BitSet();
    private final BitSet freshSlots = new BitSet();
    private MemoryBlock movedScratch;
    private int movedWords;
    private int coveredWords;
    private boolean historyReady;

    long allocate(long bytes) {
        for (var entry : free.entrySet()) {
            if (entry.getValue() >= bytes) {
                long offset = entry.getKey();
                long remaining = entry.getValue() - bytes;
                free.remove(offset);
                if (remaining != 0) free.put(offset + bytes, remaining);
                return offset;
            }
        }
        long offset = end;
        end = Math.addExact(end, bytes);
        if (buffer == null || buffer.size() < end) {
            GpuBuffer next = Iris.getRenderBackend().createStorageBuffer("flywheel guest instance arena",
                    Math.max(end, buffer == null ? 65536 : Math.multiplyExact(buffer.size(), 2)), null);
            if (buffer != null) {
                RenderSystem.getDevice().createCommandEncoder()
                            .copyToBuffer(buffer.slice(), next.slice(0, buffer.size()));
                Iris.getRenderBackend().retire(buffer::close);
            }
            buffer = next;
        }
        return offset;
    }

    void free(long offset, long bytes) {
        var before = free.lowerEntry(offset);
        if (before != null && before.getKey() + before.getValue() == offset) {
            offset = before.getKey();
            bytes += before.getValue();
            free.remove(before.getKey());
        }
        var after = free.ceilingEntry(offset);
        if (after != null && offset + bytes == after.getKey()) {
            bytes += after.getValue();
            free.remove(after.getKey());
        }
        if (offset + bytes == end) end = offset;
        else free.put(offset, bytes);
    }

    /**
     * Frees a range that the frame's dispatches may still store to, once {@link #reclaim}ed.
     */
    void giveUp(long offset, long bytes) {
        given.add(offset);
        given.add(bytes);
    }

    /**
     * After the frame's dispatches.
     */
    void reclaim() {
        for (int i = 0; i < given.size(); i += 2) free(given.getLong(i), given.getLong(i + 1));
        given.clear();
    }

    boolean beginMotionFrame(boolean keepHistory) {
        boolean previous = keepHistory && historyReady;
        movedSlots.clear();
        freshSlots.clear();
        movedWords = 0;
        coveredWords = 0;
        if (!keepHistory) releaseHistory();
        return previous;
    }

    void finishMotionFrame(boolean keepHistory) {
        historyReady = keepHistory;
    }

    void prepareHistory() {
        if (history == null || history.size() < buffer.size()) {
            var next = Iris.getRenderBackend().createStorageBuffer("flywheel guest instance history", buffer.size(), null);
            if (history != null) {
                RenderSystem.getDevice().createCommandEncoder().copyToBuffer(history.slice(),
                        next.slice(0, history.size()));
                Iris.getRenderBackend().retire(history::close);
            }
            history = next;
        }
    }

    void copyHistory(long from, long to, long bytes) {
        RenderSystem.getDevice().createCommandEncoder().copyToBuffer(buffer.slice(from, bytes), history.slice(to, bytes));
    }

    void seedHistory(long offset, long bytes) {
        prepareHistory();
        RenderSystem.getDevice().createCommandEncoder().copyToBuffer(buffer.slice(offset, bytes),
                history.slice(offset, bytes));
    }

    void markMoved(long offset, long stride, BitSet bits) {
        for (int i = bits.nextSetBit(0); i >= 0; i = bits.nextSetBit(i + 1)) {
            movedSlots.set(Math.toIntExact((offset + i * stride) / MOVED_UNIT_BYTES));
        }
    }

    /**
     * The instances from {@code first} on, up to {@code count}, were not there last frame.
     */
    void markFresh(long offset, long stride, int first, int count) {
        for (int i = first; i < count; i++) {
            freshSlots.set(Math.toIntExact((offset + i * stride) / MOVED_UNIT_BYTES));
        }
    }

    /**
     * Shaders mark the frame's instances of this range, on words of its own.
     */
    void coverMoved(long offset, long bytes) {
        coveredWords = Math.max(coveredWords, Math.toIntExact((offset + bytes) / MOVED_WORD_BYTES));
    }

    void uploadMoved() {
        movedWords = Math.max((Math.max(movedSlots.length(), freshSlots.length()) + 31) >>> 5, coveredWords);
        if (movedWords == 0) return;
        int bytes = 2 * movedWords * Integer.BYTES;
        if (moved == null || moved.size() < bytes) {
            if (moved != null) Iris.getRenderBackend().retire(moved::close);
            moved = Iris.getRenderBackend().createStorageBuffer("flywheel guest moved instances", bytes, null);
        }
        if (movedScratch == null) movedScratch = MemoryBlock.malloc(bytes);
        else if (movedScratch.size() < bytes) movedScratch = movedScratch.realloc(bytes);
        long ptr = movedScratch.ptr();
        MemoryUtil.memSet(ptr, 0, bytes);
        writeBits(ptr, movedSlots);
        writeBits(ptr + (long) movedWords * Integer.BYTES, freshSlots);
        RenderSystem.getDevice().createCommandEncoder().writeToBuffer(moved.slice(0, bytes),
                MemoryUtil.memByteBuffer(ptr, bytes));
    }

    private static void writeBits(long ptr, BitSet slots) {
        for (int slot = slots.nextSetBit(0); slot >= 0; slot = slots.nextSetBit(slot + 1)) {
            long word = ptr + (long) (slot >>> 5) * Integer.BYTES;
            MemoryUtil.memPutInt(word, MemoryUtil.memGetInt(word) | (1 << (slot & 31)));
        }
    }

    /**
     * Of the moved bits, and as many again of the no-past bits after them.
     */
    int movedWords() {
        return movedWords;
    }

    GpuBufferSlice historySlice() {
        return (history == null ? buffer : history).slice();
    }

    GpuBufferSlice movedSlice() {
        return movedWords == 0 ? buffer.slice(0, Integer.BYTES) : moved.slice();
    }

    GpuBuffer movedBuffer() {
        return moved;
    }

    boolean hasPreviousFrame() {
        return historyReady;
    }

    private void releaseHistory() {
        if (history != null) {
            Iris.getRenderBackend().retire(history::close);
            history = null;
        }
        historyReady = false;
        if (moved != null) {
            Iris.getRenderBackend().retire(moved::close);
            moved = null;
            movedScratch.free();
            movedScratch = null;
        }
    }

    GpuBuffer buffer() {
        return buffer;
    }

    @Override
    public void close() {
        if (buffer != null) Iris.getRenderBackend().retire(buffer::close);
        releaseHistory();
        free.clear();
    }
}
