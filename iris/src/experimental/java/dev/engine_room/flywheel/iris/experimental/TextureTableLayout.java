package dev.engine_room.flywheel.iris.experimental;

import dev.engine_room.flywheel.iris.compile.ExperimentalBindless;

/**
 * Immutable sampler-heap decision shared by guest shader selection and pipeline-layout creation.
 */
public interface TextureTableLayout {
    boolean flywheel$supportsTextureTable();

    ExperimentalBindless.Limits flywheel$textureTableLimits();

    /**
     * Render thread: a table program's own copy of its draw-set layout ({@code 0}: none), which marks its pipeline
     * layouts for the table set. Iris shares draw layouts between programs with equal draw bindings.
     */
    long flywheel$tableDrawLayout(long drawLayout);
}
