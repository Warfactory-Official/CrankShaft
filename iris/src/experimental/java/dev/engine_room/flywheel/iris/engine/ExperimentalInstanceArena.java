package dev.engine_room.flywheel.iris.engine;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.engine_room.flywheel.lib.memory.MemoryBlock;
import net.irisshaders.iris.Iris;

import org.lwjgl.system.MemoryUtil;

import java.util.BitSet;
import java.util.TreeMap;

/**
 * Render-thread GPU storage with coalesced free ranges and growth-preserved contents.
 */
final class ExperimentalInstanceArena implements AutoCloseable {
    private final TreeMap<Long, Long> free = new TreeMap<>();
    private GpuBuffer buffer;
    private long end;
    private GpuBuffer history;
    private GpuBuffer moved;
    private final BitSet movedSlots = new BitSet();
    private MemoryBlock movedScratch;
    private int movedWords;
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

    boolean beginMotionFrame(boolean keepHistory) {
        boolean previous = keepHistory && historyReady;
        movedSlots.clear();
        movedWords = 0;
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
            movedSlots.set(Math.toIntExact((offset + i * stride) / 16));
        }
    }

    void uploadMoved() {
        if (movedSlots.isEmpty()) return;
        movedWords = (movedSlots.length() + 31) >>> 5;
        int bytes = movedWords * Integer.BYTES;
        if (moved == null || moved.size() < bytes) {
            if (moved != null) Iris.getRenderBackend().retire(moved::close);
            moved = Iris.getRenderBackend().createStorageBuffer("flywheel guest moved instances", bytes, null);
        }
        if (movedScratch == null) movedScratch = MemoryBlock.malloc(bytes);
        else if (movedScratch.size() < bytes) movedScratch = movedScratch.realloc(bytes);
        long ptr = movedScratch.ptr();
        MemoryUtil.memSet(ptr, 0, bytes);
        for (int slot = movedSlots.nextSetBit(0); slot >= 0; slot = movedSlots.nextSetBit(slot + 1)) {
            long word = ptr + (long) (slot >>> 5) * Integer.BYTES;
            MemoryUtil.memPutInt(word, MemoryUtil.memGetInt(word) | (1 << (slot & 31)));
        }
        RenderSystem.getDevice().createCommandEncoder().writeToBuffer(moved.slice(0, bytes),
                MemoryUtil.memByteBuffer(ptr, bytes));
    }

    int movedWords() {
        return movedWords;
    }

    GpuBufferSlice historySlice() {
        return (history == null ? buffer : history).slice();
    }

    GpuBufferSlice movedSlice() {
        return movedWords == 0 ? buffer.slice(0, Integer.BYTES) : moved.slice();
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
