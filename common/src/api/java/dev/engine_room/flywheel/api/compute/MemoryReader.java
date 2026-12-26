package dev.engine_room.flywheel.api.compute;

import dev.engine_room.flywheel.api.backend.BackendImplemented;

import java.util.function.LongConsumer;

/**
 * Reads memory back to the CPU. The first read waits for the GPU; closing a task without reading costs nothing.
 */
@BackendImplemented
public interface MemoryReader {
    /**
     * The consumer receives the native address of the first of {@code count} elements, valid during the call.
     */
    void read(GpuMemory memory, int index, int count, LongConsumer consumer);
}
