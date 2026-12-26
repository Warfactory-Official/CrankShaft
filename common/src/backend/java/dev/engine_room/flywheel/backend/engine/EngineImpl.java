package dev.engine_room.flywheel.backend.engine;

import dev.engine_room.flywheel.api.backend.BackendManager;
import dev.engine_room.flywheel.api.backend.Engine;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.api.compute.GpuCompute;
import dev.engine_room.flywheel.api.instance.Instance;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.instance.Instancer;
import dev.engine_room.flywheel.api.instance.InstancerProvider;
import dev.engine_room.flywheel.api.model.Model;
import dev.engine_room.flywheel.api.task.Plan;
import dev.engine_room.flywheel.api.visualization.VisualEmbedding;
import dev.engine_room.flywheel.api.visualization.VisualizationContext;
import dev.engine_room.flywheel.backend.BackendRecovery;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.GpuTimer;
import dev.engine_room.flywheel.backend.compile.ProgramAvailability;
import dev.engine_room.flywheel.backend.compile.RenderPipelineCompiler;
import dev.engine_room.flywheel.backend.compile.ShaderWarmup;
import dev.engine_room.flywheel.backend.compile.VkAsyncBuilds;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.engine.compute.ComputeScheduler;
import dev.engine_room.flywheel.backend.engine.compute.GpuComputeImpl;
import dev.engine_room.flywheel.backend.engine.embed.*;
import dev.engine_room.flywheel.backend.engine.uniform.Uniforms;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.lib.util.RendererReloadCache;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

public class EngineImpl implements Engine {
    private final DrawManager<? extends AbstractInstancer<?>> drawManager;
    private final int sqrMaxOriginDistance;
    private final EnvironmentStorage environmentStorage;
    private final LightStorage lightStorage;
    private final FaceCulling faceCulling;
    private final boolean constantAmbientLight;
    private final Matrix4f originView = new Matrix4f();

    private BlockPos renderOrigin = BlockPos.ZERO;

    public EngineImpl(LevelAccessor level, DrawManager<? extends AbstractInstancer<?>> drawManager,
                      int maxOriginDistance) {
        this.drawManager = drawManager;
        sqrMaxOriginDistance = maxOriginDistance * maxOriginDistance;
        environmentStorage = new EnvironmentStorage();
        lightStorage = new LightStorage(level);
        faceCulling = new FaceCulling(drawManager, level);
        drawManager.faceCulling(faceCulling);
        ComputeScheduler compute = drawManager.compute();
        if (compute != null) compute.level(level);
        constantAmbientLight = level.dimensionType()
                                    .cardinalLightType() == CardinalLighting.Type.NETHER;
    }

    @Override
    public VisualizationContext createVisualizationContext() {
        return new VisualizationContextImpl();
    }

    @Override
    public Plan<RenderContext> createFramePlan() {
        return drawManager.createFramePlan().and(lightStorage.createFramePlan());
    }

    @Override
    public Vec3i renderOrigin() {
        return renderOrigin;
    }

    @Override
    public boolean updateRenderOrigin(Camera camera) {
        Vec3 cameraPos = camera.position();
        double dx = renderOrigin.getX() - cameraPos.x;
        double dy = renderOrigin.getY() - cameraPos.y;
        double dz = renderOrigin.getZ() - cameraPos.z;
        double distanceSqr = dx * dx + dy * dy + dz * dz;

        if (distanceSqr <= sqrMaxOriginDistance) {
            return false;
        }

        renderOrigin = BlockPos.containing(cameraPos);
        // Face tests and their chunk watches are in world space. Actual pose and block changes
        // still enter the usual dirty queues, including changes made earlier in this tick.
        drawManager.onRenderOriginChanged();
        environmentStorage.resetMotionHistory();
        return true;
    }

    @Override
    public void lightSections(LongSet sections) {
        lightStorage.sections(sections);
    }

    @Override
    public void onLightUpdate(long sectionPos, LightLayer _) {
        lightStorage.onLightUpdate(sectionPos);
    }

    @Override
    public void onBlockChanged(BlockPos pos) {
        faceCulling.invalidate(pos.getX() >> 4, pos.getZ() >> 4);
    }

    @Override
    public void onChunkChanged(int chunkX, int chunkZ) {
        faceCulling.invalidate(chunkX, chunkZ);
    }

    @Override
    public void render(RenderContext context) {
        // Released or unwarmed programs (ShaderWarmup.pending): the reload overlay's or a fallback's frames draw none.
        if (ShaderWarmup.pending()) return;
        // 26.2: raw restore desynchronizes Mojang RHI caches.
        try {
            RenderPipelineCompiler.poll();
            VkAsyncBuilds.poll();
            OitInstanceCoverage.beginFrame();
            Uniforms.update(context);
            GpuTimer.beginFrame();
            environmentStorage.flush();
            faceCulling.flush(context.modelView(), renderOrigin);
            drawManager.render(lightStorage, environmentStorage, renderOriginModelView(context), renderOrigin,
                    constantAmbientLight);
        } catch (BackendUnavailableException e) {
            recoverFailure(e);
        }
    }

    private Matrix4f renderOriginModelView(RenderContext context) {
        Vec3 cameraPos = context.camera()
                                .position();
        return originView.set(context.modelView()).translate(
                (float) (renderOrigin.getX() - cameraPos.x),
                (float) (renderOrigin.getY() - cameraPos.y),
                (float) (renderOrigin.getZ() - cameraPos.z));
    }

    @Override
    public void renderOit(RenderContext context) {
        renderOit(context, null, null, #if MC < 26.3 null, #endif null);
    }

    public boolean renderOit(RenderContext _, @Nullable ChunkSectionsToRender chunks,
                             @Nullable BerTranslucentCapture ber,
                             #if MC < 26.3 @Nullable FabulousCaptures fabulous, #endif
                             @Nullable SodiumTerrainOitReplay terrain) {
        if (ShaderWarmup.pending()) return false;
        OitInstanceCoverage.seam();
        try {
            return drawManager.renderOit(lightStorage, environmentStorage, chunks, ber,
                    #if MC < 26.3 fabulous, #endif terrain);
        } catch (BackendUnavailableException e) {
            recoverFailure(e);
            return false;
        }
    }

    public boolean renderNativeOit(NativeOitReplay replay) {
        OitInstanceCoverage.seam();
        return drawManager.renderNativeOit(lightStorage, environmentStorage, replay);
    }

    @Override
    public void renderCrumbling(RenderContext _, List<CrumblingBlock> crumblingBlocks) {
        if (ShaderWarmup.pending()) return;
        try {
            drawManager.renderCrumbling(crumblingBlocks);
        } catch (BackendUnavailableException e) {
            recoverFailure(e);
        }
    }

    @Override
    public void delete() {
        faceCulling.clear();
        drawManager.delete();
        lightStorage.delete();
        environmentStorage.delete();
    }

    protected void recoverFailure(BackendUnavailableException failure) {
        if (Boolean.getBoolean("crankshaft.shader.strict")) throw failure;
        if (failure instanceof ProgramAvailability.Failure featureFailure
                && ProgramAvailability.allows(featureFailure.feature())) {
            ProgramAvailability.reject(featureFailure.feature(), featureFailure);
            // The level-renderer reload warms the replacement program set off this draw's stack.
            ShaderWarmup.fallingBack(() -> {
                if (VkContext.isVulkanHost()) {
                    VkPrograms.rejectFeature(featureFailure.feature());
                } else {
                    RendererReloadCache.onReloadLevelRenderer();
                    RenderPipelineCompiler.clearCache();
                }
                Minecraft.getInstance().levelExtractor.allChanged();
            });
            return;
        }
        BackendRecovery.reject(BackendManager.currentBackend(), failure);
        triggerFallback();
    }

    private void triggerFallback() {
        ShaderWarmup.fallingBack(drawManager::triggerFallback);
    }

    public <I extends Instance> Instancer<I> instancer(Environment environment, InstanceType<I> type, Model model,
                                                       int bias) {
        return drawManager.getInstancer(environment, type, model, bias);
    }

    /**
     * Null on backends without compute.
     */
    public @Nullable ComputeScheduler compute() {
        return drawManager.compute();
    }

    /**
     * The compute whose instance blocks draw in {@code environment}.
     */
    public @Nullable GpuCompute compute(Environment environment) {
        ComputeScheduler compute = compute();
        return compute == null ? null : new GpuComputeImpl(compute, environment);
    }

    public EnvironmentStorage environmentStorage() {
        return environmentStorage;
    }

    public LightStorage lightStorage() {
        return lightStorage;
    }

    public DrawManager<? extends AbstractInstancer<?>> drawManager() {
        return drawManager;
    }

    /**
     * Guest tag; {@code 0} = shared context. Visual-creation worker threads.
     */
    public int drawTag(BlockEntity _) {
        return 0;
    }

    public int drawTag(Entity _) {
        return 0;
    }

    private class VisualizationContextImpl implements VisualizationContext, TaggedVisualizationContexts {
        private final InstancerProviderImpl instancerProvider;
        private final @Nullable GpuCompute compute;
        private final int drawTag;
        private final @Nullable ConcurrentHashMap<Integer, VisualizationContextImpl> tagged;

        public VisualizationContextImpl() {
            this(0);
        }

        private VisualizationContextImpl(int drawTag) {
            this.drawTag = drawTag;
            tagged = drawTag == 0 ? new ConcurrentHashMap<>() : null;
            Environment environment = drawTag == 0 ? GlobalEnvironment.INSTANCE : new TaggedEnvironment(drawTag);
            instancerProvider = new InstancerProviderImpl(EngineImpl.this, environment);
            compute = EngineImpl.this.compute(environment);
        }

        @Override
        public VisualizationContext forBlockEntity(BlockEntity blockEntity) {
            return forTag(drawTag(blockEntity));
        }

        @Override
        public VisualizationContext forEntity(Entity entity) {
            return forTag(drawTag(entity));
        }

        private VisualizationContext forTag(int tag) {
            if (tag == 0 || tagged == null) {
                return this;
            }
            return tagged.computeIfAbsent(tag, VisualizationContextImpl::new);
        }

        @Override
        public InstancerProvider instancerProvider() {
            return instancerProvider;
        }

        @Override
        public @Nullable GpuCompute compute() {
            return compute;
        }

        @Override
        public Vec3i renderOrigin() {
            return EngineImpl.this.renderOrigin();
        }

        @Override
        public VisualEmbedding createEmbedding(Vec3i renderOrigin) {
            var out = new EmbeddedEnvironment(EngineImpl.this, renderOrigin, drawTag);
            environmentStorage.track(out);
            return out;
        }
    }
}
