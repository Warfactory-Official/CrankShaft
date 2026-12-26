package dev.engine_room.flywheel.backend.engine.indirect;

public final class BufferBindings {
    public static final int PAGE_FRAME_DESCRIPTOR = 0;
    public static final int INSTANCE = 1;
    public static final int DRAW_INSTANCE_INDEX = 2;
    public static final int MODEL = 3;
    public static final int DRAW = 4;

    public static final int LIGHT_LUT = 5;
    public static final int LIGHT_SECTION = 6;
    public static final int MATRICES = 7;

    // Ordered compaction only; the apply and draw after it rebind these slots.
    public static final int ORDERED_MODEL = 1;
    public static final int ORDERED_PAGE = 4;
    public static final int VIS_WORDS = 6;

    /**
     * The compute heap in programs whose instance types read structs. The binds around a draw or a cull overwrite both.
     */
    public static final int HEAP_DRAW = 3;
    public static final int HEAP_CULL = 4;

    // User compute programs and the engine's kernels among them.
    public static final int HEAP_COMPUTE = 0;
    public static final int OBJECTS_COMPUTE = 1;
    // publish_blocks.comp with motion vectors.
    public static final int MOVED_COMPUTE = 2;

    // Shaderpack guest draws only (motion vectors): the previous frame's instances and embedding poses, and a bit
    // per object uint set at the first uint of each instance written since then.
    public static final int HISTORY_INSTANCE = 10;
    public static final int HISTORY_MATRICES = 11;
    public static final int HISTORY_MOVED = 12;
    // The compute heap as the previous frame read it; no draw program declares the page descriptors of this slot.
    public static final int HISTORY_HEAP = 0;

    private BufferBindings() {
    }
}
