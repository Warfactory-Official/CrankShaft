package dev.engine_room.flywheel.impl.visualization.storage;

import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.api.task.Plan;
import dev.engine_room.flywheel.api.task.TaskExecutor;
import dev.engine_room.flywheel.api.visual.*;
import dev.engine_room.flywheel.api.visualization.VisualizationContext;
import dev.engine_room.flywheel.impl.ImplDebugFlags;
import dev.engine_room.flywheel.lib.queues.SpscUnboundedArrayQueue;
import dev.engine_room.flywheel.lib.task.*;
import dev.engine_room.flywheel.lib.task.functional.ConsumerWithContext;
import dev.engine_room.flywheel.lib.visual.SimpleDynamicVisual;
import dev.engine_room.flywheel.lib.visual.SimpleTickableVisual;
import dev.engine_room.flywheel.lib.visual.TickInterpolatedVisual;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.util.Mth;
import org.jspecify.annotations.Nullable;

import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountedCompleter;
import java.util.function.Predicate;

public abstract class Storage<T> {
    protected final Map<T, Visual> visuals = new Reference2ObjectOpenHashMap<>();
    protected final PlanMap<DynamicVisual, DynamicVisual.Context> dynamicVisuals = new PlanMap<>();
    protected final PlanMap<TickableVisual, TickableVisual.Context> tickableVisuals = new PlanMap<>();
    protected final List<SimpleDynamicVisual> simpleDynamicVisuals = new ArrayList<>();
    private final InterpolatedVisuals interpolated = new InterpolatedVisuals();
    protected final List<SimpleTickableVisual> simpleTickableVisuals = new ArrayList<>();
    protected final LightUpdatedVisualStorage lightUpdatedVisuals = new LightUpdatedVisualStorage();
    protected final ShaderLightVisualStorage shaderLightVisuals = new ShaderLightVisualStorage();

    // Workers publish only replacements. Retained visuals keep their existing update and light registrations.
    private final Queue<List<Replacement<T>>> replacements = new ConcurrentLinkedQueue<>();
    private static final Predicate<Visual> RECREATED = visual -> !(visual instanceof RenderOriginAwareVisual);

    private record Replacement<T>(T key, @Nullable Visual visual) {
    }

    public Collection<Visual> getAllVisuals() {
        return visuals.values();
    }

    public Plan<DynamicVisual.Context> framePlan() {
        var regular = updatePlan(dynamicVisuals, simpleDynamicVisuals, SimpleDynamicVisual::beginFrame);
        var update = interpolated.alongside(regular);
        // Process section moves even if normal updates are paused.
        return IfElsePlan.<DynamicVisual.Context>on(lightUpdatedVisuals::hasUpdates)
                         .ifTrue(NestedPlan.of(lightUpdatedVisuals.plan(), update))
                         .ifFalse(update)
                         .plan();
    }

    public Plan<TickableVisual.Context> tickPlan() {
        var tick = updatePlan(tickableVisuals, simpleTickableVisuals, SimpleTickableVisual::tick);
        return interpolated.afterTick(tick);
    }

    private static <C, V> Plan<C> updatePlan(PlanMap<?, C> planned, List<V> visuals, ConsumerWithContext<V, C> action) {
        var simple = new RecurringForEachPlan<>(ForEachPlan.of(() -> visuals, action));
        var both = NestedPlan.of(planned, simple);
        // The transaction drain has finished. Only two nonempty groups need a join.
        return (SimplyComposedPlan<C>) (executor, context, onCompletion) -> {
            if (ImplDebugFlags.PAUSE_UPDATES) {
                onCompletion.run();
            } else if (planned.isEmpty()) {
                simple.execute(executor, context, onCompletion);
            } else if (visuals.isEmpty()) {
                planned.execute(executor, context, onCompletion);
            } else {
                both.execute(executor, context, onCompletion);
            }
        };
    }

    public LightUpdatedVisualStorage lightUpdatedVisuals() {
        return lightUpdatedVisuals;
    }

    public ShaderLightVisualStorage shaderLightVisuals() {
        return shaderLightVisuals;
    }

    public Queue<Transaction<T>> getTransactionQueue() {
        return new SpscUnboundedArrayQueue<>(1024);
    }

    /**
     * Is the given object currently capable of being added?
     *
     * @return true if the object is currently capable of being visualized.
     */
    public abstract boolean willAccept(T obj);

    public void add(VisualizationContext visualizationContext, T obj, float partialTick) {
        Visual visual = visuals.get(obj);

        if (visual == null) {
            visual = createRaw(visualizationContext, obj, partialTick);

            if (visual != null) {
                setup(visual, partialTick);
                visuals.put(obj, visual);
            }
        }
    }

    public void remove(T obj) {
        Visual visual = visuals.remove(obj);

        if (visual != null) {
            unregister(visual);
            visual.delete();
        }
    }

    private void unregister(Visual visual) {
        if (visual instanceof DynamicVisual dynamic) {
            if (visual instanceof TickInterpolatedVisual animation) {
                interpolated.remove(animation);
            } else if (visual instanceof SimpleDynamicVisual simpleDynamic) {
                simpleDynamicVisuals.remove(simpleDynamic);
            } else {
                dynamicVisuals.remove(dynamic);
            }
        }
        if (visual instanceof TickableVisual tickable) {
            if (visual instanceof SimpleTickableVisual simpleTickable) {
                simpleTickableVisuals.remove(simpleTickable);
            } else {
                tickableVisuals.remove(tickable);
            }
        }
        if (visual instanceof LightUpdatedVisual lightUpdated) {
            lightUpdatedVisuals.remove(lightUpdated);
        }
        if (visual instanceof ShaderLightVisual shaderLight) {
            shaderLightVisuals.remove(shaderLight);
        }
    }

    public void update(T obj, float partialTick) {
        Visual visual = visuals.get(obj);

        if (visual == null) {
            return;
        }

        visual.update(partialTick);
    }

    public Plan<RenderContext> renderOriginChangedPlan(VisualizationContext context, boolean preserveInstances) {
        var rebase = CountedCompleterPlan.<RenderContext>of((executor, renderCtx, onCompletion) -> {
            long threshold = Math.max(1L, Mth.positiveCeilDiv(visuals.size(), executor.threadCount() * 4));
            // A retained dynamic visual can rely on the immediately following frame update to publish its pose.
            boolean retain = preserveInstances && !ImplDebugFlags.PAUSE_UPDATES;
            return new RebuildTask<>(null, this, visuals.keySet().spliterator(), threshold,
                    context, renderCtx.partialTick(), retain, onCompletion, executor);
        });
        var publish = IfElsePlan.<RenderContext>on(replacements::isEmpty)
                                .ifFalse(SimplePlan.of(renderCtx -> finalizeRebuild(renderCtx.partialTick())))
                                .plan();
        return IfElsePlan.<RenderContext>on(visuals::isEmpty).ifFalse(rebase.then(publish)).plan();
    }

    private void clearCategoryLists() {
        dynamicVisuals.clear();
        tickableVisuals.clear();
        simpleDynamicVisuals.clear();
        interpolated.clear();
        simpleTickableVisuals.clear();
        lightUpdatedVisuals.clear();
        shaderLightVisuals.clear();
    }

    private void finalizeRebuild(float partialTick) {
        int count = 0;
        for (var batch : replacements) count += batch.size();
        if (count == visuals.size()) {
            clearCategoryLists();
            visuals.clear();
        } else if (count == 1) {
            unregister(visuals.get(replacements.element().getFirst().key()));
        } else {
            // Only an opt-in visual can have survived a partial rebuild. Compact each category
            // once instead of finding and shifting its tail for every replaced visual.
            dynamicVisuals.removeIf(RECREATED);
            tickableVisuals.removeIf(RECREATED);
            simpleDynamicVisuals.removeIf(RECREATED);
            interpolated.removeIf(RECREATED);
            simpleTickableVisuals.removeIf(RECREATED);
            lightUpdatedVisuals.removeIf(RECREATED);
            shaderLightVisuals.removeIf(RECREATED);
        }
        for (List<Replacement<T>> batch; (batch = replacements.poll()) != null; ) {
            for (var replacement : batch) {
                var visual = replacement.visual();
                if (visual == null) {
                    visuals.remove(replacement.key());
                } else {
                    visuals.put(replacement.key(), visual);
                    setup(visual, partialTick);
                }
            }
        }
    }

    @Nullable
    protected abstract Visual createRaw(VisualizationContext visualizationContext, T obj, float partialTick);

    private void setup(Visual visual, float partialTick) {
        if (visual instanceof DynamicVisual dynamic) {
            if (visual instanceof TickInterpolatedVisual animation) {
                interpolated.add(animation);
            } else if (visual instanceof SimpleDynamicVisual simpleDynamic) {
                simpleDynamicVisuals.add(simpleDynamic);
            } else {
                dynamicVisuals.add(dynamic, dynamic.planFrame());
            }
        }

        if (visual instanceof TickableVisual tickable) {
            if (visual instanceof SimpleTickableVisual simpleTickable) {
                simpleTickableVisuals.add(simpleTickable);
            } else {
                tickableVisuals.add(tickable, tickable.planTick());
            }
        }

        if (visual instanceof SectionTrackedVisual tracked) {
            SectionTracker tracker = new SectionTracker();

            // Give the visual a chance to invoke the collector.
            tracked.setSectionCollector(tracker);

            if (visual instanceof LightUpdatedVisual lightUpdated) {
                lightUpdatedVisuals.add(lightUpdated, tracker);
                lightUpdated.updateLight(partialTick);
            }

            if (visual instanceof ShaderLightVisual shaderLight) {
                shaderLightVisuals.add(shaderLight, tracker);
            }
        }
    }

    public void invalidate() {
        clearCategoryLists();
        visuals.values().forEach(Visual::delete);
        visuals.clear();
    }

    private static final class RebuildTask<T> extends CountedCompleter<Void> {
        private final Storage<T> storage;
        private final Spliterator<T> spliterator;
        private final long threshold;
        private final VisualizationContext visualizationContext;
        private final float partialTick;
        private final boolean retain;
        private final Runnable onCompletion;
        private final TaskExecutor executor;
        private @Nullable List<Replacement<T>> batch;

        RebuildTask(CountedCompleter<?> parent, Storage<T> storage, Spliterator<T> spliterator,
                    long threshold, VisualizationContext visualizationContext, float partialTick,
                    boolean retain, Runnable onCompletion, TaskExecutor executor) {
            super(parent);
            this.storage = storage;
            this.spliterator = spliterator;
            this.threshold = threshold;
            this.visualizationContext = visualizationContext;
            this.partialTick = partialTick;
            this.retain = retain;
            this.onCompletion = onCompletion;
            this.executor = executor;
        }

        @Override
        public void compute() {
            try {
                Spliterator<T> sp = spliterator;
                while (sp.estimateSize() > threshold) {
                    Spliterator<T> left = sp.trySplit();
                    if (left == null) {
                        break;
                    }
                    addToPendingCount(1);
                    new RebuildTask<>(this, storage, left, threshold,
                            visualizationContext, partialTick, retain, onCompletion, executor).fork();
                }
                sp.forEachRemaining(this::processKey);
                if (batch != null) storage.replacements.add(batch);
            } catch (Throwable throwable) {
                executor.recordFailure(throwable);
            }
            tryComplete();
        }

        @Override
        public void onCompletion(CountedCompleter<?> _) {
            if (getCompleter() != null) {
                return;
            }
            onCompletion.run();
        }

        private void processKey(T key) {
            Visual old = storage.visuals.get(key);
            if (retain && old instanceof RenderOriginAwareVisual visual) {
                visual.onRenderOriginChanged(partialTick);
                return;
            }
            old.delete();
            var created = storage.createRaw(visualizationContext, key, partialTick);
            if (batch == null) batch = new ArrayList<>();
            batch.add(new Replacement<>(key, created));
        }
    }
}
