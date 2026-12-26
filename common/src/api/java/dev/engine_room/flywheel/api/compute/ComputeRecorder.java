package dev.engine_room.flywheel.api.compute;

import dev.engine_room.flywheel.api.backend.BackendImplemented;
import dev.engine_room.flywheel.api.backend.RenderContext;
import net.minecraft.core.Vec3i;

/**
 * One task's dispatches for one frame, valid during {@link ComputeTask#record}. Each dispatch sees everything the
 * task's earlier ones wrote. Different tasks run interleaved and see each other's writes of the same frame only
 * through {@link #after}.
 */
@BackendImplemented
public interface ComputeRecorder {
    RenderContext context();

    /**
     * The origin instance positions are relative to, unless the block belongs to an embedding.
     */
    Vec3i renderOrigin();

    /**
     * Append an argument of the next dispatch, at most 16. The next dispatch starts without arguments.
     */
    ComputeRecorder arg(int value);

    ComputeRecorder arg(float value);

    void dispatch(ComputeProgram program, int groupsX, int groupsY, int groupsZ);

    /**
     * Dispatch with the group counts in the first three uints of an element, written by an earlier dispatch. Any of
     * them may be zero.
     */
    void dispatchIndirect(ComputeProgram program, GpuMemory groups, int index);

    /**
     * Sort {@code count} records of four uints by the first two, low word first, as one unsigned 64-bit key,
     * ascending. Equal keys keep their order; the other two uints move with their key.
     */
    void sort(GpuMemory records, int count);

    /**
     * As {@link #sort(GpuMemory, int)}, with the count in the first uint of an element, written by an earlier dispatch;
     * at most {@code records.count()}. Records past it are left alone.
     */
    void sort(GpuMemory records, GpuMemory count, int index);

    /**
     * Dispatches recorded by {@code dispatches} have no order among themselves.
     */
    void unordered(Runnable dispatches);

    /**
     * Run everything this task records after everything {@code other} records this frame.
     */
    void after(ComputeTask other);
}
