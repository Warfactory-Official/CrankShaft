package dev.engine_room.flywheel.backend.engine.embed;

import dev.engine_room.flywheel.backend.engine.CpuArena;
import dev.engine_room.flywheel.lib.util.ExtraMemoryOps;

import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceSet;

public class EnvironmentStorage {
    public static final int MATRIX_SIZE_BYTES = (16 + 12) * Float.BYTES;
    // Note than the arena starts indexing at zero, but we reserve zero for the identity matrix.
    // Any time an ID from the arena is written we want to add one to it.
    public final CpuArena arena = new CpuArena(MATRIX_SIZE_BYTES, 32);
    protected final Object lock = new Object();
    protected final ReferenceSet<EmbeddedEnvironment> environments = new ReferenceLinkedOpenHashSet<>();

    {
        // Reserve the identity matrix. Burns a few bytes but oh well.
        arena.alloc();
    }

    public void track(EmbeddedEnvironment environment) {
        synchronized (lock) {
            if (environments.add(environment)) {
                environment.matrixIndex = arena.alloc();
            }
        }
    }

    public void resetMotionHistory() {
        for (var environment : environments) {
            environment.resetMotionHistory();
        }
    }

    public void flush() {
        environments.removeIf(embeddedEnvironment -> {
            var deleted = embeddedEnvironment.isDeleted();
            if (deleted && embeddedEnvironment.matrixIndex > 0) {
                arena.free(embeddedEnvironment.matrixIndex);
            }
            return deleted;
        });
        for (EmbeddedEnvironment environment : environments) {
            environment.flush(arena.indexToPointer(environment.matrixIndex));
        }
    }

    /**
     * After {@link #flush}: each environment's previous-frame pose at its matrix index, in {@link #arena}'s layout.
     */
    public void writePreviousPoses(long ptr) {
        for (EmbeddedEnvironment environment : environments) {
            ExtraMemoryOps.putMatrix4f(ptr + (long) environment.matrixIndex * MATRIX_SIZE_BYTES,
                    environment.posePrevious());
        }
    }

    public void delete() {
        arena.delete();
    }
}
