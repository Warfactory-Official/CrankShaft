package dev.engine_room.flywheel.api.compute;

import java.util.List;

/**
 * Compute work owned by its author: it records whatever dispatches it needs once per frame.
 */
public interface ComputeTask {
    /**
     * The programs {@link #record} may dispatch. Recording starts once all of them are built.
     */
    List<ComputeProgram> programs();

    /**
     * Record this frame's dispatches. Called on the render thread once per frame, after visual updates and before
     * uploads, whatever number of views or shadow passes the frame draws: host memory changed here reaches this frame's
     * dispatches. Memory and instance blocks can be created, resized and deleted here.
     */
    void record(ComputeRecorder recorder);

    /**
     * The task is done. Its memory and instance blocks can be read here one last time and must be deleted here unless
     * the engine is.
     */
    default void close(CloseReason reason, MemoryReader reader) {
    }

    enum CloseReason {
        /**
         * {@link GpuCompute#release} was called.
         */
        RELEASED,
        /**
         * The engine and all of its memory are going away.
         */
        ENGINE_DELETED,
        /**
         * One of {@link #programs} failed to build.
         */
        PROGRAM_FAILED
    }
}
