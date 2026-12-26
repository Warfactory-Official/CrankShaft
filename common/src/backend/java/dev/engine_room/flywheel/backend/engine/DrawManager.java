package dev.engine_room.flywheel.backend.engine;

import dev.engine_room.flywheel.api.backend.Engine;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.api.instance.Instance;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.model.Model;
import dev.engine_room.flywheel.api.task.Plan;
import dev.engine_room.flywheel.backend.FlwBackend;
import dev.engine_room.flywheel.backend.engine.compute.ComputeScheduler;
import dev.engine_room.flywheel.backend.engine.embed.Environment;
import dev.engine_room.flywheel.backend.engine.embed.EnvironmentStorage;
import dev.engine_room.flywheel.lib.task.ForEachPlan;
import dev.engine_room.flywheel.lib.task.RecurringForEachPlan;
import dev.engine_room.flywheel.lib.util.Pair;
import it.unimi.dsi.fastutil.ints.Int2ObjectArrayMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
#if MC >= 26.3
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.resources.model.ModelBakery;
#endif
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.core.Vec3i;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Function;

public abstract class DrawManager<N extends AbstractInstancer<?>> {
    public static final int CRUMBLING_STAGES = 10;
    private static final boolean MODEL_WARNINGS = Boolean.getBoolean("flywheel.modelWarnings");
    // Empty instancers are retired during ordinary flush; hidden data outlives them until recreation or engine delete.
    private final Set<InstanceHandleImpl.Hidden<?>> hiddenInstances = new HashSet<>();
    /**
     * A map of instancer keys to instancers.
     *
     * <p>This map is populated as instancers are requested and contains both initialized and uninitialized instancers.
     */
    protected final Map<InstancerKey<?>, N> instancers = new ConcurrentHashMap<>();
    private final ArrayList<N> frameInstancers = new ArrayList<>();
    private boolean instancersCreated;
    private boolean instancerMembershipChanged;
    private boolean instancePagesChanged;
    private volatile boolean compactionRequested;
    /**
     * A list of instancers that have not yet been initialized.
     *
     * <p>All new instancers land here before having resources allocated in {@link #render}.
     */
    protected final Queue<UninitializedInstancer<N, ?>> initializationQueue = new ConcurrentLinkedQueue<>();
    /**
     * Function object to pass into computeIfAbsent.
     * <p>Create once and cache to avoid allocating every time.
     */
    protected final Function<InstancerKey<?>, N> createAndDeferInit = this::createAndDeferInit;
    private @Nullable FaceCulling faceCulling;

    private static boolean modelHasNoIssues(Model model) {
        // No point in setting up resources for something that will never be rendered.
        if (model.meshes().isEmpty()) {
            if (MODEL_WARNINGS) {
                StringBuilder builder = new StringBuilder();
                builder.append("Creating an instancer for a model with no meshes! Stack trace:");

                StackWalker.getInstance()
                           .forEach(f -> builder.append("\n\t")
                                                .append(f.toString()));

                FlwBackend.LOGGER.warn(builder.toString());
            }
            return false;
        }

        // Catch nullability issues here so the backend doesn't explode later.
        List<Model.ConfiguredMesh> meshes = model.meshes();
        for (int i = 0; i < meshes.size(); i++) {
            var mesh = meshes.get(i);
            if (!MaterialRenderState.materialIsAllNonNull(mesh.material())) {
                if (MODEL_WARNINGS) {
                    StringBuilder builder = new StringBuilder();
                    builder.append("ConfiguredMesh at index ")
                           .append(i)
                           .append(" has null components in its material! Stack trace:");

                    StackWalker.getInstance()
                               .forEach(f -> builder.append("\n\t")
                                                    .append(f.toString()));

                    FlwBackend.LOGGER.warn(builder.toString());
                }
                return false;
            }
        }

        return true;
    }

    protected static <I extends AbstractInstancer<?>> Map<GroupKey<?>, Int2ObjectMap<List<Pair<I, InstanceHandleImpl<?>>>>> doCrumblingSort(
            List<Engine.CrumblingBlock> crumblingBlocks, State2Instancer<I> cast) {
        Map<GroupKey<?>, Int2ObjectMap<List<Pair<I, InstanceHandleImpl<?>>>>> byType = new HashMap<>();
        for (Engine.CrumblingBlock block : crumblingBlocks) {
            int progress = block.progress();

            if (progress < 0 || progress >= CRUMBLING_STAGES) {
                continue;
            }

            for (Instance instance : block.instances()) {
                // Filter out instances that weren't created by this engine.
                // If all is well, we probably shouldn't take the `continue`
                // branches but better to do checked casts.
                if (!(instance.handle() instanceof InstanceHandleImpl<?> impl)) {
                    continue;
                }

                var instancer = cast.apply(impl.state);

                if (instancer == null) {
                    continue;
                }

                byType.computeIfAbsent(new GroupKey<>(instancer.type, instancer.environment),
                              _ -> new Int2ObjectArrayMap<>())
                      .computeIfAbsent(progress, _ -> new ArrayList<>())
                      .add(Pair.of(instancer, impl));
            }
        }
        #if MC >= 26.3
        // 26.3: first lookup may upload; resolve selected crack stages before callers open their pass.
        TextureManager textures = Minecraft.getInstance().getTextureManager();
        for (var byProgress : byType.values()) {
            for (int progress : byProgress.keySet()) {
                textures.getTexture(ModelBakery.BREAKING_LOCATIONS.get(progress));
            }
        }
        #endif
        return byType;
    }

    final void faceCulling(FaceCulling faceCulling) {
        this.faceCulling = faceCulling;
    }

    final <I extends Instance> void trackFaces(I instance, InstancerKey<I> key) {
        if (faceCulling != null && instance.handle() instanceof InstanceHandleImpl<?> handle)
            faceCulling.track(handle, instance, key);
    }

    public <I extends Instance> AbstractInstancer<I> getInstancer(Environment environment, InstanceType<I> type,
                                                                  Model model, int bias) {
        return getInstancer(new InstancerKey<>(environment, type, model, bias));
    }

    /**
     * Null on backends without compute.
     */
    public @Nullable ComputeScheduler compute() {
        return null;
    }

    @SuppressWarnings("unchecked")
    public <I extends Instance> AbstractInstancer<I> getInstancer(InstancerKey<I> key) {
        return (AbstractInstancer<I>) instancers.computeIfAbsent(key, createAndDeferInit);
    }

    public Plan<RenderContext> createFramePlan() {
        // Go wide on instancers to process deletions in parallel.
        return new RecurringForEachPlan<>(ForEachPlan.of(this::frameInstancers, AbstractInstancer::parallelUpdate));
    }

    // Visual tasks only raise this flag. The frame plan consumes it after joining all of them.
    final void requestCompaction() {
        if (!compactionRequested) {
            compactionRequested = true;
        }
    }

    // Visual updates have joined before this plan starts. Its workers finish before render retires empty
    // instancers. Retirements shrink the map, but new instancers can fill it again before the next plan.
    private List<N> frameInstancers() {
        int size = instancers.size();
        if (instancersCreated || frameInstancers.size() != size) {
            instancersCreated = false;
            frameInstancers.clear();
            frameInstancers.ensureCapacity(size);
            for (N instancer : instancers.values()) {
                frameInstancers.add(instancer);
            }
        }
        // Refresh the list even on a quiet frame so it releases retired instancers.
        if (!compactionRequested) {
            return List.of();
        }
        compactionRequested = false;
        return frameInstancers;
    }

    public void render(LightStorage _, EnvironmentStorage _, Matrix4fc _,
                       Vec3i _, boolean _) {
        // Thread safety: flush is called from the render thread after all visual updates have been made,
        // so there are no:tm: threads we could be racing with.
        for (var init : initializationQueue) {
            var instancer = init.instancer();
            if (instancer.instanceCount() > 0) {
                initialize(init.key(), instancer);
            } else {
                instancers.remove(init.key(), instancer);
                // CrankShaft: instance data lives in native slab pages allocated before init,
                // so dropping the instancer without clearing would leak them.
                instancer.clear();
            }
        }
        initializationQueue.clear();
    }

    /** Whether this frame has instance draws that will share the terrain composite. */
    public boolean hasTranslucentInstances() {
        return false;
    }

    public boolean renderOit(LightStorage _, EnvironmentStorage _,
                             @Nullable ChunkSectionsToRender _, @Nullable BerTranslucentCapture _,
                             #if MC < 26.3 @Nullable FabulousCaptures _, #endif
                             @Nullable SodiumTerrainOitReplay _) {
        return false;
    }

    public boolean renderNativeOit(LightStorage _, EnvironmentStorage _,
                                   NativeOitReplay _) {
        throw new UnsupportedOperationException("This backend has no native translucent producer bridge");
    }

    /**
     * Draws inside a shaderpack pipeline that owns terrain, translucency and the targets: engine terrain, the OIT
     * chain and BER translucent capture stay inert; {@link #renderOit} draws translucent instances only.
     */
    public boolean isShaderPackGuest() {
        return false;
    }

    // Workers only raise the flag. Both indirect managers consume it after the visual join,
    // including any moves the face culler made on the render thread.
    public final void instancerEmptied() {
        instancerMembershipChanged = true;
    }

    public final void instancePagesChanged() {
        instancePagesChanged = true;
    }

    protected final boolean takeInstancerChanges() {
        boolean changed = instancerMembershipChanged;
        instancerMembershipChanged = false;
        if (changed) {
            instancePagesChanged = true;
        }
        return changed;
    }

    protected final boolean takePageChanges() {
        boolean changed = instancePagesChanged;
        instancePagesChanged = false;
        return changed;
    }

    protected final void removeEmptyInstancers() {
        instancers.values().removeIf(instancer -> {
            if (instancer.instanceCount() > 0) {
                return false;
            }
            instancer.clear();
            return true;
        });
    }

    public void onRenderOriginChanged() {
        // The previous view is expressed in the new origin. Treat the next upload as fresh
        // so old relative positions cannot generate a camera-sized velocity.
        if (isShaderPackGuest()) {
            instancers.values().forEach(AbstractInstancer::resetMotionHistory);
            if (compute() != null) compute().resetMotionHistory();
        }
    }

    public abstract void renderCrumbling(List<Engine.CrumblingBlock> crumblingBlocks);

    protected abstract <I extends Instance> N create(InstancerKey<I> type);

    protected abstract <I extends Instance> void initialize(InstancerKey<I> key, N instancer);

    private N createAndDeferInit(InstancerKey<?> key) {
        var out = create(key);
        instancersCreated = true;
        instancerMembershipChanged = true;

        // Only queue the instancer for initialization if it has anything to render. Without compute there is no memory
        // for a type's structs.
        if (modelHasNoIssues(key.model()) && (compute() != null || key.type().structs().isEmpty())) {
            // Thread safety: this method is called atomically from within computeIfAbsent,
            // so you'd think we don't need extra synchronization to protect the queue, but
            // somehow threads can race here and wind up never initializing an instancer.
            initializationQueue.add(new UninitializedInstancer<>(key, out));
        }
        return out;
    }

    public void delete() {
        synchronized (hiddenInstances) {
            for (var hidden : hiddenInstances) hidden.managerDeleted(this);
            hiddenInstances.clear();
        }
        instancers.clear();
        frameInstancers.clear();
        initializationQueue.clear();
    }

    final void retainHidden(InstanceHandleImpl.Hidden<?> hidden) {
        synchronized (hiddenInstances) {
            boolean added = hiddenInstances.add(hidden);
            assert added;
        }
    }

    final void releaseHidden(InstanceHandleImpl.Hidden<?> hidden) {
        synchronized (hiddenInstances) {
            boolean removed = hiddenInstances.remove(hidden);
            assert removed;
        }
    }

    public abstract void triggerFallback();

    public abstract MeshPool meshPool();

    public Map<InstancerKey<?>, N> instancers() {
        return instancers;
    }

    @FunctionalInterface
    protected interface State2Instancer<I extends AbstractInstancer<?>> {
        // I tried using a plain Function<State<?>, I> here, but it exploded with type errors.
        @Nullable I apply(InstanceHandleImpl.State<?> state);
    }

    protected record UninitializedInstancer<N, I extends Instance>(InstancerKey<I> key, N instancer) {
    }
}
