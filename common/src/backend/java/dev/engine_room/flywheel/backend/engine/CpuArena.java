package dev.engine_room.flywheel.backend.engine;

import dev.engine_room.flywheel.lib.memory.MemoryBlock;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;

public class CpuArena {
    private final long elementSizeBytes;
    // List of free indices.
    private final IntList freeStack = new IntArrayList();
    // Monotonic index, generally represents the size of the arena.
    private int top = 0;

    private MemoryBlock memoryBlock;

    public CpuArena(long elementSizeBytes, int initialCapacity) {
        this.elementSizeBytes = elementSizeBytes;

        memoryBlock = MemoryBlock.malloc(elementSizeBytes * initialCapacity);
    }

    public int alloc() {
        // First re-use freed elements.
        if (!freeStack.isEmpty()) {
            return freeStack.removeInt(freeStack.size() - 1);
        }

        // Make sure there's room to increment top.
        if (top * elementSizeBytes >= byteCapacity()) {
            grow();
        }

        // Return the top index and increment.
        return top++;
    }

    public void free(int i) {
        // That's it! Now pls don't try to use it.
        freeStack.add(i);
    }

    public long byteOffsetOf(int i) {
        return i * elementSizeBytes;
    }

    public int capacity() {
        return top;
    }

    public int occupancy() {
        return top - freeStack.size();
    }

    public long indexToPointer(int i) {
        return memoryBlock.ptr() + i * elementSizeBytes;
    }

    public void delete() {
        memoryBlock.free();
    }

    public long byteCapacity() {
        return memoryBlock.size();
    }

    private void grow() {
        memoryBlock = memoryBlock.realloc(memoryBlock.size() * 2);
    }
}
