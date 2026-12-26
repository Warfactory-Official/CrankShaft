package dev.engine_room.flywheel.iris.engine;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.textures.FilterMode;
import dev.engine_room.flywheel.api.backend.Engine;
import dev.engine_room.flywheel.api.instance.Instance;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.material.Transparency;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.compile.HeapSupport;
import dev.engine_room.flywheel.backend.compile.LightSmoothness;
import dev.engine_room.flywheel.backend.engine.AbstractInstancer;
import dev.engine_room.flywheel.backend.engine.BerTranslucentCapture;
import dev.engine_room.flywheel.backend.engine.CommonCrumbling;
import dev.engine_room.flywheel.backend.engine.DrawManager;
import dev.engine_room.flywheel.backend.engine.DrawTags;
import dev.engine_room.flywheel.backend.engine.GroupKey;
import dev.engine_room.flywheel.backend.engine.InstancerKey;
import dev.engine_room.flywheel.backend.engine.LightStorage;
import dev.engine_room.flywheel.backend.engine.MaterialEncoder;
import dev.engine_room.flywheel.backend.engine.MaterialRenderState;
import dev.engine_room.flywheel.backend.engine.MaterialSamplers;
import dev.engine_room.flywheel.backend.engine.MeshPool;
import dev.engine_room.flywheel.backend.engine.OitTransparency;
import dev.engine_room.flywheel.backend.engine.RenderPassUniforms;
import dev.engine_room.flywheel.backend.engine.SodiumTerrainOitReplay;
import dev.engine_room.flywheel.backend.engine.compute.ComputeScheduler;
import dev.engine_room.flywheel.backend.engine.embed.EmbeddedEnvironment;
import dev.engine_room.flywheel.backend.engine.embed.EnvironmentStorage;
import dev.engine_room.flywheel.backend.engine.embed.TaggedEnvironment;
import dev.engine_room.flywheel.backend.engine.indirect.InstanceTypeIds;
import dev.engine_room.flywheel.backend.engine.instancing.InstancedDraw;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.impl.BackendManagerImpl;
import dev.engine_room.flywheel.impl.compat.DistantHorizonsCompat;
import dev.engine_room.flywheel.impl.far.FarVisuals;
import dev.engine_room.flywheel.iris.compile.FarLayerIrisBridge;
import dev.engine_room.flywheel.iris.compile.FarLayerMainGuest;
import dev.engine_room.flywheel.iris.compile.GuestBindless;
import dev.engine_room.flywheel.iris.compile.GuestHeap;
import dev.engine_room.flywheel.iris.compile.ParticleFlattenTargets;
import dev.engine_room.flywheel.iris.compile.GuestOit;
import dev.engine_room.flywheel.iris.compile.GuestPipelines;
import dev.engine_room.flywheel.iris.compile.GuestClipDistances;
import dev.engine_room.flywheel.iris.compile.OitPass;
import dev.engine_room.flywheel.iris.compile.PackRole;
import dev.engine_room.flywheel.iris.IndirectCommands;
import dev.engine_room.flywheel.iris.mixin.IrisRenderingPipelineAccessor;
import dev.engine_room.flywheel.lib.memory.MemoryBlock;
import dev.engine_room.flywheel.iris.mixin.ProgramFallbackResolverAccessor;
import dev.engine_room.flywheel.lib.material.SimpleMaterial;
import dev.engine_room.flywheel.lib.util.ShaderWarmupRegistry;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.IrisRenderPass;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shaderpack.properties.PackShadowDirectives;
import net.irisshaders.iris.shadows.ShadowRenderer;
import net.irisshaders.iris.targets.WorldRenderTargets.Phase;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.core.Vec3i;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class GuestPassDrawManager extends DrawManager<GuestInstancer<?>> {
    private final MeshPool meshes = new MeshPool();
    private final GuestVertexExtras extras = new GuestVertexExtras();
    private final RenderPassUniforms uniforms = new RenderPassUniforms();
    private final GuestCulling culling = new GuestCulling();
    private final InstanceArena arena = new InstanceArena();
    private final @Nullable GuestInstanceUploads uploads;
    private final @Nullable GuestComputeDevice computeDevice;
    private final @Nullable ComputeScheduler compute;
    private final GuestBindless.Tables textures = new GuestBindless.Tables();
    private final FarStaticShadows staticShadows = new FarStaticShadows();
    private final List<GuestDraw> draws = new ArrayList<>();
    private int programGeneration;
    private int typeGeneration;
    private LightSmoothness smoothness;
    private final Matrix4f mainView = new Matrix4f();
    private final Matrix4f previousView = new Matrix4f();
    private Vec3i previousOrigin;
    private boolean keepMotionHistory;
    private boolean hasPreviousMotionFrame;
    private GpuBufferSlice motionUniform;
    private final Map<Material, Material> crumblingMaterials = new HashMap<>();
    private final Map<String, List<GpuBufferSlice>> drawBuffers = new HashMap<>();
    private final Matrix4f viewProjection = new Matrix4f();
    private final Matrix4f culledViewProjection = new Matrix4f();
    private final boolean indirect;
    // GuestHeap's answer for the pack this engine was created under.
    private final boolean structs;
    // Whether the current pack's merged programs still have a case for types reading structs.
    private boolean structsDrawn;
    private boolean culled;
    private boolean culledShadow;
    private IrisRenderingPipeline owner;
    private static final int DEPTH_FILL = 3;
    private static final int PARTICLE_FLATTEN = 4;
    private static final int PARTICLE_HANDOFF = 5;
    private Routing routing;
    private boolean fillOit;
    private boolean flatten;
    private GpuBuffer lightSections;
    private GpuBuffer lightLut;
    private GpuBuffer matrices;
    private GpuBuffer previousMatrices;
    private MemoryBlock previousPoses;
    private @Nullable GpuBufferSlice heap;
    private @Nullable GpuBufferSlice previousHeap;
    private boolean dirty;
    private boolean hasOrderIndependent;

    public GuestPassDrawManager(boolean indirect) {
        this.indirect = indirect;
        structs = indirect && GuestHeap.fits((IrisRenderingPipeline) Iris.getPipelineManager().getPipelineNullable());
        uploads = indirect ? new GuestInstanceUploads() : null;
        computeDevice = structs ? GuestComputeDevice.create(arena) : null;
        compute = computeDevice == null ? null : new ComputeScheduler(this, computeDevice.programs(), computeDevice);
        updatePack();
        meshes.extras(extras);
    }

    /**
     * Warm-up: the programs, one Iris pipeline per draw state, that every draw of the seeded registrations takes in the
     * passes {@code pipeline} runs on this tier, crumbling included.
     */
    static void warm(IrisRenderingPipeline pipeline, boolean indirect) {
        var routing = Routing.of(pipeline);
        var access = (IrisRenderingPipelineAccessor) pipeline;
        boolean shadows = pipeline.hasShadowRenderTargets()
                && access.flywheel$pack().flywheel$contractProperties().shadowEnabled();
        boolean shadowTranslucent = shadows && access.flywheel$shadowDirectives().shouldRenderTranslucent();
        boolean flatten = ParticleFlattenTargets.active(pipeline);
        var oit = GuestOit.get(pipeline, false);
        var shadowOit = shadowTranslucent ? GuestOit.get(pipeline, true) : null;
        if (oit != null) oit.warm();
        if (shadowOit != null) shadowOit.warm();
        List<InstanceType<?>> types = HeapSupport.drawn(InstanceTypeIds.snapshot().types(),
                indirect && GuestHeap.fits(pipeline));
        List<Material> materials = ShaderWarmupRegistry.materialStates();
        for (var type : indirect ? Collections.<InstanceType<?>>singletonList(null) : types) {
            for (int embedding = 0; embedding < 2; embedding++) {
                boolean embedded = embedding != 0;
                for (var material : materials) {
                    for (int kind = 0; kind < TaggedEnvironment.KIND_ENTITY_PARTICLES_TRANSLUCENT; kind++) {
                        new WarmDraw(routing, material, kind == 0 ? 0 : TaggedEnvironment.tag(kind, 0), type, embedded,
                                indirect, flatten).passes(shadows, shadowTranslucent, oit, shadowOit);
                    }
                }
                // Translucent particle draws: only materials whose models take that route.
                for (var material : ShaderWarmupRegistry.particlesTranslucentStates()) {
                    new WarmDraw(routing, material,
                            TaggedEnvironment.tag(TaggedEnvironment.KIND_ENTITY_PARTICLES_TRANSLUCENT, 0), type,
                            embedded, indirect, flatten).passes(shadows, shadowTranslucent, oit, shadowOit);
                }
            }
        }
        if (shadows && FarVisuals.available()) FarStaticShadows.warm(materials);
        // Retained emissive records' programs, at the routes drawFarEmissive takes.
        if (DistantHorizonsCompat.ACTIVE && FarVisuals.available() && !FarLayerIrisBridge.hostless(pipeline)) {
            if (routing.deferredEmissive()) GuestPipelines.farLayerEmissive(Phase.OPAQUE, false);
            else {
                GuestPipelines.farLayerEmissive(Phase.TRANSLUCENT, false);
                if (!routing.emissiveLight()) GuestPipelines.farLayerEmissive(Phase.TRANSLUCENT, true);
            }
        }
        // renderCrumbling: any type's instances, never indirect. An unbuilt material stays out of the registry.
        var crumbling = SimpleMaterial.builder();
        for (var material : materials) {
            CommonCrumbling.applyCrumblingProperties(crumbling, material);
            for (var type : types) {
                for (int embedding = 0; embedding < 2; embedding++) {
                    boolean embedded = embedding != 0;
                    GuestPipelines.warm(PackRole.DAMAGED, crumbling, type, embedded, false, Phase.OPAQUE, null);
                }
            }
        }
    }

    private static Material crumbling(Material base) {
        var builder = SimpleMaterial.builder();
        CommonCrumbling.applyCrumblingProperties(builder, base);
        return builder.build();
    }

    private static int tag(InstancedDraw draw) {
        return draw.tags() == null ? 0 : draw.tags().drawTag();
    }

    private void updatePack() {
        var pipeline = (IrisRenderingPipeline) Iris.getPipelineManager().getPipelineNullable();
        int programs = GuestPipelines.generation();
        int types = indirect ? InstanceTypeIds.generation() : 0;
        var lighting = BackendConfig.INSTANCE.lightSmoothness();
        if (owner == pipeline && programGeneration == programs && typeGeneration == types && smoothness == lighting) {
            return;
        }
        if (owner != pipeline) {
            if (indirect) {
                structsDrawn = GuestHeap.fits(pipeline);
                GuestHeap.require(pipeline, structs);
            }
            owner = pipeline;
            routing = Routing.of(pipeline);
        }
        programGeneration = programs;
        typeGeneration = types;
        smoothness = lighting;
        for (var draw : draws) draw.clearPrograms();
    }

    @Override
    protected <I extends Instance> GuestInstancer<I> create(InstancerKey<I> key) {
        var recreate = new AbstractInstancer.Recreate<>(key, this);
        return key.block() == null ? new GuestInstancer<>(key, recreate, arena)
                : new GuestBlockInstancer<>(key, recreate, arena);
    }

    @Override
    public @Nullable ComputeScheduler compute() {
        return compute;
    }

    @Override
    protected <I extends Instance> void initialize(InstancerKey<I> key, GuestInstancer<?> instancer) {
        var model = key.model();
        for (int i = 0; i < model.meshes().size(); i++) {
            var entry = model.meshes().get(i);
            Minecraft.getInstance().getTextureManager().getTexture(entry.material().texture());
            var draw = new GuestDraw(instancer, meshes.alloc(entry.mesh()),
                    new GroupKey<>(key.type(), key.environment()),
                    entry.material(), key.bias(), i,
                    GuestDrawTags.of(key.environment(), model, entry.material(), entry.mesh()));
            draws.add(draw);
            instancer.addDrawCall(draw);
            instancer.ordered |= GuestDrawManager.keepsSubmissionOrder(entry.material(),
                    draw.tags() == null ? 0 : draw.tags().drawTag());
        }
        dirty = true;
    }

    @Override
    public void render(LightStorage light, EnvironmentStorage environments, Matrix4fc view, Vec3i origin,
                       boolean ambient) {
        prepare(light, environments, view, origin, ambient);
        draw(view, false, false, true, true);
    }

    void prepare(LightStorage light, EnvironmentStorage environments, Matrix4fc view, Vec3i origin, boolean ambient) {
        updatePack();
        keepMotionHistory = GuestPipelines.velocityDemanded();
        if (compute != null) compute.record(origin, keepMotionHistory);
        super.render(light, environments, view, origin, ambient);
        if (previousOrigin == null) previousView.set(view);
        else previousView.set(mainView).translate(origin.getX() - previousOrigin.getX(),
                origin.getY() - previousOrigin.getY(), origin.getZ() - previousOrigin.getZ());
        previousOrigin = origin;
        mainView.set(view);
        motionUniform = null;
        hasPreviousMotionFrame = arena.beginMotionFrame(keepMotionHistory);
        uniforms.beginFrame(origin, ambient);
        if (compute != null) compute.assignPages();
        instancers.values().removeIf(instancer -> {
            if (instancer.instanceCount() == 0) {
                culling.remove(instancer);
                instancer.delete();
                return true;
            }
            instancer.keepMotionHistory(keepMotionHistory);
            instancer.updateBuffer(uploads);
            if (!indirect) instancer.range(0);
            return false;
        });
        if (uploads != null) uploads.flush(arena.buffer());
        if (keepMotionHistory) {
            arena.uploadMoved();
            arena.finishMotionFrame(true);
        }
        runCompute();
        dirty |= draws.removeIf(InstancedDraw::deleted);
        boolean changedDraws = dirty;
        if (dirty) {
            draws.sort(Comparator.comparingInt(InstancedDraw::bias).thenComparingInt(InstancedDraw::indexOfMeshInModel)
                                 .thenComparing(InstancedDraw::material, MaterialRenderState.PIPELINE_COMPARATOR)
                                 .thenComparing(InstancedDraw::material, MaterialRenderState.COMPARATOR));
            dirty = false;
            hasOrderIndependent = draws.stream().anyMatch(draw -> GuestDrawManager.orderIndependent(draw.material(),
                    draw.tags() == null ? 0 : draw.tags().drawTag()));
        }
        if (extras.blockIdsChanged()) meshes.invalidateExtras();
        meshes.flush();
        culled = false;
        if (indirect) {
            if (hasDraws()) {
                culling.prepare(instancers.values(), draws, changedDraws, heap);
                if (GuestBindless.available()) textures.refresh(Minecraft.getInstance().getTextureManager());
            }
            long bytes = environments.arena.byteCapacity();
            if (matrices == null || matrices.size() < bytes) {
                if (matrices != null) Iris.getRenderBackend().retire(matrices::close);
                matrices = Iris.getRenderBackend()
                               .createStorageBuffer("flywheel guest environment matrices", bytes, null);
            }
            RenderSystem.getDevice().createCommandEncoder().writeToBuffer(matrices.slice(0, bytes),
                    MemoryUtil.memByteBuffer(environments.arena.indexToPointer(0), Math.toIntExact(bytes)));
            if (keepMotionHistory) uploadPreviousPoses(environments, bytes);
            else releasePreviousPoses();
        }
        uploadLight(light);
    }

    private void runCompute() {
        if (compute != null && compute.upload()) {
            computeDevice.frameUniforms(uniforms.lineFrameSlice());
            compute.execute();
        }
        arena.reclaim();
        if (compute != null && computeDevice.heapBytes() != 0) {
            heap = computeDevice.heapSlice();
            previousHeap = computeDevice.historySlice();
        } else {
            // A merged program declares the heap for types that have no instance yet.
            heap = previousHeap = arena.buffer() == null ? null : arena.buffer().slice();
        }
    }

    private void uploadPreviousPoses(EnvironmentStorage environments, long bytes) {
        if (previousMatrices == null) {
            previousMatrices = Iris.getRenderBackend().createStorageBuffer("flywheel guest previous poses", bytes, null);
            previousPoses = MemoryBlock.malloc(bytes);
        } else if (previousMatrices.size() < bytes) {
            Iris.getRenderBackend().retire(previousMatrices::close);
            previousMatrices = Iris.getRenderBackend().createStorageBuffer("flywheel guest previous poses", bytes, null);
            previousPoses = previousPoses.realloc(bytes);
        }
        environments.writePreviousPoses(previousPoses.ptr());
        RenderSystem.getDevice().createCommandEncoder().writeToBuffer(previousMatrices.slice(0, bytes),
                MemoryUtil.memByteBuffer(previousPoses.ptr(), Math.toIntExact(bytes)));
    }

    private void releasePreviousPoses() {
        if (previousMatrices != null) {
            Iris.getRenderBackend().retire(previousMatrices::close);
            previousMatrices = null;
            previousPoses.free();
            previousPoses = null;
        }
    }

    private void uploadLight(LightStorage light) {
        int bytes = Math.max(4, light.sectionDataBytes());
        boolean grew = lightSections == null || lightSections.size() < bytes;
        if (grew) {
            if (lightSections != null) Iris.getRenderBackend().retire(lightSections::close);
            lightSections = Iris.getRenderBackend().createStorageBuffer("flywheel guest light sections", bytes, null);
        }
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        if (light.sectionDataBytes() > 0 && (grew || light.hasSectionChanges())) {
            encoder.writeToBuffer(lightSections.slice(0, light.sectionDataBytes()),
                    MemoryUtil.memByteBuffer(light.sectionDataPointer(), light.sectionDataBytes()));
            light.clearSectionChanges();
        } else if (grew) {
            encoder.writeToBuffer(lightSections.slice(), ByteBuffer.allocateDirect(bytes));
        }
        boolean lutChanged = light.checkNeedsLutRebuildAndClear();
        if (lightLut == null || lutChanged) {
            var lut = light.createLut();
            ByteBuffer data = ByteBuffer.allocateDirect(Math.max(4, lut.size() * 4)).order(ByteOrder.nativeOrder());
            for (int i = 0; i < lut.size(); i++) data.putInt(lut.getInt(i));
            data.position(0);
            if (lightLut != null) Iris.getRenderBackend().retire(lightLut::close);
            lightLut = Iris.getRenderBackend()
                           .createStorageBuffer("flywheel guest light lookup", data.remaining(), null);
            encoder.writeToBuffer(lightLut.slice(), data);
        }
    }

    private boolean hasDraws() {
        return !draws.isEmpty() && meshes.vertexBuffer() != null;
    }

    private boolean prepareDraw(Matrix4fc view, boolean shadow) {
        if (!hasDraws()) return false;
        Matrix4fc projection = shadow ? ShadowRenderer.PROJECTION
                : CapturedRenderingState.INSTANCE.getGbufferProjection();
        if (indirect) {
            viewProjection.set(projection).mul(view);
            if (!culled || culledShadow != shadow || !culledViewProjection.equals(viewProjection)) {
                // Compat with Iris: native compute dispatch publishes its storage and indirect writes.
                culling.cull(viewProjection);
                culledViewProjection.set(viewProjection);
                culledShadow = shadow;
                culled = true;
            }
        }
        return true;
    }

    /**
     * Retained block-entity casters, after the opaque shadow guests ({@link #draw}).
     */
    void drawStaticShadow(Matrix4fc view, Vec3i origin, Vec3 camera, PackShadowDirectives directives) {
        staticShadows.draw(commonBuffers(view), uniforms, origin, camera, directives);
    }

    void draw(Matrix4fc view, boolean shadow, boolean translucent, boolean entities, boolean blockEntities) {
        if (translucent) {
            renderTranslucent(view, shadow, entities, blockEntities, null);
            return;
        }
        if (prepareDraw(view, shadow)) record(view, shadow, false, entities, blockEntities, null, 0);
        if (!shadow && routing.deferredEmissive() && FarLayerMainGuest.emissivePending())
            drawFarEmissive(view, Phase.OPAQUE, false);
    }

    private boolean renderTranslucent(Matrix4fc view, boolean shadow, boolean entities, boolean blockEntities,
                                      GuestTerrainDispatcher terrain) {
        boolean visuals = prepareDraw(view, shadow);
        var slot = shadow ? GuestOit.Slot.SHADOW : GuestOit.Slot.MAIN;
        boolean producers = GuestOit.producersActive(slot);
        boolean farEmissive = !shadow && !routing.deferredEmissive() && FarLayerMainGuest.emissivePending();
        boolean farEmissiveDepth = farEmissive && !routing.emissiveLight();
        if (!visuals && terrain == null && !producers && !farEmissive) return false;
        var parent = (IrisRenderingPipeline) Iris.getPipelineManager()
                                                 .getPipelineNullable();
        flatten = !shadow && ParticleFlattenTargets.active(parent);
        if (!hasOrderIndependent && terrain == null && !producers) {
            plainTranslucent(parent, view, shadow, entities, blockEntities, visuals, farEmissive, farEmissiveDepth);
            return false;
        }
        var oit = GuestOit.get(parent, slot);
        if (oit == null) {
            plainTranslucent(parent, view, shadow, entities, blockEntities, visuals, farEmissive, farEmissiveDepth);
            return terrain != null && terrain.drawCaptured();
        }
        if (visuals) {
            record(view, shadow, true, entities, blockEntities, null, 1);
            particleHandoff(parent, view, entities, blockEntities);
        }
        if (farEmissive) drawFarEmissive(view, Phase.TRANSLUCENT, false);
        oit.prepare();
        for (var pass : OitPass.VALUES) {
            if (pass == OitPass.COEFFICIENTS && !oit.hasCoefficients()) continue;
            if (visuals) record(view, shadow, true, entities, blockEntities, pass, 2);
            if (terrain != null) terrain.drawWavelet(pass);
            oit.drawProducers(pass);
        }
        oit.composite();
        if (visuals) depthFill(view, shadow, entities, blockEntities, true);
        if (farEmissiveDepth) drawFarEmissive(view, Phase.TRANSLUCENT, true);
        return terrain != null;
    }

    // One translucent pass, no wavelet: draws, particle hand-off, retained emissive records, then the depth fills.
    private void plainTranslucent(IrisRenderingPipeline parent, Matrix4fc view, boolean shadow, boolean entities,
                                  boolean blockEntities, boolean visuals, boolean farEmissive,
                                  boolean farEmissiveDepth) {
        if (visuals) {
            record(view, shadow, true, entities, blockEntities, null, 0);
            particleHandoff(parent, view, entities, blockEntities);
        }
        if (farEmissive) drawFarEmissive(view, Phase.TRANSLUCENT, false);
        if (visuals) depthFill(view, shadow, entities, blockEntities, false);
        if (farEmissiveDepth) drawFarEmissive(view, Phase.TRANSLUCENT, true);
    }

    // Retained emissive records, after the frame's additive guests of the same pass.
    private void drawFarEmissive(Matrix4fc view, Phase phase, boolean depthFill) {
        var buffers = commonBuffers(view);
        buffers.put("_FlwInstanceDraw", List.of(uniforms.material(
                MaterialEncoder.packProperties(FarLayerMainGuest.EMISSIVE), null)));
        // previousOrigin: this frame's, once prepared.
        FarLayerMainGuest.drawEmissive(GuestPipelines.farLayerEmissive(phase, depthFill), buffers, previousOrigin,
                depthFill);
    }

    private void particleHandoff(IrisRenderingPipeline parent, Matrix4fc view, boolean entities,
                                 boolean blockEntities) {
        if (!flatten || !entities) return;
        boolean particles = false;
        for (var draw : draws) particles |= accept(draw, false, true, true, blockEntities, PARTICLE_FLATTEN);
        if (!particles) return;
        ParticleFlattenTargets.prepare(parent);
        record(view, false, true, entities, blockEntities, null, PARTICLE_FLATTEN);
        record(view, false, true, entities, blockEntities, null, PARTICLE_HANDOFF);
    }

    // GuestInstancedDrawManager.submitDepthFill: pack composites resolve sky, clouds and fog from depth.
    private void depthFill(Matrix4fc view, boolean shadow, boolean entities, boolean blockEntities, boolean oit) {
        if (shadow) return;
        fillOit = oit;
        record(view, false, true, entities, blockEntities, null, DEPTH_FILL);
    }

    private void record(Matrix4fc view, boolean shadow, boolean translucent, boolean entities, boolean blockEntities,
                        OitPass oitPass, int selection) {
        Phase phase = shadow ? Phase.SHADOW : translucent ? Phase.TRANSLUCENT : Phase.OPAQUE;
        // Resolve programs before opening the pass. An excluded draw still splits an indirect batch.
        int count = draws.size();
        int first = count;
        for (int index = 0; index < count; index++) {
            var draw = draws.get(index);
            if (accept(draw, shadow, translucent, entities, blockEntities, selection)) {
                draw.selected = program(draw, shadow, phase, oitPass, selection);
                first = Math.min(first, index);
            } else {
                draw.selected = null;
            }
        }
        if (first == count) return;
        Map<String, List<GpuBufferSlice>> buffers = commonBuffers(view);
        buffers.put("InstanceBuffer", List.of(arena.buffer().slice()));
        if (!shadow && GuestPipelines.velocityDemanded()) bindMotion(buffers);
        if (indirect) {
            buffers.put("TargetBuffer", List.of(culling.visible().slice()));
            buffers.put("DrawBuffer", List.of(culling.commands().slice()));
            buffers.put("MatrixBuffer", List.of(matrices.slice()));
            textures.buffers(buffers);
        }
        var vertices = meshes.vertexBuffer().slice();
        var attributes = meshes.extrasBuffer().slice();
        IrisRenderPass pass = null;
        GuestPipelines.Program active = null;
        try {
            for (int index = first; index < count; ) {
                var draw = draws.get(index);
                var program = draw.selected;
                if (program == null) {
                    index++;
                    continue;
                }
                int end = index + 1;
                if (indirect) {
                    while (end < count && draws.get(end).selected == program
                            && (program.bindless() || MaterialRenderState.COMPARATOR.compare(
                            draw.material(), draws.get(end).material()) == 0)) {
                        end++;
                    }
                }
                if (pass == null || program != active && !program.sharesPass(active)) {
                    if (pass != null) endPass(pass);
                    pass = program.open();
                    if (!VkContext.isVulkanHost()) GuestClipDistances.enable(program.clipDistances());
                    pass.setVertexBuffer(0, vertices);
                    pass.setVertexBuffer(1, attributes);
                    pass.setIndexBuffer(meshes.indexBuffer(), IndexType.INT);
                }
                active = program;
                var instancer = (GuestInstancer<?>) draw.instancer();
                if (indirect) buffers.put("_FlwEmbedDraw", List.of(uniforms.embedDraw(index)));
                else buffers.put("_FlwGuestInstanceRange", List.of(instancer.range));
                buffers.put("_FlwInstanceDraw",
                        List.of(uniforms.material(MaterialEncoder.packProperties(draw.material()),
                                indirect ? null : draw.tags())));
                if (!indirect && instancer.environment instanceof EmbeddedEnvironment embedded) {
                    buffers.put("_FlwEmbed", List.of(embed(embedded, program.velocity())));
                }
                Map<String, Long> texels = Map.of();
                var texture = Minecraft.getInstance().getTextureManager().getTexture(draw.material().texture())
                                       .getTextureView();
                program.bind(pass, buffers, texels, texture, MaterialSamplers.get(draw.material()));
                if (indirect) ((IndirectCommands) pass).flywheel$drawIndexedIndirect(culling.commands().slice(
                                (long) index * GuestCulling.COMMAND_BYTES,
                                (long) (end - index) * GuestCulling.COMMAND_BYTES),
                        end - index, GuestCulling.COMMAND_BYTES);
                else pass.drawIndexed(draw.mesh().indexCount(), instancer.instanceCount(), draw.mesh().firstIndex(),
                        draw.mesh().baseVertex(), 0);
                index = end;
            }
        } finally {
            if (pass != null) endPass(pass);
        }
    }

    private static void endPass(IrisRenderPass pass) {
        GuestClipDistances.enable(0);
        pass.close();
    }

    private void bindMotion(Map<String, List<GpuBufferSlice>> buffers) {
        if (motionUniform == null) {
            try (var stack = MemoryStack.stackPush()) {
                var data = stack.calloc(80);
                previousView.get(0, data);
                data.putInt(64, arena.movedWords()).putInt(68, hasPreviousMotionFrame ? 1 : 0);
                motionUniform = RenderSystem.getDevice().createCommandEncoder().transientMemory().uploadGpu(data,
                        RenderSystem.getDevice().getDeviceInfo().limits().minUniformOffsetAlignment(), GpuBuffer.USAGE_UNIFORM);
            }
        }
        buffers.put("_FlwGuestMotion", List.of(motionUniform));
        buffers.put("_FlwPrevInstanceBuffer", List.of(arena.historySlice()));
        buffers.put("_FlwPrevMovedBuffer", List.of(arena.movedSlice()));
        if (indirect) {
            buffers.put("_FlwPrevHeap", List.of(previousHeap));
            buffers.put("_FlwPrevMatrixBuffer", List.of((previousMatrices == null ? matrices : previousMatrices).slice()));
        }
    }

    private GpuBufferSlice embed(EmbeddedEnvironment embedded, boolean velocity) {
        return velocity ? uniforms.embed(embedded.pose(), embedded.normal(), embedded.posePrevious())
                : uniforms.embed(embedded.pose(), embedded.normal());
    }

    private Map<String, List<GpuBufferSlice>> commonBuffers(Matrix4fc view) {
        var buffers = drawBuffers;
        buffers.put("iris_DynamicTransforms",
                List.of(RenderSystem.getDynamicUniforms().writeTransform(new Matrix4f(view))));
        buffers.put("iris_Projection", List.of(RenderSystem.getProjectionMatrixBuffer()));
        buffers.put("iris_Fog", List.of(RenderSystem.getShaderFog()));
        buffers.put("iris_Globals", List.of(RenderSystem.getGlobalSettingsUniform().slice()));
        buffers.put("iris_Lighting", List.of(RenderSystem.getShaderLights()));
        buffers.put("Lighting", List.of(RenderSystem.getShaderLights()));
        buffers.put("_FlwLineFrameUniforms", List.of(uniforms.lineFrameSlice()));
        buffers.put("_FlwRenderOrigin", List.of(uniforms.renderOriginSlice()));
        buffers.put("LightLut", List.of(lightLut.slice()));
        buffers.put("LightSections", List.of(lightSections.slice()));
        if (indirect && heap != null) buffers.put("_FlwHeap", List.of(heap));
        return buffers;
    }

    // A draw fixes its type, embedding and tags. SimpleMaterial also fixes the state that selects
    // its regular colour and shadow programs. Custom materials can change between frames.
    private static final class GuestDraw extends InstancedDraw {
        private GuestPipelines.Program main;
        private GuestPipelines.Program shadow;
        private GuestPipelines.Program selected;

        GuestDraw(GuestInstancer<?> instancer, MeshPool.PooledMesh mesh, GroupKey<?> groupKey, Material material,
                  int bias, int indexOfMeshInModel, @Nullable DrawTags tags) {
            super(instancer, mesh, groupKey, material, bias, indexOfMeshInModel, tags);
        }

        void clearPrograms() {
            main = null;
            shadow = null;
            selected = null;
        }
    }

    private GuestPipelines.Program program(GuestDraw draw, boolean shadow, Phase phase, OitPass oitPass,
                                           int selection) {
        // Selection 1 is the regular translucent pass with the OIT producers excluded.
        boolean regular = selection <= 1 && draw.material().getClass() == SimpleMaterial.class;
        if (regular) {
            var cached = shadow ? draw.shadow : draw.main;
            if (cached != null) return cached;
        }
        var role = routing.role(draw.material(), tag(draw), shadow, selection);
        boolean embedded = draw.instancer().environment instanceof EmbeddedEnvironment;
        if (selection == DEPTH_FILL) return GuestPipelines.depthFill(role, draw.material(),
                draw.groupKey.instanceType(), embedded, indirect);
        var program = GuestPipelines.get(role, draw.material(), draw.groupKey.instanceType(), embedded, indirect,
                phase, oitPass);
        if (regular) {
            if (shadow) draw.shadow = program;
            else draw.main = program;
        }
        return program;
    }

    private boolean accept(InstancedDraw draw, boolean shadow, boolean translucent, boolean entities,
                           boolean blockEntities, int selection) {
        return !draw.mesh().isInvalid() && draw.instancer().instanceCount() != 0
                && (structsDrawn || draw.instancer().type.structs().isEmpty())
                && routing.accept(draw.material(), tag(draw), shadow, translucent, entities, blockEntities, selection,
                flatten, fillOit);
    }

    @Override
    public boolean renderOit(LightStorage _, EnvironmentStorage _, ChunkSectionsToRender _,
                             BerTranslucentCapture _, SodiumTerrainOitReplay terrain) {
        return renderTranslucent(mainView, false, true, true,
                terrain instanceof GuestTerrainDispatcher captured ? captured : null);
    }

    @Override
    public boolean isShaderPackGuest() {
        return true;
    }

    @Override
    public void renderCrumbling(List<Engine.CrumblingBlock> blocks) {
        if (meshes.vertexBuffer() == null) return;
        var groups = doCrumblingSort(blocks,
                state -> state instanceof GuestInstancer<?> instancer ? instancer : null);
        Map<String, List<GpuBufferSlice>> buffers = commonBuffers(mainView);
        for (var progressGroups : groups.values()) {
            for (var progress : progressGroups.int2ObjectEntrySet()) {
                var crack = Minecraft.getInstance().getTextureManager().getTexture(
                        Identifier.withDefaultNamespace("textures/block/destroy_stage_"
                                + progress.getIntKey() + ".png")).getTextureView();
                for (var pair : progress.getValue()) {
                    var instancer = pair.getFirst();
                    instancer.updateBuffer();
                    for (var draw : instancer.draws()) {
                        if (draw.mesh().isInvalid()) continue;
                        Material material = crumblingMaterials.computeIfAbsent(draw.material(),
                                GuestPassDrawManager::crumbling);
                        var program = GuestPipelines.get(PackRole.DAMAGED, material, instancer.type,
                                instancer.environment instanceof EmbeddedEnvironment, false, Phase.OPAQUE);
                        buffers.put("InstanceBuffer", List.of(instancer.instanceTexels().slice()));
                        if (program.velocity()) bindMotion(buffers);
                        instancer.range(0);
                        buffers.put("_FlwGuestInstanceRange", List.of(instancer.range));
                        buffers.put("_FlwInstanceDraw",
                                List.of(uniforms.material(MaterialEncoder.packProperties(material), draw.tags())));
                        if (instancer.environment instanceof EmbeddedEnvironment embedded) {
                            buffers.put("_FlwEmbed", List.of(embed(embedded, program.velocity())));
                        }
                        program.crumblingTexture(crack);
                        try (var pass = program.open()) {
                            pass.setVertexBuffer(0, meshes.vertexBuffer().slice());
                            pass.setVertexBuffer(1, meshes.extrasBuffer().slice());
                            pass.setIndexBuffer(meshes.indexBuffer(), IndexType.INT);
                            // Pack damaged-block programs sample the crack as their primary albedo.
                            program.bind(pass, buffers, Map.of(), crack, RenderSystem.getSamplerCache()
                                                                                     .getRepeat(
                                                                                             FilterMode.NEAREST));
                            pass.drawIndexed(draw.mesh().indexCount(), 1, draw.mesh().firstIndex(),
                                    draw.mesh().baseVertex(),
                                    pair.getSecond().index);
                        }
                    }
                }
            }
        }
    }

    @Override
    public void triggerFallback() {
        BackendManagerImpl.reselect();
    }

    @Override
    public MeshPool meshPool() {
        return meshes;
    }

    @Override
    public void delete() {
        if (compute != null) compute.delete();
        instancers.values().forEach(GuestInstancer::delete);
        draws.clear();
        culling.close();
        staticShadows.close();
        if (uploads != null) uploads.close();
        arena.close();
        textures.close();
        uniforms.delete();
        meshes.delete();
        if (lightSections != null) Iris.getRenderBackend().retire(lightSections::close);
        if (lightLut != null) Iris.getRenderBackend().retire(lightLut::close);
        if (matrices != null) Iris.getRenderBackend().retire(matrices::close);
        releasePreviousPoses();
        super.delete();
    }

    /**
     * The pack's routing of a draw: the passes that take it, and its program's role. Mesh and instance counts aside,
     * draws and the warm-up decide alike.
     */
    private record Routing(boolean deferredEmissive, boolean deferredTranslucent, boolean emissiveLight,
                           boolean nativeGlint) {
        static Routing of(IrisRenderingPipeline pipeline) {
            var access = (IrisRenderingPipelineAccessor) pipeline;
            var pack = access.flywheel$pack();
            var programs = ((ProgramFallbackResolverAccessor) access.flywheel$resolver()).flywheel$programs();
            return new Routing(pack.flywheel$deferredEmissive(), pack.flywheel$deferredTranslucent(),
                    pack.flywheel$emissiveLight(), programs.flywheel$nativeGlint());
        }

        boolean accept(Material material, int tag, boolean shadow, boolean translucent, boolean entities,
                       boolean blockEntities, int selection, boolean flatten, boolean fillOit) {
            int kind = TaggedEnvironment.kind(tag);
            if (shadow && ((!entities && TaggedEnvironment.isEntity(tag))
                    || !blockEntities && kind == TaggedEnvironment.KIND_BLOCK_ENTITY
                    || GuestDrawManager.emissive(material) || GuestDrawManager.depthless(material, tag)
                    || GuestDrawManager.translucentParticle(tag)
                    || material.transparency() == Transparency.GLINT)) return false;
            if (selection == DEPTH_FILL) return translucent(material, tag) && depthFilled(material, tag, fillOit);
            boolean particle = kind == TaggedEnvironment.KIND_ENTITY_PARTICLES_TRANSLUCENT;
            if (selection == PARTICLE_FLATTEN || selection == PARTICLE_HANDOFF) return particle;
            if (flatten && particle && translucent) return false;
            boolean orderIndependent = GuestDrawManager.orderIndependent(material, tag);
            if (selection == 1 && orderIndependent || selection == 2 && !orderIndependent) return false;
            return translucent(material, tag) == translucent;
        }

        PackRole role(Material material, int tag, boolean shadow, int selection) {
            if (selection == PARTICLE_FLATTEN) return PackRole.PARTICLES_FLATTEN;
            if (selection == PARTICLE_HANDOFF) return PackRole.PARTICLES_HANDOFF;
            PackRole role = shadow ? PackRole.SHADOW : GuestDrawManager.emissive(material) ? PackRole.ADDITIVE
                    : translucent(material, tag) ? PackRole.TRANSLUCENT : PackRole.SOLID;
            return role.forKind(TaggedEnvironment.kind(tag));
        }

        private boolean depthFilled(Material material, int tag, boolean fillOit) {
            if (material.writeMask().depth() || GuestDrawManager.depthless(material, tag)
                    || GuestDrawManager.translucentParticle(tag)) return false;
            if (GuestDrawManager.emissive(material)) return !deferredEmissive && !emissiveLight;
            return !deferredTranslucent && material.transparency() != Transparency.GLINT
                    && !(fillOit && GuestDrawManager.orderIndependent(material, tag));
        }

        private boolean translucent(Material material, int tag) {
            Transparency transparency = material.transparency();
            int kind = TaggedEnvironment.kind(tag);
            if (GuestDrawManager.emissive(material)) return !deferredEmissive;
            return OitTransparency.orderIndependent(material) || transparency == Transparency.TRANSLUCENT
                    || transparency == Transparency.TRANSLUCENT_ALPHA_REPLACE
                    || transparency == Transparency.GLINT && nativeGlint
                    || kind == TaggedEnvironment.KIND_ENTITY_TRANSLUCENT
                    || kind == TaggedEnvironment.KIND_ENTITY_BLENDED
                    || kind == TaggedEnvironment.KIND_ENTITY_PARTICLES_TRANSLUCENT;
        }
    }

    // A seeded draw replayed through the passes draw() and renderTranslucent() record.
    private record WarmDraw(Routing routing, Material material, int tag, @Nullable InstanceType<?> type,
                            boolean embedded, boolean indirect, boolean flatten) {
        void passes(boolean shadows, boolean shadowTranslucent, @Nullable GuestOit oit,
                    @Nullable GuestOit shadowOit) {
            request(false, false, null, 0, false);
            if (shadows) request(true, false, null, 0, false);
            translucent(false, oit);
            if (shadowTranslucent) translucent(true, shadowOit);
        }

        private void translucent(boolean shadow, @Nullable GuestOit oit) {
            if (oit == null) {
                request(shadow, true, null, 0, false);
            } else {
                request(shadow, true, null, 1, false);
                for (var pass : OitPass.VALUES) {
                    if (pass != OitPass.COEFFICIENTS || oit.hasCoefficients()) request(shadow, true, pass, 2, false);
                }
            }
            if (shadow) return;
            if (flatten) {
                request(false, true, null, PARTICLE_FLATTEN, false);
                request(false, true, null, PARTICLE_HANDOFF, false);
            }
            request(false, true, null, DEPTH_FILL, oit != null);
        }

        private void request(boolean shadow, boolean translucent, @Nullable OitPass pass, int selection,
                             boolean fillOit) {
            if (!routing.accept(material, tag, shadow, translucent, true, true, selection, flatten && !shadow,
                    fillOit)) return;
            var role = routing.role(material, tag, shadow, selection);
            if (selection == DEPTH_FILL) GuestPipelines.warmDepthFill(role, material, type, embedded, indirect);
            else GuestPipelines.warm(role, material, type, embedded, indirect,
                    shadow ? Phase.SHADOW : translucent ? Phase.TRANSLUCENT : Phase.OPAQUE, pass);
        }
    }
}
