package dev.engine_room.flywheel.api.compute;

import dev.engine_room.flywheel.api.backend.BackendImplemented;

/**
 * Instance slots written by compute shaders. Every slot starts each frame hidden; storing a slot shows it for that
 * frame. Slots have no {@link dev.engine_room.flywheel.api.instance.InstanceHandle}, so they never show block-breaking
 * progress.
 */
@BackendImplemented
public interface InstanceBlock {
    /**
     * The block's address for this frame's dispatches. It changes when the block is resized.
     */
    int address();

    int capacity();

    /**
     * Dispatches of this frame must be recorded after the resize, with the new {@link #address()}: what earlier ones
     * store is not shown.
     */
    void resize(int capacity);

    /**
     * What dispatches already recorded this frame store is not shown.
     */
    void delete();

    /**
     * What a slot stands for from frame to frame.
     */
    enum Slots {
        /**
         * The same object while it is shown. Shaderpack motion vectors follow it.
         */
        OBJECTS,
        /**
         * Whatever was stored there this frame. Shaderpack motion vectors contain camera motion only.
         */
        ANONYMOUS,
        /**
         * As {@link #ANONYMOUS}, and slots hold camera-facing billboards from far to near by view depth. Shaderpacks
         * may then blend them in slot order instead of sorting them per pixel.
         */
        FAR_TO_NEAR
    }
}
