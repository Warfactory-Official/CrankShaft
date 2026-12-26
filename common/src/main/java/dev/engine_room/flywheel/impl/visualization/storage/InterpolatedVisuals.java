package dev.engine_room.flywheel.impl.visualization.storage;

import dev.engine_room.flywheel.api.task.Plan;
import dev.engine_room.flywheel.api.visual.DynamicVisual;
import dev.engine_room.flywheel.api.visual.TickableVisual;
import dev.engine_room.flywheel.impl.ImplDebugFlags;
import dev.engine_room.flywheel.lib.task.ForEachPlan;
import dev.engine_room.flywheel.lib.task.IfElsePlan;
import dev.engine_room.flywheel.lib.task.NestedPlan;
import dev.engine_room.flywheel.lib.task.RecurringForEachPlan;
import dev.engine_room.flywheel.lib.task.SimplePlan;
import dev.engine_room.flywheel.lib.visual.TickInterpolatedVisual;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/** Selects the visuals that still need interpolation between this client tick and the next one. */
final class InterpolatedVisuals {
    private final List<TickInterpolatedVisual> all = new ArrayList<>();
    private final List<TickInterpolatedVisual> active = new ArrayList<>();
    private final List<Group> groups = new ArrayList<>();

    void add(TickInterpolatedVisual visual) {
        if (all.size() % Long.SIZE == 0) groups.add(new Group(all.size()));
        all.add(visual);
        // A visual can be added by the frame drain after the tick has finished.
        if (visual.needsFrame()) active.add(visual);
    }

    void remove(TickInterpolatedVisual visual) {
        all.remove(visual);
        active.remove(visual);
        if (all.size() % Long.SIZE == 0) groups.removeLast();
    }

    void removeIf(Predicate<? super TickInterpolatedVisual> predicate) {
        all.removeIf(predicate);
        active.removeIf(predicate);
        int needed = Math.ceilDiv(all.size(), Long.SIZE);
        while (groups.size() > needed) groups.removeLast();
    }

    void clear() {
        all.clear();
        active.clear();
        groups.clear();
    }

    Plan<TickableVisual.Context> afterTick(Plan<TickableVisual.Context> tick) {
        var scan = new RecurringForEachPlan<Group, TickableVisual.Context>(ForEachPlan.of(() -> groups, this::scan));
        var collect = SimplePlan.<TickableVisual.Context>of(this::collect);
        return IfElsePlan.<TickableVisual.Context>on(groups::isEmpty)
                         .ifTrue(tick)
                         .ifFalse(tick.then(scan).then(collect))
                         .plan();
    }

    Plan<DynamicVisual.Context> alongside(Plan<DynamicVisual.Context> regular) {
        var motion = new RecurringForEachPlan<TickInterpolatedVisual, DynamicVisual.Context>(
                ForEachPlan.of(() -> active, TickInterpolatedVisual::beginFrame));
        return IfElsePlan.<DynamicVisual.Context>on(() -> active.isEmpty() || ImplDebugFlags.PAUSE_UPDATES)
                         .ifTrue(regular)
                         .ifFalse(NestedPlan.of(regular, motion))
                         .plan();
    }

    // Each task owns a whole word. No writes to the active list until all scans have joined.
    private void scan(Group group) {
        int end = Math.min(all.size(), group.base + Long.SIZE);
        long bits = 0L;
        for (int i = group.base; i < end; i++) {
            if (all.get(i).needsFrame()) bits |= 1L << (i - group.base);
        }
        group.bits = bits;
    }

    private void collect() {
        active.clear();
        for (int i = 0; i < groups.size(); i++) {
            var group = groups.get(i);
            for (long bits = group.bits; bits != 0; bits &= bits - 1) {
                active.add(all.get(group.base + Long.numberOfTrailingZeros(bits)));
            }
        }
    }

    private static final class Group {
        final int base;
        long bits;

        Group(int base) {
            this.base = base;
        }
    }
}
