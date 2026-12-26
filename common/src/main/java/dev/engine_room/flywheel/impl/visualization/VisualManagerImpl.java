package dev.engine_room.flywheel.impl.visualization;

import dev.engine_room.flywheel.api.task.Plan;
import dev.engine_room.flywheel.api.visual.DynamicVisual;
import dev.engine_room.flywheel.api.visual.TickableVisual;
import dev.engine_room.flywheel.api.visualization.VisualManager;
import dev.engine_room.flywheel.api.visualization.VisualizationContext;
import dev.engine_room.flywheel.impl.visualization.storage.Storage;
import dev.engine_room.flywheel.impl.visualization.storage.Transaction;
import dev.engine_room.flywheel.lib.task.IfElsePlan;
import dev.engine_room.flywheel.lib.task.SimplePlan;
import it.unimi.dsi.fastutil.longs.LongSet;

import java.util.Queue;

public class VisualManagerImpl<T, S extends Storage<T>> implements VisualManager<T> {
    private final Queue<Transaction<T>> queue;

    private final S storage;

    public VisualManagerImpl(S storage) {
        this.storage = storage;
        this.queue = storage.getTransactionQueue();
    }

    public S getStorage() {
        return storage;
    }

    @Override
    public int visualCount() {
        return storage.getAllVisuals().size();
    }

    public boolean hasQueuedTransactions() {
        return !queue.isEmpty();
    }

    @Override
    public void queueAdd(T obj) {
        if (!storage.willAccept(obj)) {
            return;
        }

        queue.offer(Transaction.add(obj));
    }

    @Override
    public void queueRemove(T obj) {
        queue.offer(Transaction.remove(obj));
    }

    @Override
    public void queueUpdate(T obj) {
        if (!storage.willAccept(obj)) {
            return;
        }

        queue.offer(Transaction.update(obj));
    }

    public void processQueue(VisualizationContext visualizationContext, float partialTick) {
        var storage = this.storage;
        Transaction<T> transaction;
        while ((transaction = queue.poll()) != null) {
            switch (transaction.action()) {
                case ADD -> storage.add(visualizationContext, transaction.obj(), partialTick);
                case REMOVE -> storage.remove(transaction.obj());
                case UPDATE -> storage.update(transaction.obj(), partialTick);
            }
        }
    }

    public Plan<DynamicVisual.Context> framePlan(VisualizationContext visualizationContext) {
        var drain = SimplePlan.<DynamicVisual.Context>of(
                context -> processQueue(visualizationContext, context.partialTick()));
        return drainBefore(drain, storage.framePlan());
    }

    public Plan<TickableVisual.Context> tickPlan(VisualizationContext visualizationContext) {
        var drain = SimplePlan.<TickableVisual.Context>of(_ -> processQueue(visualizationContext, 1));
        return drainBefore(drain, storage.tickPlan());
    }

    private <C> Plan<C> drainBefore(Plan<C> drain, Plan<C> update) {
        // As with a final null poll, offers after an empty observation stay queued for the next frame or tick.
        return IfElsePlan.<C>on(this::hasQueuedTransactions)
                         .ifTrue(drain.then(update))
                         .ifFalse(update)
                         .plan();
    }

    public void onLightUpdate(long section) {
        storage.lightUpdatedVisuals().onLightUpdate(section);
    }

    public boolean hasLightUpdatedVisualIn(long section) {
        return storage.lightUpdatedVisuals().hasUpdatersIn(section);
    }

    public boolean areGpuLightSectionsDirty() {
        return storage.shaderLightVisuals().isDirty();
    }

    public LongSet gpuLightSections() {
        return storage.shaderLightVisuals().sections();
    }

    public void invalidate() {
        storage.invalidate();
    }
}
