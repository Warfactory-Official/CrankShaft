package dev.engine_room.flywheel.backend.engine.compute;

/**
 * Where an instance block's slots lie in the buffer instances are drawn from, in pages of
 * {@link dev.engine_room.flywheel.backend.engine.EngineConstants#PAGE_SIZE}. Render thread.
 */
public interface BlockSlots {
    /**
     * Whether anything draws the block. Shaders store to it either way.
     */
    boolean drawn();

    /**
     * Places the pages of the block's current size, before the frame sizes or fills the buffer they are in. Pages given
     * up here may still be stored to by this frame's dispatches: nothing else may take them until those have run.
     */
    void assign();

    /**
     * A page for what dispatches store through a header that never got the block's own, in bytes. Reserved as if given
     * up in {@link #assign}, at the same point of the frame.
     */
    long sparePage();

    /**
     * Counts up from 0 whenever a page moves.
     */
    int version();

    int strideUints();

    /**
     * In bytes. A multiple of 32 {@link ComputeDevice#movedUnitBytes} where motion is tracked: a page's moved bits start
     * on a word of their own.
     */
    long pageOffset(int page);

    /**
     * The page's descriptor; unused where there are none.
     */
    int pageSlot(int page);
}
