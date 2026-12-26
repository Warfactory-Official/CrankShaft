package dev.engine_room.flywheel.impl.visualization;

import dev.engine_room.flywheel.api.visualization.ConcurrentRenderStateExtraction;
import dev.engine_room.flywheel.impl.FlwConfig;
import dev.engine_room.flywheel.impl.compat.CompatMod;
import dev.engine_room.flywheel.impl.task.FlwTaskExecutor;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.SkullBlockRenderer;
import net.minecraft.client.renderer.blockentity.SpawnerRenderer;
import net.minecraft.client.renderer.blockentity.TrialSpawnerRenderer;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.entity.DisplayRenderer;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.ItemFrameRenderer;
import net.minecraft.client.renderer.entity.player.AvatarRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RecursiveAction;

/**
 * {@link ConcurrentRenderStateExtraction#supports} and the per-frame batch behind it. Within
 * {@code LevelExtractor.extract}'s entity and block entity loops, deferral happens where vanilla calls the dispatcher
 * or renderer, so hooks on the callers ({@code LevelExtractor.extractEntity},
 * {@code BlockEntityRenderDispatcher.tryExtractRenderState}) still run on the render thread. Render thread only.
 */
public final class ConcurrentExtraction {
    private static final boolean EMF = CompatMod.ENTITY_MODEL_FEATURES.isLoaded;
    // Vanilla extraction touching render-thread-only state: map textures, player skins, Font line splitting, spawners'
    // lazily created display entities.
    private static final Set<Class<?>> VANILLA_EXCLUDED = Set.of(ItemFrameRenderer.class, AvatarRenderer.class,
            DisplayRenderer.TextDisplayRenderer.class, SkullBlockRenderer.class, SpawnerRenderer.class,
            TrialSpawnerRenderer.class);
    // Exact vanilla classes: a mod subclass may override extraction.
    private static final ClassValue<Boolean> SUPPORTED = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return ConcurrentRenderStateExtraction.class.isAssignableFrom(type)
                    || type.getName().startsWith("net.minecraft.") && !VANILLA_EXCLUDED.contains(type);
        }
    };
    /**
     * Stands in for a deferred entity state until the batch replaces it.
     */
    public static final EntityRenderState PENDING = new EntityRenderState();
    // Below this, task dispatch costs more than serial extraction.
    private static final int SLICE = 8;
    private static final int MIN_BATCH = 4 * SLICE;
    private static final EntityBatch ENTITIES = new EntityBatch();
    private static final BlockEntityBatch BLOCK_ENTITIES = new BlockEntityBatch();
    private static @Nullable Thread scope;

    private ConcurrentExtraction() {
    }

    public static boolean supports(Object renderer) {
        // EMF/ETF mount entity state on a JVM-wide deque; vanilla model animation reads it during visual capture.
        return FlwConfig.INSTANCE.concurrentExtraction()
                && !(EMF && renderer instanceof EntityRenderer<?, ?>)
                && SUPPORTED.get(renderer.getClass());
    }

    /**
     * Before {@code LevelExtractor.extract}'s entity loop.
     */
    public static void begin() {
        scope = FlwConfig.INSTANCE.concurrentExtraction() ? Thread.currentThread() : null;
    }

    /**
     * After its block entity loop: fills every deferred state.
     */
    public static void end(EntityRenderDispatcher dispatcher) {
        scope = null;
        ENTITIES.run(dispatcher);
        BLOCK_ENTITIES.run();
    }

    /**
     * Inside {@code LevelExtractor.extractEntity}: {@code true} means return {@link #PENDING}, then
     * {@link #slotEntity}.
     */
    public static boolean deferEntity(EntityRenderDispatcher dispatcher, Entity entity, float partialTick) {
        if (EMF || scope != Thread.currentThread()) {
            return false;
        }
        EntityRenderer<?, ?> renderer = dispatcher.getRenderer(entity);
        return supports(renderer) && ENTITIES.defer(renderer, entity, partialTick);
    }

    /**
     * {@link #PENDING} is about to be appended to {@code output}.
     */
    public static void slotEntity(List<EntityRenderState> output) {
        ENTITIES.slot(output);
    }

    /**
     * Inside {@code BlockEntityRenderDispatcher.tryExtractRenderState}: {@code true} means the batch extracts into
     * {@code state}.
     */
    public static boolean deferBlockEntity(BlockEntityRenderer<?, ?> renderer, BlockEntity blockEntity,
                                           BlockEntityRenderState state, float partialTick, Vec3 cameraPosition,
                                           ModelFeatureRenderer.@Nullable CrumblingOverlay breakProgress) {
        if (scope != Thread.currentThread() || !supports(renderer)) {
            return false;
        }
        BLOCK_ENTITIES.defer(renderer, blockEntity, state, partialTick, cameraPosition, breakProgress);
        return true;
    }

    // A batch joins all of its slices before releasing the input lists or starting the next extraction.
    private abstract static class Batch {
        private final Slice root = new Slice();

        abstract void extract(int index);

        final void forEach(int count) {
            ForkJoinPool pool = count < MIN_BATCH ? null : FlwTaskExecutor.get().forkJoinPool();
            if (pool == null) {
                for (int i = 0; i < count; i++) extract(i);
            } else {
                root.prepare(0, count);
                pool.invoke(root);
            }
        }

        private final class Slice extends RecursiveAction {
            private int from;
            private int to;
            private Slice left;
            private Slice right;

            void prepare(int from, int to) {
                reinitialize();
                this.from = from;
                this.to = to;
            }

            @Override
            protected void compute() {
                if (to - from <= SLICE) {
                    for (int i = from; i < to; i++) extract(i);
                    return;
                }
                if (left == null) {
                    left = new Slice();
                    right = new Slice();
                }
                int mid = (from + to) >>> 1;
                left.prepare(from, mid);
                right.prepare(mid, to);
                invokeAll(left, right);
            }
        }
    }

    private static final class EntityBatch extends Batch {
        // A renderer class's first extraction stays serial: NeoForge's createRenderState fills an unsynchronized
        // per-class cache (RenderStateExtensions) that later extractions only read.
        private final Set<Class<?>> warmed = new HashSet<>();
        private final List<Entity> entities = new ArrayList<>();
        private final FloatArrayList partialTicks = new FloatArrayList();
        private final IntArrayList slots = new IntArrayList();
        private @Nullable List<EntityRenderState> output;
        private @Nullable EntityRenderDispatcher dispatcher;

        private boolean defer(EntityRenderer<?, ?> renderer, Entity entity, float partialTick) {
            if (warmed.add(renderer.getClass())) {
                return false;
            }
            entities.add(entity);
            partialTicks.add(partialTick);
            return true;
        }

        private void slot(List<EntityRenderState> output) {
            this.output = output;
            slots.add(output.size());
        }

        private void run(EntityRenderDispatcher dispatcher) {
            if (slots.size() != entities.size()) {
                throw new IllegalStateException("PENDING returned outside LevelExtractor.extractVisibleEntities");
            }
            if (output == null) {
                return;
            }
            this.dispatcher = dispatcher;
            forEach(entities.size());
            this.dispatcher = null;
            entities.clear();
            partialTicks.clear();
            slots.clear();
            this.output = null;
        }

        @Override
        void extract(int i) {
            Entity entity = entities.get(i);
            EntityRenderState state = dispatcher.extractEntity(entity, partialTicks.getFloat(i));
            HeldItemHosts.extract(entity, state);
            // Distinct slots: set never resizes, so concurrent sets on an ArrayList are safe.
            output.set(slots.getInt(i), state);
        }
    }

    private static final class BlockEntityBatch extends Batch {
        private final List<BlockEntityRenderer<?, ?>> renderers = new ArrayList<>();
        private final List<BlockEntity> blockEntities = new ArrayList<>();
        private final List<BlockEntityRenderState> states = new ArrayList<>();
        private final FloatArrayList partialTicks = new FloatArrayList();
        private final List<Vec3> cameraPositions = new ArrayList<>();
        private final List<ModelFeatureRenderer.@Nullable CrumblingOverlay> breakProgress = new ArrayList<>();

        private void defer(BlockEntityRenderer<?, ?> renderer, BlockEntity blockEntity, BlockEntityRenderState state,
                           float partialTick, Vec3 cameraPosition,
                           ModelFeatureRenderer.@Nullable CrumblingOverlay breakProgress) {
            renderers.add(renderer);
            blockEntities.add(blockEntity);
            states.add(state);
            partialTicks.add(partialTick);
            cameraPositions.add(cameraPosition);
            this.breakProgress.add(breakProgress);
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        @Override
        void extract(int i) {
            ((BlockEntityRenderer) renderers.get(i)).extractRenderState(blockEntities.get(i), states.get(i),
                    partialTicks.getFloat(i), cameraPositions.get(i), breakProgress.get(i));
        }

        private void run() {
            if (renderers.isEmpty()) {
                return;
            }
            forEach(renderers.size());
            renderers.clear();
            blockEntities.clear();
            states.clear();
            partialTicks.clear();
            cameraPositions.clear();
            breakProgress.clear();
        }
    }
}
