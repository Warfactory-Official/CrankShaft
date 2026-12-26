package dev.engine_room.flywheel.lib.task;

import dev.engine_room.flywheel.api.task.DirectPlan;
import dev.engine_room.flywheel.api.task.TaskExecutor;
import org.jetbrains.annotations.ApiStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountedCompleter;

/**
 * An item loop owned by one frame or tick plan. The owner must finish each invocation before starting
 * another. Each task retains the ranges it forked, so a change in list size only changes the bounds
 * and possibly grows the tree. Arbitrarily overlapping callers use {@link ForEachPlan} directly.
 */
@ApiStatus.Internal
public final class RecurringForEachPlan<T, C> implements SimplyComposedPlan<C>, DirectPlan<C> {
    private final ForEachPlan<T, C> loop;
    private final Range root = new Range(null);
    private TaskExecutor executor;
    private C context;
    private Runnable onCompletion;
    private List<T> items;
    private int threshold;

    public RecurringForEachPlan(ForEachPlan<T, C> loop) {
        this.loop = loop;
    }

    @Override
    public boolean supportsDirectExecution() {
        return true;
    }

    @Override
    public void executeDirect(TaskExecutor executor, C context) {
        loop.executeDirect(executor, context);
    }

    @Override
    public void execute(TaskExecutor executor, C context, Runnable onCompletion) {
        var pool = executor.forkJoinPool();
        if (pool == null) {
            loop.execute(executor, context, onCompletion);
            return;
        }
        // Membership is stable from the previous phase's join through this loop's completion.
        var values = loop.listSupplier().get(context);
        if (values.isEmpty()) {
            onCompletion.run();
            return;
        }
        items = values;
        root.end = values.size();
        threshold = Distribute.itemThreshold(executor, root.end);
        this.executor = executor;
        this.context = context;
        this.onCompletion = onCompletion;
        root.reinitialize();
        pool.execute(root);
    }

    private final class Range extends CountedCompleter<Void> {
        private final List<Range> children = new ArrayList<>();
        private int start;
        private int end;

        Range(Range parent) {
            super(parent);
        }

        @Override
        public void compute() {
            try {
                int limit = end;
                int forks = 0;
                while (Distribute.splitItems(limit - start, threshold)) {
                    int mid = (start + limit) >>> 1;
                    if (forks == children.size()) children.add(new Range(this));
                    Range child = children.get(forks++);
                    child.reinitialize();
                    child.start = mid;
                    child.end = limit;
                    addToPendingCount(1);
                    child.fork();
                    limit = mid;
                }
                for (int i = start; i < limit; i++) {
                    loop.action().accept(items.get(i), context);
                }
            } catch (Throwable throwable) {
                executor.recordFailure(throwable);
            }
            finishRange();
        }

        private void finishRange() {
            // tryComplete normally marks only the root done, after its callback. Finish every task before
            // signalling its parent so even a callback that immediately starts another frame can reuse it.
            CountedCompleter<?> done = firstComplete();
            while (done != null) {
                var parent = done.getCompleter();
                done.quietlyComplete();
                if (parent == null) {
                    var owner = executor;
                    var completion = onCompletion;
                    items = null;
                    context = null;
                    executor = null;
                    onCompletion = null;
                    // The root is already complete, so the pool cannot report a failing continuation.
                    try {
                        completion.run();
                    } catch (Throwable throwable) {
                        owner.recordFailure(throwable);
                    }
                    return;
                }
                done = parent.firstComplete();
            }
        }
    }
}
