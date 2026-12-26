package dev.engine_room.flywheel.api.compute;

import dev.engine_room.flywheel.api.backend.BackendImplemented;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.model.Model;

import java.util.function.Function;

/**
 * GPU memory, shader-written instances and compute tasks of one engine. Everything created here is gone when the
 * engine is deleted: on a level, backend or resource change. Any thread, until the frame's visual updates have joined;
 * after that, {@link ComputeTask#record} and {@link ComputeTask#close} on the render thread.
 *
 * <p>A reference to this object, or to anything created here, keeps the whole deleted engine reachable: drop them in
 * {@link ComputeTask#close}.</p>
 */
@BackendImplemented
public interface GpuCompute {
    /**
     * Whether the device meets the program's requirements and it has not failed to build. A failed build closes the
     * tasks using the program and recreates every visual, so a visual that asks here can choose another renderer.
     */
    boolean supports(ComputeProgram program);

    /**
     * Memory for {@code count} structs, zeroed.
     */
    GpuMemory allocate(StructType type, int count, GpuMemory.Usage usage);

    /**
     * Instances of {@code model} written by compute shaders, drawn in the space of the visualization context this
     * object came from.
     *
     * @param capacity the number of slots
     * @param bias     as in {@link dev.engine_room.flywheel.api.instance.InstancerProvider#instancer}
     */
    InstanceBlock instances(InstanceType<?> type, Model model, int capacity, int bias, InstanceBlock.Slots slots);

    /**
     * The task under this key, created on first use. Tasks outlive the visuals that ask for them, including across
     * render origin changes.
     */
    <T extends ComputeTask> T task(Object key, Function<GpuCompute, T> factory);

    /**
     * Closes and forgets the task under this key, if any.
     */
    void release(Object key);
}
