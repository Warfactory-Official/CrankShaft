package dev.engine_room.flywheel.api.compute;

import dev.engine_room.flywheel.api.backend.BackendImplemented;

import java.util.function.LongConsumer;

/**
 * An array of one {@link StructType}. Its address stays the same until it is deleted, and may be stored in instances,
 * in other structs or passed as an argument. Consecutive elements are {@code layout().byteSize()} bytes apart, rounded
 * up to a multiple of four.
 */
@BackendImplemented
public interface GpuMemory {
    /**
     * An index into {@code flw_heap}, never 0.
     */
    int address();

    int count();

    /**
     * {@link Usage#HOST} only: the native address of an element, valid until this memory is deleted.
     */
    long ptr(int index);

    /**
     * {@link Usage#HOST} only: publish elements written through {@link #ptr}. Threads may write and publish different
     * elements concurrently.
     */
    void setChanged(int index, int count);

    /**
     * Write elements before the next frame's dispatches, however long programs take to build until then. The writer receives the native address of the first element
     * and writes all {@code count} of them.
     */
    void upload(int index, int count, LongConsumer writer);

    /**
     * Dispatches already recorded this frame still see the contents; the address may be reused from the next frame on.
     */
    void delete();

    enum Usage {
        /**
         * Written by the CPU, which keeps a copy. Shaders only read it.
         */
        HOST,
        /**
         * Written by compute shaders and {@link GpuMemory#upload}, read by compute shaders.
         */
        DEVICE,
        /**
         * As {@link #DEVICE}, and also read by instance vertex or cull shaders. Shaderpack motion vectors keep a copy
         * of the previous frame's contents.
         */
        DEVICE_DRAWN
    }
}
