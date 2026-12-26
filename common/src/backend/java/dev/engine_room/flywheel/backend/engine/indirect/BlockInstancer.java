package dev.engine_room.flywheel.backend.engine.indirect;

import dev.engine_room.flywheel.api.compute.InstanceBlock;
import dev.engine_room.flywheel.api.instance.Instance;
import dev.engine_room.flywheel.backend.engine.InstancerKey;
import dev.engine_room.flywheel.backend.engine.SlabFactory;
import dev.engine_room.flywheel.backend.engine.SlabPageCopier;
import dev.engine_room.flywheel.backend.engine.compute.BlockSlots;
import dev.engine_room.flywheel.backend.engine.compute.InstanceBlockImpl;
import org.jspecify.annotations.Nullable;

/**
 * Draws a block's slots. Every page keeps its descriptor for as long as the block has it; the CPU writes it hidden, and
 * {@code publish_blocks.comp} shows the slots the frame stored.
 */
public final class BlockInstancer<I extends Instance> extends IndirectInstancer<I> implements BlockSlots {
    private final InstanceBlockImpl block;
    private final AbstractObjectStorage storage;
    /**
     * Whether a culling group has this instancer. Without a drawable mesh none does.
     */
    private boolean drawn;

    BlockInstancer(InstancerKey<I> key, Recreate<I> recreate, SlabFactory slabFactory, AbstractObjectStorage storage) {
        super(key, recreate, slabFactory);
        this.storage = storage;
        block = key.block();
        block.placement(this);
    }

    public boolean viewDepthSorted() {
        return block.slots() == InstanceBlock.Slots.FAR_TO_NEAR;
    }

    @Override
    public boolean drawn() {
        return drawn;
    }

    @Override
    public void assign() {
        // A drawn block's pages follow its model, in update.
        if (drawn) return;
        if (mapping == null) map(storage);
        mapping.updateCount(block.pageCount());
    }

    @Override
    public long sparePage() {
        var page = storage.createBlockMapping(type);
        page.updateCount(1);
        long offset = page.page2ByteOffset(0);
        page.delete();
        return offset;
    }

    @Override
    void map(AbstractObjectStorage storage) {
        mapping = storage.createBlockMapping(type);
    }

    @Override
    public int version() {
        return mapping.slotVersion();
    }

    @Override
    public long pageOffset(int page) {
        return mapping.page2ByteOffset(page);
    }

    @Override
    public int pageSlot(int page) {
        return mapping.pageSlot(page);
    }

    void recordHistory(ObjectHistory history) {
        boolean objects = block.slots() == InstanceBlock.Slots.OBJECTS;
        int stride = strideUints();
        for (int page = 0; page < mapping.pageCount(); page++) {
            long offset = mapping.page2ByteOffset(page);
            if (objects) history.record(offset, (long) stride * Integer.BYTES * Integer.SIZE);
            // Cleared here; the publish pass marks the slots it shows.
            history.mark(offset, stride, 0, 0);
        }
    }

    @Override
    public int instanceCount() {
        return block.deleted() ? 0 : Math.max(1, block.capacity());
    }

    @Override
    public void update(int modelIndex, int baseInstance) {
        drawn = true;
        boolean moved = modelIndex() != modelIndex;
        updateIndices(modelIndex, baseInstance);
        int pages = block.pageCount();
        if (moved || mapping.pageCount() != pages) {
            mapping.updateCount(pages);
            for (int page = 0; page < pages; page++) mapping.hidePage(page, modelIndex);
        }
    }

    @Override
    public void parallelUpdate() {
    }

    @Override
    public void uploadInstances(SlabPageCopier _) {
    }

    @Override
    void uploadInstances(SlabPageCopier _, @Nullable ObjectHistory _) {
    }

    @Override
    public void uploadInstances(SlabPageCopier _, boolean _) {
    }

    @Override
    public void resetMotionHistory() {
        block.resetMotionHistory();
    }

    @Override
    public void clear() {
        if (mapping != null) {
            mapping.delete();
            mapping = null;
        }
        super.clear();
    }
}
