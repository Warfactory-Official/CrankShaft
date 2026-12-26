package dev.engine_room.flywheel.iris.engine;

import dev.engine_room.flywheel.api.compute.InstanceBlock;
import dev.engine_room.flywheel.api.instance.Instance;
import dev.engine_room.flywheel.backend.engine.EngineConstants;
import dev.engine_room.flywheel.backend.engine.InstancerKey;
import dev.engine_room.flywheel.backend.engine.compute.BlockSlots;
import dev.engine_room.flywheel.backend.engine.compute.InstanceBlockImpl;
import org.jspecify.annotations.Nullable;

/**
 * Draws a block's slots: one arena range that only shaders write, so nothing is uploaded, compacted or kept when it
 * moves. The cull reads the block's visibility words itself.
 */
final class GuestBlockInstancer<I extends Instance> extends GuestInstancer<I> implements BlockSlots {
    private final InstanceBlockImpl block;
    private int version;
    private int pages;
    private long allocation;
    private long allocationBytes;

    GuestBlockInstancer(InstancerKey<I> key, Recreate<I> recreate, InstanceArena arena) {
        super(key, recreate, arena);
        block = key.block();
        ordered = block.slots() == InstanceBlock.Slots.FAR_TO_NEAR;
        block.placement(this);
    }

    int visibilityAddress() {
        return block.visibilityAddress();
    }

    @Override
    public boolean drawn() {
        return !draws().isEmpty();
    }

    @Override
    public void assign() {
        if (pages == block.pageCount()) return;
        release();
        pages = block.pageCount();
        // Aligned: a page's moved bits take whole words.
        allocationBytes = bytes() + InstanceArena.MOVED_WORD_BYTES;
        allocation = arena.allocate(allocationBytes);
        offset = allocation + InstanceArena.MOVED_WORD_BYTES - 1 & -InstanceArena.MOVED_WORD_BYTES;
        version++;
    }

    private void release() {
        if (pages != 0) arena.giveUp(allocation, allocationBytes);
        pages = 0;
    }

    private long bytes() {
        return pages * EngineConstants.PAGE_SIZE * instanceStride;
    }

    @Override
    public int version() {
        return version;
    }

    @Override
    public int strideUints() {
        return strideWords();
    }

    @Override
    public long pageOffset(int page) {
        return offset + page * EngineConstants.PAGE_SIZE * instanceStride;
    }

    @Override
    public int pageSlot(int page) {
        return 0;
    }

    @Override
    public int instanceCount() {
        return block.deleted() ? 0 : Math.max(1, block.capacity());
    }

    @Override
    public long sparePage() {
        long bytes = EngineConstants.PAGE_SIZE * instanceStride;
        long page = arena.allocate(bytes);
        arena.giveUp(page, bytes);
        return page;
    }

    // Its pages were assigned with every other block's.
    @Override
    void updateBuffer(@Nullable GuestInstanceUploads _) {
        if (!keepHistory || !drawn()) return;
        arena.coverMoved(offset, bytes());
        if (block.slots() == InstanceBlock.Slots.OBJECTS) {
            arena.prepareHistory();
            arena.copyHistory(offset, offset, bytes());
        }
    }

    @Override
    public void resetMotionHistory() {
        block.resetMotionHistory();
    }

    @Override
    public void clear() {
        release();
        super.clear();
    }
}
