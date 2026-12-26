package dev.engine_room.flywheel.impl.visualization;

import dev.engine_room.flywheel.backend.engine.far.SceneOcclusion;
import com.mojang.renderpearl.api.textures.GpuSampler;
import dev.engine_room.flywheel.impl.mixin.sodium.RenderSectionManagerAccessor;
import dev.engine_room.flywheel.impl.far.FarVisuals;
import dev.engine_room.flywheel.api.visualization.FarVisualRegistry;
import dev.engine_room.flywheel.api.backend.BackendManager;
import dev.engine_room.flywheel.api.backend.Engine;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.api.instance.Instance;
import dev.engine_room.flywheel.api.task.Plan;
import dev.engine_room.flywheel.api.visual.BlockEntityVisual;
import dev.engine_room.flywheel.api.visual.DynamicVisual;
import dev.engine_room.flywheel.api.visual.Effect;
import dev.engine_room.flywheel.api.visual.TickableVisual;
import dev.engine_room.flywheel.api.visual.Visual;
import dev.engine_room.flywheel.api.visualization.*;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.TerrainMode;
import dev.engine_room.flywheel.backend.compile.ShaderWarmup;
import dev.engine_room.flywheel.backend.engine.*;
#if MC >= 26.3
import dev.engine_room.flywheel.backend.engine.indirect.ClassicSky;
import dev.engine_room.flywheel.compat.main.LoaderLevelEffects;
#endif
import dev.engine_room.flywheel.backend.engine.terrain.GuestTerrainGate;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainDispatcher;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainDispatchers;
import dev.engine_room.flywheel.impl.*;
import dev.engine_room.flywheel.impl.compat.DistantHorizonsCompat;
import dev.engine_room.flywheel.impl.compat.SodiumCompat;
import dev.engine_room.flywheel.impl.compat.VoxyCompat;
import dev.engine_room.flywheel.impl.extension.LevelExtension;
import dev.engine_room.flywheel.impl.sodium.TerrainCullGate;
import dev.engine_room.flywheel.impl.task.Flag;
import dev.engine_room.flywheel.impl.task.FlwTaskExecutor;
import dev.engine_room.flywheel.impl.task.TaskExecutorImpl;
import dev.engine_room.flywheel.impl.visual.*;
import dev.engine_room.flywheel.impl.visualization.storage.BlockEntityStorage;
import dev.engine_room.flywheel.impl.visualization.storage.EffectStorage;
import dev.engine_room.flywheel.impl.visualization.storage.EntityStorage;
import dev.engine_room.flywheel.lib.task.IfElsePlan;
import dev.engine_room.flywheel.lib.task.MapContextPlan;
import dev.engine_room.flywheel.lib.task.NestedPlan;
import dev.engine_room.flywheel.lib.task.SimplePlan;
import dev.engine_room.flywheel.lib.util.LevelAttached;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2ObjectArrayMap;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.Vec3i;
import net.minecraft.server.level.BlockDestructionProgress;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.SortedSet;

/**
 * A manager class for a single level where visualization is supported.
 */
public class VisualizationManagerImpl implements VisualizationManager {
    private static final LevelAttached<VisualizationManagerImpl> MANAGERS = new LevelAttached<>(
            VisualizationManagerImpl::new, VisualizationManagerImpl::delete);
    // Hooks resolve the client level's manager many times a frame.
    private static volatile @Nullable VisualizationManagerImpl lastLookup;

    private final TaskExecutorImpl taskExecutor;
    private final DistanceUpdateLimiterImpl frameLimiter;
    private final RenderDispatcherImpl renderDispatcher = new RenderDispatcherImpl();
    private final LevelAccessor level;
    private final VisualManagerImpl<BlockEntity, BlockEntityStorage> blockEntities;
    private final VisualManagerImpl<Entity, EntityStorage> entities;
    private final VisualManagerImpl<Effect, EffectStorage> effects;
    private final BerTranslucentCapture berTranslucent = new BerTranslucentCapture();
    private final Flag frameFlag = new Flag("frame");
    private final Flag tickFlag = new Flag("tick");
    private final Runnable frameCompletion = () -> signal(frameFlag);
    private final Runnable tickCompletion = () -> signal(tickFlag);
    // VisualizationManagerImpl can (and should!) be constructed off of the main thread, but it may be
    // difficult for engines to avoid OpenGL calls which would not be safe. Shove all the init logic
    // that depends on engine construction into here, and defer until we get invoked on the main thread.
    @Nullable
    private LateInit lateInit;
    private @Nullable TerrainDispatcher terrainDrawDispatcher;
    @Nullable
    private RenderContext lastFrameCtx;
    private final @Nullable FarVisuals farVisuals;
    private boolean farFramePending;
    private boolean earlyFarWork;
    private volatile boolean deleted;

    #if MC < 26.3
    private boolean oitDeferred;
    private boolean oitDeferredSodium;
    @Nullable
    private ChunkSectionsToRender deferredChunks;
    @Nullable
    private GpuSampler deferredSampler;
    @Nullable
    private SodiumTerrainOitReplay deferredTerrain;
    @Nullable
    private SodiumWorldRenderer deferredSodiumRenderer;
    @Nullable
    private ChunkRenderMatrices deferredSodiumMatrices;
    private double deferredSodiumX;
    private double deferredSodiumY;
    private double deferredSodiumZ;
    private boolean runningDeferredFallback;
    #endif

    private VisualizationManagerImpl(LevelAccessor level) {
        this.level = level;
        taskExecutor = FlwTaskExecutor.get();
        frameLimiter = createUpdateLimiter();

        blockEntities = new VisualManagerImpl<>(new BlockEntityStorage());
        entities = new VisualManagerImpl<>(new EntityStorage());
        effects = new VisualManagerImpl<>(new EffectStorage());

        if (level instanceof Level l) {
            LevelExtension.getAllLoadedEntities(l)
                          .forEach(entities::queueAdd);
            farVisuals = FarVisuals.of(l);
            blockEntities.getStorage().farVisuals(farVisuals, this::renderOrigin);
        } else {
            farVisuals = null;
        }
    }

    public @Nullable FarVisuals farVisuals() {
        return farVisuals;
    }

    /**
     * A chunk arrived from the server, its block entities created. Render thread.
     */
    public void onChunkLoaded(LevelChunk chunk) {
        if (farVisuals != null) {
            farVisuals.chunkLoaded(chunk);
        }
    }

    /**
     * A chunk leaves the client, its block entities' removal about to be queued. Render thread.
     */
    public void onChunkDropping(LevelChunk chunk) {
        if (farVisuals == null) {
            return;
        }
        farVisuals.chunkDropping(chunk.getPos());
        chunk.getBlockEntities().forEach((pos, blockEntity) -> {
            Visual visual = blockEntities.getStorage().visualAtPos(pos.asLong());
            if (visual != null && FarVisuals.keeps(visual, blockEntity.getBlockState())) {
                farVisuals.dropping(pos);
            }
        });
    }

    public static boolean supportsVisualization(@Nullable LevelAccessor level) {
        if (!BackendManager.isBackendOn() || level == null || !level.isClientSide()) {
            return false;
        }

        if (level instanceof VisualizationLevel flywheelLevel && flywheelLevel.supportsVisualization()) {
            return true;
        }

        return level == Minecraft.getInstance().level;
    }

    @Nullable
    public static VisualizationManagerImpl get(@Nullable LevelAccessor level) {
        if (!supportsVisualization(level)) {
            return null;
        }

        return lookup(level);
    }

    private static VisualizationManagerImpl lookup(LevelAccessor level) {
        var last = lastLookup;
        if (last != null && last.level == level) {
            return last;
        }
        var manager = MANAGERS.get(level);
        lastLookup = manager;
        // delete() may have cleared the memo between the two lines above.
        if (manager.deleted) {
            lastLookup = null;
        }
        return manager;
    }

    public static VisualizationManagerImpl getOrThrow(@Nullable LevelAccessor level) {
        if (!supportsVisualization(level)) {
            throw new IllegalStateException(
                    "Cannot retrieve visualization manager when visualization is not supported by level '" + level + "'!");
        }

        return lookup(level);
    }

    // TODO: Consider making these reset actions reuse the existing game objects instead of re-adding them
    //  potentially by keeping the same VisualizationManagerImpl and deleting the engine and visuals but not the game objects
    public static void reset(LevelAccessor level) {
        MANAGERS.remove(level);
    }

    public static void resetAll() {
        MANAGERS.reset();
    }

    private LateInit lateInit() {
        if (lateInit == null) {
            lateInit = new LateInit(level);
        }

        return lateInit;
    }

    private DistanceUpdateLimiterImpl createUpdateLimiter() {
        if (FlwConfig.INSTANCE.limitUpdates()) {
            return new BandedPrimeLimiter();
        } else {
            return new NonLimiter();
        }
    }

    @Override
    public Vec3i renderOrigin() {
        if (lateInit == null) {
            return Vec3i.ZERO;
        } else {
            return lateInit.engine.renderOrigin();
        }
    }

    @Override
    public VisualManager<BlockEntity> blockEntities() {
        return blockEntities;
    }

    @Override
    public VisualManager<Entity> entities() {
        return entities;
    }

    @Override
    public VisualManager<Effect> effects() {
        return effects;
    }

    @Override
    public RenderDispatcher renderDispatcher() {
        return renderDispatcher;
    }

    public BerTranslucentCapture berTranslucent() {
        return berTranslucent;
    }

    /**
     * The engine with this frame's plan synced, for a host pass drawing before the post-opaque seam (Iris runs its
     * shadow pass while building the frame graph). {@code null} before the first frame.
     */
    public @Nullable EngineImpl syncFrameEngine() {
        if (lastFrameCtx == null) {
            return null;
        }
        syncFrame();
        return getEngineImpl();
    }

    /**
     * Joins live updates before a LoD host consumes retained geometry, only when either side has work. Render thread.
     */
    public void prepareFarFrame() {
        if (!farFramePending || !earlyFarWork) return;
        syncFrame();
    }

    private void syncFrame() {
        taskExecutor.syncUntil(frameFlag::isRaised);
        if (farFramePending) {
            farVisuals.render(lastFrameCtx, renderOrigin());
            farFramePending = false;
        }
    }

    public boolean isShaderPackGuest() {
        return lateInit != null && lateInit.engine instanceof EngineImpl impl && impl.drawManager().isShaderPackGuest();
    }

    /**
     * Begin execution of the tick plan.
     */
    public void tick() {
        // Make sure we're done with any prior frame or tick to avoid racing.
        taskExecutor.syncUntil(frameFlag::isRaised);
        frameFlag.lower();

        taskExecutor.syncUntil(tickFlag::isRaised);
        tickFlag.lower();

        lateInit().tickPlan.execute(taskExecutor, TickableVisualContextImpl.INSTANCE, tickCompletion);
        if (farVisuals != null && lastFrameCtx != null) {
            farVisuals.tick(lastFrameCtx.camera().position());
        }
    }

    /**
     * Begin execution of the frame plan.
     */
    private void beginFrame(RenderContext context) {
        lastFrameCtx = context;
        DistantHorizonsCompat.syncStaticContainers();

        // Make sure we're done with the last tick.
        // Note we don't lower here because many frames may happen per tick.
        taskExecutor.syncUntil(tickFlag::isRaised);

        frameFlag.lower();

        frameLimiter.tick();

        SceneOcclusion.of(context.camera().entity().level()).beginFrame(context);
        if (farVisuals != null) {
            farFramePending = true;
            earlyFarWork = (DistantHorizonsCompat.ACTIVE || VoxyCompat.ACTIVE)
                    && (farVisuals.size() != 0 || blockEntities.visualCount() != 0
                    || blockEntities.hasQueuedTransactions()
                    || FarVisualRegistry.hasProviders() && FarVisuals.available());
        }
        lateInit().framePlan.execute(taskExecutor, context, frameCompletion);
    }

    // Raised in the plan's completion callback rather than a trailing plan stage: no extra task hop before the
    // wake reaches the render thread's syncUntil.
    private void signal(Flag flag) {
        flag.raise();
        taskExecutor.wakeSync();
    }

    @Override
    @Nullable
    public RenderContext currentFrameContext() {
        return lastFrameCtx;
    }

    /**
     * Draw all visuals of the given type.
     */
    private void render(RenderContext context) {
        syncFrame();
        lateInit().engine.render(context);
        // DH applied its colour before vanilla terrain, without depth; Voxy's hook already composited.
        if (farVisuals != null) {
            farVisuals.drawStaticMain(context);
            farVisuals.drawMain();
        }
    }

    private boolean renderOit(RenderContext context, @Nullable ChunkSectionsToRender chunks,
                              @Nullable BerTranslucentCapture ber,
                              #if MC < 26.3 @Nullable FabulousCaptures fabulous, #endif
                              @Nullable SodiumTerrainOitReplay terrain) {
        Engine engine = lateInit().engine;
        if (engine instanceof EngineImpl impl) {
            return impl.renderOit(context, chunks, ber, #if MC < 26.3 fabulous, #endif terrain);
        }
        engine.renderOit(context);
        return false;
    }

    #if MC < 26.3
    private boolean renderOit(RenderContext context, @Nullable ChunkSectionsToRender chunks,
                              @Nullable BerTranslucentCapture ber, @Nullable SodiumTerrainOitReplay terrain) {
        return renderOit(context, chunks, ber, null, terrain);
    }
    #endif

    private boolean runOitChain(RenderContext ctx, @Nullable ChunkSectionsToRender chunks,
                                @Nullable SodiumTerrainOitReplay terrain, boolean rotateTerrainRing) {
        // Looking up at the sky often leaves no translucent quads. Both vanilla's chunk group and Sodium's
        // replay can then be null, but the visuals still write depth before vanilla draws clouds and weather.
        boolean ownsTerrain = BackendConfig.INSTANCE.terrainMode().compositesTranslucent()
                && (!SodiumCompat.ACTIVE || terrainDrawDispatcher != null);
        #if MC < 26.3
        boolean captureSky = ownsTerrain && lateInit().engine instanceof EngineImpl impl
                && impl.drawManager().hasTranslucentInstances();
        FabulousCaptures fabulous = FabulousReroute.capture(ctx, captureSky);
        #else
        if (ownsTerrain) {
            ClassicSky.begin(LoaderLevelEffects.vanillaOwnsClouds(), LoaderLevelEffects.vanillaOwnsWeather());
        }
        #endif
        boolean composited;
        try {
            composited = renderOit(ctx, chunks, berTranslucent, #if MC < 26.3 fabulous, #endif terrain);
        } finally {
            berTranslucent.clear();
            if (rotateTerrainRing && terrainDrawDispatcher != null) {
                terrainDrawDispatcher.endFrame();
            }
        }
        #if MC < 26.3
        FabulousReroute.onComposited(composited);
        #endif
        return composited;
    }

    #if MC >= 26.3
    /**
     * Prepared native producers stay live until the chain completes; only this boundary rotates the terrain ring.
     */
    public boolean renderNativeTranslucentOit(NativeOitReplay replay) {
        boolean sodium = SodiumCompat.ACTIVE;
        SodiumTerrainOitReplay terrain = sodium && BackendConfig.INSTANCE.terrainMode().compositesTranslucent()
                && terrainDrawDispatcher != null ? terrainDrawDispatcher.translucentOitReplay() : null;
        replay.setTerrain(terrain);
        try {
            return ((EngineImpl) lateInit().engine).renderNativeOit(replay);
        } finally {
            replay.setTerrain(null);
            berTranslucent.clear();
            if (sodium && terrainDrawDispatcher != null) terrainDrawDispatcher.endFrame();
        }
    }
    #endif

    /**
     * Vanilla translucent-seam entry: {@code true} iff the engine composited or the chain deferred.
     */
    public boolean renderTranslucentOit(@Nullable ChunkSectionsToRender chunks, @Nullable GpuSampler sampler) {
        RenderContext ctx = lastFrameCtx;
        if (ctx == null) {
            return false;
        }
        if (isShaderPackGuest()) {
            renderOit(ctx, null, null, null);
            return false;
        }
        #if MC < 26.3
        if (runningDeferredFallback) {
            return false;
        }
        if (FabulousLayerTargets.windowOpen()) {
            oitDeferred = true;
            oitDeferredSodium = false;
            deferredChunks = chunks;
            deferredSampler = sampler;
            deferredTerrain = null;
            return true;
        }
        #endif
        if (!BackendConfig.INSTANCE.terrainMode().compositesTranslucent()) {
            runOitChain(ctx, null, null, false);
            return false;
        }
        return runOitChain(ctx, chunks, null, false);
    }

    /**
     * Sodium translucent-seam entry: {@code true} iff the engine owns and composited the terrain.
     */
    public boolean renderTranslucentOitSodium(SodiumWorldRenderer renderer, ChunkRenderMatrices matrices,
                                              double x, double y, double z, GpuSampler sampler) {
        RenderContext ctx = lastFrameCtx;
        if (ctx == null) {
            return false;
        }
        if (isShaderPackGuest()) {
            // The guest OIT chain accumulates terrain alongside the instance producers, so one composite resolves
            // both; without terrain it stays out and Sodium draws its own sorted translucent.
            SodiumTerrainOitReplay guestTerrain = GuestTerrainGate.ownsTerrain() && terrainDrawDispatcher != null
                    ? terrainDrawDispatcher.translucentOitReplay() : null;
            return renderOit(ctx, null, null, guestTerrain);
        }
        #if MC < 26.3
        if (runningDeferredFallback) {
            return false;
        }
        if (FabulousLayerTargets.windowOpen()) {
            oitDeferred = true;
            oitDeferredSodium = true;
            deferredChunks = null;
            deferredTerrain = terrainDrawDispatcher == null ? null : terrainDrawDispatcher.translucentOitReplay();
            deferredSodiumRenderer = renderer;
            deferredSodiumMatrices = matrices;
            deferredSodiumX = x;
            deferredSodiumY = y;
            deferredSodiumZ = z;
            deferredSampler = sampler;
            // Cancel unconditionally: with the window open the transparency post-chain target is null, so
            // Sodium's own draw would NPE.
            return true;
        }
        #endif
        if (!BackendConfig.INSTANCE.terrainMode().compositesTranslucent()) {
            runOitChain(ctx, null, null, true);
            return false;
        }
        SodiumTerrainOitReplay terrain =
                terrainDrawDispatcher == null ? null : terrainDrawDispatcher.translucentOitReplay();
        boolean engineOwnsTerrain = terrain != null;
        boolean composited = runOitChain(ctx, null, terrain, true);
        return engineOwnsTerrain && composited;
    }

    #if MC < 26.3
    /**
     * @return whether a deferred chain ran.
     */
    public boolean runDeferredTranslucentOit() {
        if (!oitDeferred) {
            return false;
        }
        oitDeferred = false;
        boolean sodium = oitDeferredSodium;
        ChunkSectionsToRender chunks = deferredChunks;
        GpuSampler sampler = deferredSampler;
        SodiumTerrainOitReplay terrain = deferredTerrain;
        SodiumWorldRenderer sodiumRenderer = deferredSodiumRenderer;
        ChunkRenderMatrices sodiumMatrices = deferredSodiumMatrices;
        double sodiumX = deferredSodiumX;
        double sodiumY = deferredSodiumY;
        double sodiumZ = deferredSodiumZ;
        deferredChunks = null;
        deferredSampler = null;
        deferredTerrain = null;
        deferredSodiumRenderer = null;
        deferredSodiumMatrices = null;

        RenderContext ctx = lastFrameCtx;
        if (ctx == null) {
            return false;
        }
        boolean composited = runOitChain(ctx, chunks, terrain, sodium);
        if (ImplDebugFlags.FABULOUS_LAYER_VIEW) {
            var main = Minecraft.getInstance().gameRenderer.mainRenderTarget();
            FabulousLayerTargets.debugBlit(main.getColorTextureView(), main.getDepthTextureView());
        }
        // KNOWN CRASH, deliberately unguarded: Sodium's translucent pass target may already be null at this
        // deferred hook, so the redraw below can NPE -- fail fast; frame state is suspect after a chain failure.
        if (!composited) {
            runningDeferredFallback = true;
            try {
                if (!sodium && chunks != null && sampler != null) {
                    chunks.renderGroup(ChunkSectionLayerGroup.TRANSLUCENT, sampler);
                } else if (sodium && terrain != null && sodiumRenderer != null && sodiumMatrices != null && sampler != null) {
                    sodiumRenderer.drawChunkLayer(ChunkSectionLayerGroup.TRANSLUCENT, sodiumMatrices, sodiumX, sodiumY,
                            sodiumZ, sampler);
                }
            } finally {
                runningDeferredFallback = false;
            }
        }
        return true;
    }
    #endif

    /**
     * Iris shadow-pass terrain seam: {@code true} iff the engine drew it (so Sodium's own draw is cancelled).
     */
    public boolean renderShadowTerrain(ChunkRenderMatrices matrices, RenderSectionManager sectionManager) {
        if (ShaderWarmup.pending() || !GuestTerrainGate.ownsShadowTerrain() || terrainDrawDispatcher == null
                || !BackendConfig.INSTANCE.terrainMode().ownsOpaque() || !BackendManagerImpl.isGpuDriven()) {
            return false;
        }
        return terrainDrawDispatcher.drawShadowTerrain(matrices, sectionManager);
    }

    public boolean renderOpaqueSolidTerrain(ChunkRenderMatrices matrices, RenderSectionManager sectionManager) {
        // Terrain is the one seam a guest may still own; the OIT/BER captures above stay inert either way.
        // Pending: the engine's pipelines await their warm-up; Sodium draws until then.
        if (ShaderWarmup.pending() || isShaderPackGuest() && !GuestTerrainGate.ownsTerrain()) {
            return false;
        }
        TerrainMode terrainMode = BackendConfig.INSTANCE.terrainMode();
        boolean opaqueMdi = terrainMode.ownsOpaque();
        // Mode OFF: leave all terrain to Sodium; unpublish so the hooks go
        // inert (else staging rings overflow).
        if (terrainMode == TerrainMode.OFF) {
            if (terrainDrawDispatcher != null) {
                terrainDrawDispatcher.unpublishRegistry();
            }
            return false;
        }
        if (!TerrainDispatchers.isSupported()) {
            TerrainDispatchers.logUnsupportedOnce();
            return false;
        }
        if (terrainDrawDispatcher == null) {
            try {
                terrainDrawDispatcher = TerrainDispatchers.create();
            } catch (RuntimeException e) {
                TerrainDispatchers.disableAfterInitFailure(e);
                return false;
            }
            FlwImpl.LOGGER.info("Flywheel terrain engaged: backend={}, terrainMode={}",
                    BackendManagerImpl.getBackendString(), terrainMode);
            if (isShaderPackGuest()) {
                FlwImpl.LOGGER.warn("Terrain guest is EXPERIMENTAL. Translucent terrain joins the engine's OIT "
                        + "chain only where the pack declares an OIT contract; otherwise the shaderpack keeps its "
                        + "own sorted draw. Set terrain mode off to hand terrain back.");
            }
        }

        boolean gpuDriven = BackendManagerImpl.isGpuDriven();

        if (opaqueMdi && gpuDriven) {
            terrainDrawDispatcher.publishRegistry();
            // SODIUM_CULL arm: the extract seam cancelled Sodium's render-list build; hand the dispatcher the
            // loaded regions to self-enumerate (same FULL-only/GL-only predicate, so the halves cannot diverge).
            Collection<RenderRegion> selfEnum = TerrainCullGate.shouldCancelSodiumCull()
                    ? ((RenderSectionManagerAccessor) sectionManager).flywheel$getRegions().getLoadedRegions()
                    : null;
            return terrainDrawDispatcher.drawOpaqueSolid(matrices, sectionManager, selfEnum);
        }

        if (!terrainMode.compositesTranslucent()) {
            terrainDrawDispatcher.unpublishRegistry();
            return false;
        }

        if (gpuDriven) {
            terrainDrawDispatcher.publishRegistry();
            terrainDrawDispatcher.prepareResidentTranslucent(matrices, sectionManager);
        } else {
            terrainDrawDispatcher.unpublishRegistry();
            terrainDrawDispatcher.captureTranslucentArena(matrices, sectionManager);
        }
        return false;
    }

    private void renderCrumbling(RenderContext context,
                                 Long2ObjectOpenHashMap<SortedSet<BlockDestructionProgress>> destructionProgress) {
        if (destructionProgress.isEmpty()) {
            return;
        }

        // Port: CrumblingOwners can route several destroyed positions to one visual; it cracks once, at the max.
        Reference2ObjectArrayMap<BlockEntityVisual<?>, BlockDestructionProgress> byVisual = new Reference2ObjectArrayMap<>();
        var it = destructionProgress.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            var entry = it.next();
            var set = entry.getValue();
            if (set == null || set.isEmpty()) {
                // Nothing to do if there's no crumbling.
                continue;
            }

            var visual = blockEntities.getStorage().visualAtPos(entry.getLongKey());

            if (visual == null) {
                BlockPos owner = CrumblingOwners.ownerOf(level, BlockPos.of(entry.getLongKey()));
                if (owner != null) {
                    visual = blockEntities.getStorage().visualAtPos(owner.asLong());
                }
            }

            if (visual == null) {
                // The block doesn't have a visual, this is probably the common case.
                continue;
            }

            var maxDestruction = set.last();
            var prior = byVisual.get(visual);
            if (prior == null || prior.getProgress() < maxDestruction.getProgress()) {
                byVisual.put(visual, maxDestruction);
            }
        }

        List<Engine.CrumblingBlock> crumblingBlocks = new ArrayList<>();

        var iterator = byVisual.reference2ObjectEntrySet().fastIterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            List<Instance> instances = new ArrayList<>();

            entry.getKey().collectCrumblingInstances(instance -> {
                if (instance != null) {
                    instances.add(instance);
                }
            });

            if (instances.isEmpty()) {
                // The visual doesn't want to render anything crumbling.
                continue;
            }

            var maxDestruction = entry.getValue();

            crumblingBlocks.add(
                    new CrumblingBlockImpl(maxDestruction.getPos(), maxDestruction.getProgress(), instances));
        }

        if (!crumblingBlocks.isEmpty()) {
            lateInit().engine.renderCrumbling(context, crumblingBlocks);
        }
    }

    public void onLightUpdate(SectionPos sectionPos, LightLayer layer) {
        long longPos = sectionPos.asLong();
        lateInit().engine.onLightUpdate(longPos, layer);
        blockEntities.onLightUpdate(longPos);
        entities.onLightUpdate(longPos);
        effects.onLightUpdate(longPos);
    }

    public void onBlockChanged(BlockPos pos) {
        if (lateInit != null) lateInit.engine.onBlockChanged(pos);
    }

    public void onChunkChanged(int chunkX, int chunkZ) {
        if (lateInit != null) lateInit.engine.onChunkChanged(chunkX, chunkZ);
    }

    /**
     * True iff any storage holds a {@code LightUpdatedVisual} in this section.
     */
    public boolean isAnyLightUpdatedSection(long sectionPos) {
        return blockEntities.hasLightUpdatedVisualIn(sectionPos)
                || entities.hasLightUpdatedVisualIn(sectionPos)
                || effects.hasLightUpdatedVisualIn(sectionPos);
    }

    /**
     * Free all acquired resources and delete this manager.
     */
    private void delete() {
        deleted = true;
        lastLookup = null;

        // Just finish everything. This may include the work of others but that's okay.
        taskExecutor.syncPoint();

        // Now clean up.
        blockEntities.invalidate();
        entities.invalidate();
        effects.invalidate();
        if (lateInit != null) {
            lateInit.engine.delete();
        }
        if (terrainDrawDispatcher != null) {
            terrainDrawDispatcher.delete();
            terrainDrawDispatcher = null;
        }
        #if MC < 26.3
        FabulousLayerTargets.delete();
        #endif
    }

    /**
     * Expose the raw engine, iff it has been initialized and is a default Flywheel engine.
     * <p>For debug information gathering only.
     */
    @Nullable
    public EngineImpl getEngineImpl() {
        if (lateInit == null) {
            return null;
        }
        var engine = lateInit.engine;
        if (engine instanceof EngineImpl engineImpl) {
            return engineImpl;
        }
        return null;
    }

    private record CrumblingBlockImpl(BlockPos pos, int progress,
                                      List<Instance> instances) implements Engine.CrumblingBlock {
    }

    private class LateInit {
        private final Engine engine;
        // The visual update plan joins before the next frame can reuse these. Render contexts keep their own matrices.
        private final Matrix4f visualViewProjection = new Matrix4f();
        private final FrustumIntersection visualFrustum = new FrustumIntersection();

        private final Plan<RenderContext> framePlan;
        private final Plan<TickableVisual.Context> tickPlan;

        private LateInit(LevelAccessor level) {
            engine = BackendManager.currentBackend().createEngine(level);

            var visualizationContext = engine.createVisualizationContext();

            // External engines can discard their instance storage when switching origins.
            boolean preserveInstances = engine instanceof EngineImpl;
            var changeOrigin = NestedPlan.of(
                    blockEntities.getStorage().renderOriginChangedPlan(visualizationContext, preserveInstances),
                    entities.getStorage().renderOriginChangedPlan(visualizationContext, preserveInstances),
                    effects.getStorage().renderOriginChangedPlan(visualizationContext, preserveInstances));

            var update = MapContextPlan.map(this::createVisualFrameContext)
                                       .to(NestedPlan.of(blockEntities.framePlan(visualizationContext),
                                               entities.framePlan(visualizationContext),
                                               effects.framePlan(visualizationContext)));

            Plan<RenderContext> engineFrame = engine.createFramePlan();
            List<Plan<RenderContext>> contributors = FramePlanContributor.all();
            Plan<RenderContext> enginePhase;
            if (contributors.isEmpty()) {
                enginePhase = engineFrame;
            } else {
                @SuppressWarnings("unchecked")
                Plan<RenderContext>[] parallel = new Plan[1 + contributors.size()];
                parallel[0] = engineFrame;
                for (int i = 0; i < contributors.size(); i++) {
                    parallel[i + 1] = contributors.get(i);
                }
                enginePhase = NestedPlan.of(parallel);
            }

            var updateLightSections = SimplePlan.<RenderContext>of(() -> {
                var out = new LongOpenHashSet();
                out.addAll(blockEntities.gpuLightSections());
                out.addAll(entities.gpuLightSections());
                out.addAll(effects.gpuLightSections());
                engine.lightSections(out);
            });
            var prepareEngine = IfElsePlan.<RenderContext>on(() -> blockEntities.areGpuLightSectionsDirty()
                            || entities.areGpuLightSectionsDirty() || effects.areGpuLightSectionsDirty())
                    .ifTrue(updateLightSections.then(enginePhase))
                    .ifFalse(enginePhase)
                    .plan();

            // Retained dynamic visuals publish their new relative poses in this frame's regular update.
            framePlan = IfElsePlan.on((RenderContext ctx) -> engine.updateRenderOrigin(ctx.camera()))
                                  .ifTrue(changeOrigin.then(update))
                                  .ifFalse(update)
                                  .plan()
                                  .then(prepareEngine);

            tickPlan = NestedPlan.of(blockEntities.tickPlan(visualizationContext),
                    entities.tickPlan(visualizationContext), effects.tickPlan(visualizationContext));
        }

        private DynamicVisual.Context createVisualFrameContext(RenderContext ctx) {
            Vec3i renderOrigin = engine.renderOrigin();
            var cameraPos = ctx.camera().position();

            visualViewProjection.set(ctx.viewProjection()).translate((float) (renderOrigin.getX() - cameraPos.x),
                    (float) (renderOrigin.getY() - cameraPos.y), (float) (renderOrigin.getZ() - cameraPos.z));
            visualFrustum.set(visualViewProjection);

            return new DynamicVisualContextImpl(ctx.camera(), visualFrustum, ctx.partialTick(), frameLimiter);
        }
    }

    private class RenderDispatcherImpl implements RenderDispatcher {
        @Override
        public void onStartLevelRender(RenderContext ctx) {
            SodiumCompat.markAnimatedSprites();
            beginFrame(ctx);
        }

        @Override
        public void afterEntities(RenderContext ctx) {
            render(ctx);
        }

        @Override
        public void afterTranslucent(RenderContext ctx) {
            renderOit(ctx, null, null, null);
        }

        @Override
        public void beforeCrumbling(RenderContext ctx,
                                    Long2ObjectOpenHashMap<SortedSet<BlockDestructionProgress>> destructionProgress) {
            renderCrumbling(ctx, destructionProgress);
        }
    }
}
