package dev.engine_room.flywheel.backend.engine.indirect;

import dev.engine_room.flywheel.api.instance.InstanceType;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * The frame's draws of blocks sorted by view depth that blend in slot order: those one draw command can cover with the
 * largest. {@code B}: a batch of one draw.
 */
final class SortedBlocks<B> {
    private final Function<B, IndirectDraw> draw;
    private final List<B> blocks = new ArrayList<>();
    private final List<B> rest = new ArrayList<>();
    private boolean complete;

    SortedBlocks(Function<B, IndirectDraw> draw) {
        this.draw = draw;
    }

    /**
     * {@code batches}: every occluding order-independent batch.
     */
    void select(List<B> batches) {
        clear();
        B largest = null;
        for (B batch : batches) {
            if (draw.apply(batch).blendsSorted() && (largest == null || slots(batch) > slots(largest))) largest = batch;
        }
        if (largest == null) return;
        SortedLayer.use();
        blocks.add(largest);
        for (B batch : batches) {
            if (batch == largest) continue;
            var other = draw.apply(batch);
            boolean merges = other.blendsSorted() && other.mergesWith(draw.apply(largest));
            complete &= merges || !other.blendsSorted();
            (merges ? blocks : rest).add(batch);
        }
    }

    void clear() {
        blocks.clear();
        rest.clear();
        complete = true;
    }

    /**
     * The largest first, whose material and mesh the others share.
     */
    List<B> blocks() {
        return blocks;
    }

    @Nullable B largest() {
        return blocks.isEmpty() ? null : blocks.getFirst();
    }

    /**
     * The instance type of every block.
     */
    InstanceType<?> type() {
        return draw.apply(largest()).instanceType();
    }

    /**
     * Whether {@link #rest} holds no other block sorted by view depth, whose layers no A-buffer has room for.
     */
    boolean complete() {
        return complete;
    }

    /**
     * What the order-independent algorithm draws while the blocks blend.
     */
    List<B> rest() {
        return rest;
    }

    int[] slots() {
        return blocks.stream().mapToInt(this::slots).toArray();
    }

    private int slots(B batch) {
        return draw.apply(batch).instanceCount();
    }
}
