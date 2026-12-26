package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.api.backend.Engine;
import dev.engine_room.flywheel.api.instance.Instance;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.model.Model;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.BackendDebugFlags;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.compile.ProgramAvailability;
import dev.engine_room.flywheel.backend.compile.ProgramGeneration;
import dev.engine_room.flywheel.backend.compile.ShaderWarmup;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.engine.*;
import dev.engine_room.flywheel.backend.engine.compute.ComputeScheduler;
import dev.engine_room.flywheel.backend.engine.compute.VkComputeDevice;
import dev.engine_room.flywheel.backend.engine.embed.EnvironmentStorage;
import dev.engine_room.flywheel.backend.engine.terrain.VkTerrainDrawManager;
import dev.engine_room.flywheel.backend.engine.uniform.Uniforms;
import dev.engine_room.flywheel.backend.vk.FlwPassBarrier;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkCmd;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.buffer.VkBuffer;
import dev.engine_room.flywheel.backend.vk.descriptor.VkBindlessTable;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkComputePipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline.DepthState;
import dev.engine_room.flywheel.backend.vk.shader.VkMaterialPipeline;
import dev.engine_room.flywheel.lib.material.SimpleMaterial;
import dev.engine_room.flywheel.lib.material.StandardMaterialShaders;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.core.Vec3i;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.*;

public class VkIndirectDrawManager extends DrawManager<IndirectInstancer<?>> {
    static final int DRAW_COMMAND_STRIDE = (int) IndirectBuffers.DRAW_COMMAND_STRIDE;
    private static final long ZERO_BYTES = 1L << 18;
    private static final int MODEL_STRIDE = 28;
    private static final Comparator<IndirectDraw> UBER_DRAW_COMPARATOR = Comparator
            .comparingInt(IndirectDraw::bias)
            .thenComparingInt(IndirectDraw::indexOfMeshInModel)
            .thenComparing(IndirectDraw::material, MaterialRenderState::uberPipelineCompare)
            .thenComparing(IndirectDraw::embeddedVariant)
            .thenComparing(IndirectDraw::material, MaterialRenderState.COMPARATOR)
            .thenComparingInt((IndirectDraw d) -> InstanceTypeIds.id(d.instanceType()));
    private static final int COPY_REGION_CAP = 256;
    private static final int SCATTER_STRIDE = 3 * Integer.BYTES;
    // Port: scatter amortizes small copies; large contiguous ranges stay on the transfer path.
    private static final long MAX_SCATTER_BYTES = 16L << 10;
    final VkPrograms programs;
    final MeshPool meshPool = new MeshPool();
    final RenderPassUniforms renderPassUniforms = new RenderPassUniforms();
    final VkObjectStorage objectStorage = new VkObjectStorage();
    final FrameSet[] frames = {new FrameSet(), new FrameSet()};
    final List<UberDraw> uberOitMultiDraws = new ArrayList<>();
    final List<UberDraw> uberOitAdditiveMultiDraws = new ArrayList<>();
    private final boolean blendsBlocks = VkSortedLayer.supported();
    final SortedBlocks<UberDraw> sortedBlocks = new SortedBlocks<>(batch -> draw(batch.start()));
    final List<MeshDrawRun> meshMultiDraws = new ArrayList<>();
    final List<MeshDrawRun> meshOitMultiDraws = new ArrayList<>();
    final List<MeshDrawRun> meshOitAdditiveMultiDraws = new ArrayList<>();
    final VkBuffer zeroBuffer = new VkBuffer(VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, ZERO_BYTES);
    final VkDescriptorWriter writer = new VkDescriptorWriter();
    final VkOitRenderer oit = new VkOitRenderer(this);
    final VkGraphicsPipeline.MaterialState materialState = new VkGraphicsPipeline.MaterialState();
    final Matrix4f renderModelView = new Matrix4f();
    private final Map<InstanceType<?>, Group<?>> groups = new HashMap<>();
    private final IndirectModels frameModels = new IndirectModels();
    private final List<IndirectDraw> allDraws = new ArrayList<>();
    private final OrderedInstancers orderedInstancers = new OrderedInstancers();

    private final List<UberDraw> uberMultiDraws = new ArrayList<>();
    private final VkDepthPyramid depthPyramid = new VkDepthPyramid();
    private final RenderTargetPass opaquePass = new RenderTargetPass(() -> "flywheel:vk/opaque");
    private final RenderTargetPass opaquePass2 = new RenderTargetPass(() -> "flywheel:vk/opaque_pass2");
    private final VkBufferCopy.Buffer copyRegions = VkBufferCopy.calloc(COPY_REGION_CAP);
    private final boolean direct;
    private final @Nullable VkComputeDevice computeDevice;
    private final @Nullable ComputeScheduler compute;
    private final boolean scatterUploads;
    private final int maxUploadGroups;
    private final int maxDrawCount;
    int frameDrawCount;
    boolean lightReady;
    long cullPyramidView;
    private boolean needsDrawSort;
    private int drawVersion;
    @Nullable
    private IntArrayList cachedLut;
    private boolean pass2Pending;
    /**
     * Instance types the frame's cull covers; draws of later types get arbitrary visibility.
     */
    private int cullTypes;
    private VkPrograms.@Nullable CullPipelines frameCull;
    private long copySrcBuffer;
    private final SlabPageCopier instanceCopier = this::copyInstancePage;
    private VkCommandBuffer instanceCopyCmd;
    private int copyRegionCount;
    private int scatterCount;
    private long uploadPosition;
    private int frameParity;
    private int checkedCullCount = -1;
    private int checkedApplyCount = -1;

    public VkIndirectDrawManager(VkPrograms programs) {
        this(programs, programs.heap());
    }

    protected VkIndirectDrawManager(VkPrograms programs, boolean compute) {
        this.programs = programs;
        direct = programs.instanceRoute() == VkPrograms.InstanceRoute.DIRECT;
        scatterUploads = programs.scatterUploads();
        maxUploadGroups = (int) Math.min(Integer.MAX_VALUE, VkCaps.MAX_COMPUTE_WORK_GROUP_COUNT_X);
        maxDrawCount = programs.drawIndex() ? (int) Math.min(VkCaps.MAX_DRAW_INDIRECT_COUNT, Integer.MAX_VALUE) : 1;
        programs.acquire();
        computeDevice = compute ? new VkComputeDevice() : null;
        this.compute = compute ? new ComputeScheduler(this, programs.compute(), computeDevice) : null;
    }

    private static boolean incompatibleUber(IndirectDraw a, IndirectDraw b) {
        if (!MaterialRenderState.uberPipelineEquals(a.material(), b.material())
                || a.embeddedVariant() != b.embeddedVariant()) {
            return true;
        }
        if (!VkPrograms.bindlessTexturesEnabled()) {
            return !a.material().texture().equals(b.material().texture())
                    || a.material().blur() != b.material().blur()
                    || a.material().mipmap() != b.material().mipmap()
                    || a.material().useTextureSampler() != b.material().useTextureSampler();
        }
        return false;
    }

    static void drawUberIndirect(VkCommandBuffer cmd, VkBuffer drawBuffer, UberDraw batch) {
        VK10.vkCmdDrawIndexedIndirect(cmd, drawBuffer.vkBuffer(),
                (long) batch.start() * DRAW_COMMAND_STRIDE, batch.end() - batch.start(), DRAW_COMMAND_STRIDE);
    }

    static long oitPipeline(VkMaterialPipeline pipeline) {
        return oitPipeline(pipeline, null);
    }

    static long oitPipeline(VkMaterialPipeline pipeline, @Nullable DepthState depth) {
        #if MC >= 26.3
        return VkNativeOitPass.enginePipeline(pipeline, depth);
        #else
        return pipeline.variant(null, depth);
        #endif
    }

    // The batch's draws the selected pipeline generation and the frame's cull cover.
    private void submitUberDraws(VkCommandBuffer cmd, VkBuffer drawBuffer, UberDraw batch,
                                 VkDescriptorLayout layout, ProgramGeneration generation) {
        // In a compatible bindless run only the draw offset changes between batches.
        writer.uniform(23, renderPassUniforms.embedDraw(batch.start()));
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, layout);
        ProgramGeneration coverage = generation.culledBy(cullTypes);
        if (coverage.covers(batch.required())) {
            if (!direct && batch.end() - batch.start() <= maxDrawCount) {
                drawUberIndirect(cmd, drawBuffer, batch);
                return;
            }
            submitUberRange(cmd, drawBuffer, batch.start(), batch.end(), layout);
            return;
        }
        int start = batch.start();
        for (int i = batch.start(); i < batch.end(); i++) {
            IndirectDraw draw = allDraws.get(i);
            if (coverage.covers(draw.required())) continue;
            ShaderWarmup.skipped(draw.material(), draw.instanceType());
            if (start < i) submitUberRange(cmd, drawBuffer, start, i, layout);
            start = i + 1;
        }
        if (start < batch.end()) submitUberRange(cmd, drawBuffer, start, batch.end(), layout);
    }

    private void submitUberRange(VkCommandBuffer cmd, VkBuffer drawBuffer, int first, int end,
                                 VkDescriptorLayout layout) {
        if (!direct) {
            for (int start = first; start < end; ) {
                int drawCount = Math.min(maxDrawCount, end - start);
                writer.uniform(23, renderPassUniforms.embedDraw(start));
                writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, layout);
                VK10.vkCmdDrawIndexedIndirect(cmd, drawBuffer.vkBuffer(),
                        (long) start * DRAW_COMMAND_STRIDE, drawCount, DRAW_COMMAND_STRIDE);
                start += drawCount;
            }
            return;
        }
        long base = drawBuffer.mappedAddress();
        for (int i = first; i < end; i++) {
            long ptr = base + (long) i * DRAW_COMMAND_STRIDE;
            writer.uniform(23, renderPassUniforms.embedDraw(i));
            writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, layout);
            VK10.vkCmdDrawIndexed(cmd, MemoryUtil.memGetInt(ptr), MemoryUtil.memGetInt(ptr + 4L),
                    MemoryUtil.memGetInt(ptr + 8L), MemoryUtil.memGetInt(ptr + 12L),
                    MemoryUtil.memGetInt(ptr + 16L));
        }
    }

    boolean wantsMeshletBounds() {
        return false;
    }

    void emitMeshVisualCommands(VkCommandBuffer _) {
    }

    int meshVisualDstStageBits() {
        return 0;
    }

    FrameSet frame() {
        return frames[frameParity];
    }

    @Override
    protected <I extends Instance> IndirectInstancer<?> create(InstancerKey<I> key) {
        var recreate = new AbstractInstancer.Recreate<>(key, this);
        return key.block() == null ? new IndirectInstancer<>(key, recreate, HostSlab::new)
                : new BlockInstancer<>(key, recreate, HostSlab::new, objectStorage);
    }

    @Override
    public @Nullable ComputeScheduler compute() {
        return compute;
    }

    @Override
    @SuppressWarnings("unchecked")
    protected <I extends Instance> void initialize(InstancerKey<I> key, IndirectInstancer<?> instancer) {
        Group<I> group = (Group<I>) groups.computeIfAbsent(key.type(), Group::new);
        group.add((IndirectInstancer<I>) instancer, key, meshPool);
    }

    @Override
    public void render(LightStorage lightStorage, EnvironmentStorage environmentStorage, Matrix4fc modelViewMatrix,
                       Vec3i renderOrigin, boolean constantAmbientLight) {
        if (compute != null) compute.record(renderOrigin, false);
        super.render(lightStorage, environmentStorage, modelViewMatrix, renderOrigin, constantAmbientLight);
        renderModelView.set(modelViewMatrix);
        frameParity ^= 1;
        FrameSet fs = frames[frameParity];
        objectStorage.beginFrame(frameParity);
        pass2Pending = false;
        renderPassUniforms.beginFrame(renderOrigin, constantAmbientLight);
        Uniforms.write(fs.frameUbo.mappedAddress());

        if (takeInstancerChanges()) {
            groups.values().removeIf(Group::flushInstancers);
            removeEmptyInstancers();
            frameModels.clear();
            for (var group : groups.values()) {
                frameModels.addGroup(group.instancers);
            }
        }

        meshPool.setComputeMeshletBounds(wantsMeshletBounds());
        meshPool.flush();

        // May grow the object and descriptor buffers, which everything below sizes, binds or fills.
        if (compute != null) compute.assignPages();

        if (frameModels.all.isEmpty()) {
            orderedInstancers.begin();
            allDraws.clear();
            uberMultiDraws.clear();
            uberOitMultiDraws.clear();
            uberOitAdditiveMultiDraws.clear();
            sortedBlocks.clear();
            meshMultiDraws.clear();
            meshOitMultiDraws.clear();
            meshOitAdditiveMultiDraws.clear();
            runCompute(fs);
            VkTerrainDrawManager.runDeferredPhase2();
            return;
        }

        boolean drawsChanged = needsDrawSort;
        if (takePageChanges()) {
            drawsChanged |= frameModels.update(orderedInstancers);
        }
        int modelCount = frameModels.all.size();
        int instanceCount = frameModels.instanceCount;

        if (needsDrawSort) {
            sortDraws();
            needsDrawSort = false;
        }
        if (drawsChanged) {
            drawVersion++;
        }
        frameDrawCount = allDraws.size();
        validateComputeCounts();

        VkCommandBuffer copyCmd = VkContext.beginCommands();
        VkContext.pushLabel(copyCmd, "flywheel:vk/instance_upload");
        fs.instanceUpload.ensureCapacityDiscard(objectStorage.objectBuffer().sizeBytes());
        if (scatterUploads) {
            fs.instanceCopies.ensureCapacityDiscard((long) objectStorage.pageSlotCount() * SCATTER_STRIDE);
        }
        // Page copies run synchronously on the render thread, with one command buffer for every group.
        instanceCopyCmd = copyCmd;
        for (int i = 0; i < modelCount; i++) {
            frameModels.all.get(i).uploadInstances(instanceCopier, true);
        }
        instanceCopyCmd = null;
        flushInstanceCopies(copyCmd, fs.instanceUpload, fs.instanceCopies, objectStorage.objectBuffer());
        VkContext.popLabel(copyCmd);
        VkContext.submitCommands(copyCmd);

        boolean hasOpaque = !uberMultiDraws.isEmpty();
        long terrainPyramid = VkTerrainDrawManager.pendingPyramidView();
        boolean twoPhase = !direct && hasOpaque && frameModels.twoPhase && terrainPyramid != 0L;
        long modelBytes = (long) modelCount * MODEL_STRIDE;
        fs.model.ensureCapacityDiscard(modelBytes);
        long mp = fs.model.mappedAddress();
        long mp2 = 0L;
        if (twoPhase) {
            fs.model2.ensureCapacityDiscard(modelBytes);
            mp2 = fs.model2.mappedAddress();
        }
        for (int i = 0; i < modelCount; i++) {
            var instancer = frameModels.all.get(i);
            instancer.writeModel(mp);
            if (direct) {
                MemoryUtil.memPutInt(mp, instancer.instanceCount());
            } else if (twoPhase) {
                instancer.writeModel(mp2);
                mp2 += MODEL_STRIDE;
            }
            mp += MODEL_STRIDE;
        }

        // Each frame slot keeps its own command buffers. Apply overwrites every instance
        // count after the cull, including zero. Direct draws take their count from the CPU.
        if (direct || fs.drawVersion != drawVersion) {
            fs.drawVersion = drawVersion;
            long drawBytes = (long) frameDrawCount * DRAW_COMMAND_STRIDE;
            fs.draw.ensureCapacityDiscard(drawBytes);
            fs.draw2.ensureCapacityDiscard(drawBytes);
            long dp = fs.draw.mappedAddress();
            long dp2 = fs.draw2.mappedAddress();
            for (var draw : allDraws) {
                draw.write(dp, direct);
                if (!direct) {
                    draw.write(dp2);
                }
                dp += DRAW_COMMAND_STRIDE;
                dp2 += DRAW_COMMAND_STRIDE;
            }
        }

        fs.indexTable.ensureCapacityDiscard((long) instanceCount * Integer.BYTES);
        if (twoPhase) fs.indexTable2.ensureCapacityDiscard((long) instanceCount * Integer.BYTES);
        fs.visWords.ensureCapacity((long) objectStorage.pageSlotCount() * 3L * Integer.BYTES);
        if (!direct && orderedInstancers.count() > 0 && fs.orderedPageVersion != orderedInstancers.pageVersion()) {
            fs.orderedPageVersion = orderedInstancers.pageVersion();
            fs.orderedModels.ensureCapacityDiscard(orderedInstancers.count() * OrderedInstancers.RECORD_BYTES);
            orderedInstancers.writeRecords(fs.orderedModels.mappedAddress());
            fs.orderedPages.ensureCapacityDiscard((long) orderedInstancers.pageCount() * Integer.BYTES);
            orderedInstancers.writePages(fs.orderedPages.mappedAddress());
        }

        uploadLight(lightStorage, fs);
        long matBytes = environmentStorage.arena.byteOffsetOf(environmentStorage.arena.capacity());
        fs.matrices.ensureCapacityDiscard(matBytes);
        MemoryUtil.memCopy(environmentStorage.arena.indexToPointer(0), fs.matrices.mappedAddress(), matBytes);

        objectStorage.flushDescriptors();
        runCompute(fs);
        // Small batches can test against the current terrain depth in a single cull.
        // Large batches draw early to occlude terrain, then re-test their rejects.
        if (!twoPhase) {
            VkTerrainDrawManager.runDeferredPhase2();
        }
        if (direct) {
            objectStorage.writeIdentityIndices(fs.indexTable, fs.model, modelCount);
            publishDirectUploads();
            cullTypes = Integer.MAX_VALUE;
        } else {
            frameCull = programs.cullPipelines();
            if (frameCull == null) {
                cullTypes = 0;
            } else {
                cullTypes = frameCull.types();
                dispatchCompute(terrainPyramid);
            }
        }
        if (hasOpaque) {
            submitOpaque(modelViewMatrix, false);
        }
        if (twoPhase) {
            VkTerrainDrawManager.runDeferredPhase2();
            if (frameCull != null) dispatchPass2Compute();
        }
    }

    private void runCompute(FrameSet fs) {
        if (compute == null) return;
        if (compute.upload()) {
            computeDevice.frame(objectStorage.objectBuffer(), objectStorage.frameDescriptorBuffer(), fs.frameUbo);
            compute.execute();
        }
        objectStorage.releaseBlockPages();
    }

    /**
     * The compute heap, for layouts that declare it at {@code binding}.
     */
    final void writeHeap(VkDescriptorLayout layout, int binding) {
        if (layout.declares(binding)) writer.storage(binding, compute == null ? zeroBuffer : computeDevice.heap());
    }

    private void validateComputeCounts() {
        if (direct) {
            return;
        }
        int cullCount = objectStorage.pageSlotCount();
        int applyCount = Mth.positiveCeilDiv(frameDrawCount, VkCaps.SUBGROUP_SIZE);
        if (cullCount == checkedCullCount && applyCount == checkedApplyCount) {
            return;
        }
        try {
            VkCaps.requireComputeDispatch("instance cull", cullCount, 1, 1);
            VkCaps.requireComputeDispatch("instance apply", applyCount, 1, 1);
        } catch (BackendUnavailableException e) {
            programs.rejectInstanceRoute();
            throw new ProgramAvailability.Failure(ProgramAvailability.Feature.INSTANCE_CULL, e);
        }
        checkedCullCount = cullCount;
        checkedApplyCount = applyCount;
    }

    private void copyInstancePage(long sourceAddress, long dst, long size) {
        FrameSet fs = frame();
        appendInstanceCopy(instanceCopyCmd, fs.instanceUpload, fs.instanceCopies, objectStorage.objectBuffer().vkBuffer(),
                sourceAddress, dst, size);
    }

    private void appendInstanceCopy(VkCommandBuffer cmd, VkBuffer upload, VkBuffer copies, long destination,
                                    long sourceAddress, long dst, long size) {
        // Snapshot only the live bytes. Consecutive host writes share cache lines even for
        // sparse pages whose final object offsets are far apart.
        long src = uploadPosition;
        MemoryUtil.memCopy(sourceAddress, upload.mappedAddress() + src, size);
        uploadPosition += size;
        if (scatterUploads && size <= MAX_SCATTER_BYTES) {
            long ptr = copies.mappedAddress() + (long) scatterCount * SCATTER_STRIDE;
            MemoryUtil.memPutInt(ptr, (int) (src >>> 2));
            MemoryUtil.memPutInt(ptr + 4, (int) (dst >>> 2));
            MemoryUtil.memPutInt(ptr + 8, (int) (size >>> 2));
            scatterCount++;
        } else {
            appendCopyRegion(cmd, upload.vkBuffer(), destination, src, dst, size);
        }
    }

    private void flushInstanceCopies(VkCommandBuffer cmd, VkBuffer upload, VkBuffer copies, VkBuffer destination) {
        uploadPosition = 0;
        boolean mixed = copyRegionCount > 0 && scatterCount > 0;
        flushCopyRegions(cmd, destination.vkBuffer());
        if (scatterCount == 0) {
            return;
        }
        if (mixed) {
            VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT);
        }
        VkComputePipeline pipeline = programs.scatterPipeline();
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.handle());
        writer.storage(0, copies).storage(1, upload).storage(2, destination);
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.layout());
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var offset = stack.mallocInt(1);
            for (int first = 0; first < scatterCount; ) {
                int count = Math.min(scatterCount - first, maxUploadGroups);
                offset.put(0, first);
                VK10.vkCmdPushConstants(cmd, pipeline.layout().pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0,
                        offset);
                VK10.vkCmdDispatch(cmd, count, 1, 1);
                first += count;
            }
        }
        scatterCount = 0;
    }

    private void appendCopyRegion(VkCommandBuffer cmd, long srcBuffer, long dstBuffer, long src, long dst, long size) {
        if (copyRegionCount > 0 && srcBuffer == copySrcBuffer) {
            VkBufferCopy last = copyRegions.get(copyRegionCount - 1);
            if (last.srcOffset() + last.size() == src && last.dstOffset() + last.size() == dst) {
                last.size(last.size() + size);
                return;
            }
        }
        if (copyRegionCount > 0 && (srcBuffer != copySrcBuffer || copyRegionCount == COPY_REGION_CAP)) {
            flushCopyRegions(cmd, dstBuffer);
        }
        copySrcBuffer = srcBuffer;
        copyRegions.get(copyRegionCount++)
                   .set(src, dst, size);
    }

    private void flushCopyRegions(VkCommandBuffer cmd, long dstBuffer) {
        if (copyRegionCount == 0) {
            return;
        }
        copyRegions.position(0)
                   .limit(copyRegionCount);
        VK10.vkCmdCopyBuffer(cmd, copySrcBuffer, dstBuffer, copyRegions);
        copyRegions.clear();
        copyRegionCount = 0;
    }

    private void sortDraws() {
        allDraws.clear();
        for (Group<?> group : groups.values()) {
            var draws = group.indirectDraws;
            for (int i = 0; i < draws.size(); i++) {
                allDraws.add(draws.get(i));
            }
        }
        allDraws.sort(UBER_DRAW_COMPARATOR);

        uberMultiDraws.clear();
        uberOitMultiDraws.clear();
        uberOitAdditiveMultiDraws.clear();
        meshMultiDraws.clear();
        meshOitMultiDraws.clear();
        meshOitAdditiveMultiDraws.clear();
        int uberStart = 0;
        int meshStart = 0;
        ProgramGeneration required = ProgramGeneration.NONE;
        ProgramGeneration meshRequired = ProgramGeneration.NONE;
        for (int i = 0; i < allDraws.size(); i++) {
            IndirectDraw draw = allDraws.get(i);
            IndirectDraw next = i == allDraws.size() - 1 ? null : allDraws.get(i + 1);
            required = required.max(draw.required());
            meshRequired = meshRequired.max(draw.required());
            boolean uberSplit = next == null || incompatibleUber(draw, next)
                    || blendsSortedBlocks() && (draw.blendsSorted() || next.blendsSorted());
            boolean additive = OitTransparency.additive(draw.material());
            boolean oit = OitTransparency.orderIndependent(draw.material());
            if (uberSplit || draw.instanceType() != next.instanceType()) {
                (additive ? meshOitAdditiveMultiDraws : oit ? meshOitMultiDraws : meshMultiDraws).add(
                        new MeshDrawRun(draw.material(), draw.embeddedVariant(), draw.instanceType(), meshStart,
                                i + 1, meshRequired));
                meshStart = i + 1;
                meshRequired = ProgramGeneration.NONE;
            }
            if (uberSplit) {
                (additive ? uberOitAdditiveMultiDraws : oit ? uberOitMultiDraws : uberMultiDraws).add(
                        new UberDraw(draw.material(), draw.embeddedVariant(), uberStart, i + 1, required));
                uberStart = i + 1;
                required = ProgramGeneration.NONE;
            }
        }
        if (blendsSortedBlocks()) sortedBlocks.select(uberOitMultiDraws);
    }

    /**
     * Whether the culls list blocks sorted by view depth from near to far ({@link IndirectInstancer#listNearFirst}).
     */
    boolean ordersSortedBlocks() {
        return !direct;
    }

    /**
     * Whether blocks sorted by view depth may skip the order-independent insert.
     */
    private boolean blendsSortedBlocks() {
        return blendsBlocks && ordersSortedBlocks()
                && ProgramAvailability.allows(ProgramAvailability.Feature.SORTED_BLOCKS);
    }

    /**
     * Whether the producer of the frame's sorted blocks for {@link SortedLayer}'s {@code flags} is built; requests it.
     */
    boolean sortedProducerReady(OitInsertMode mode, int flags) {
        var first = sortedBlocks.largest();
        var selection = programs.uber().mlabProducerPipeline(mode, first.material(), first.embedded(),
                BackendConfig.INSTANCE.lightSmoothness(), flags);
        return selection != null && selection.generation().culledBy(cullTypes).covers(first.required());
    }

    /**
     * Whether every additive draw can write its depth range and read a block's transmittance there; requests what is
     * missing.
     */
    boolean additiveSlicesReady(OitInsertMode mode) {
        var smoothness = BackendConfig.INSTANCE.lightSmoothness();
        boolean ready = true;
        for (UberDraw batch : uberOitAdditiveMultiDraws) {
            ready &= programs.uber().additiveRangePipeline(batch.material(), batch.embedded(), smoothness) != null;
            ready &= programs.uber().mlabProducerPipeline(mode, batch.material(), batch.embedded(), smoothness,
                    SortedLayer.ACTIVE) != null;
        }
        return ready;
    }

    /**
     * Whether every order-independent draw besides the sorted blocks can be inserted in {@code mode}; requests what is
     * missing.
     */
    boolean insertReady(OitInsertMode mode) {
        var smoothness = BackendConfig.INSTANCE.lightSmoothness();
        boolean ready = true;
        for (var batches : List.of(sortedBlocks.rest(), uberOitAdditiveMultiDraws)) {
            for (UberDraw batch : batches) {
                var selection = programs.uber().mlabProducerPipeline(mode, batch.material(), batch.embedded(), smoothness);
                ready &= selection != null && selection.generation().culledBy(cullTypes).covers(batch.required());
            }
        }
        return ready;
    }

    @Nullable VkComputePipeline sortedMergePipeline() {
        return programs.sortedMergePipeline(sortedBlocks.type());
    }

    /**
     * The culls' output and what the merge reads of their input.
     */
    void writeSortedMerge(VkDescriptorLayout layout) {
        FrameSet fs = frame();
        writer.storage(0, fs.draw)
              .storage(1, objectStorage.objectBuffer())
              .storage(2, fs.indexTable)
              .storage(3, fs.model)
              .storage(7, fs.matrices);
        Uniforms.bindAll(writer, fs.frameUbo.vkBuffer());
        writeHeap(layout, BufferBindings.HEAP_CULL);
    }

    /**
     * Draws command {@code draw} of {@code draws} with the producer of the frame's sorted blocks; {@code reads} writes
     * what it reads besides.
     */
    void drawSorted(OitInsertMode mode, VkCommandBuffer cmd, VkOitRenderer.OitFrame f, int flags, VkBuffer indices,
                    VkBuffer draws, int draw, Runnable reads) {
        FrameSet fs = frame();
        var first = sortedBlocks.largest();
        Material material = first.material();
        VkGraphicsPipeline pipeline = programs.uber().mlabProducerPipeline(mode, material, first.embedded(),
                BackendConfig.INSTANCE.lightSmoothness(), flags).pipeline();
        materialState.begin();
        long handle = pipeline.variant(null, DepthState.undepthed(material));
        materialState.rebind(handle);
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
        materialState.producer(cmd, material);
        writeUberCommon(fs, pipeline.layout(), indices, draws);
        writeLineFrame(fs, material);
        writer.uniform(16, f.projection()).uniform(17, f.dynamicTransforms());
        if (!VkPrograms.bindlessTexturesEnabled()) {
            writeAtlasTrio(f.textureManager(), material.texture(), VkContext.sampler(MaterialSamplers.get(material)),
                    f.overlayView(), f.overlaySampler(), f.lightmapView());
        }
        writeLightFog(fs, f.fog(), f.lights(), f.globals(), f.renderOriginSlice());
        reads.run();
        writer.uniform(23, renderPassUniforms.embedDraw(draw));
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout());
        VK10.vkCmdDrawIndexedIndirect(cmd, draws.vkBuffer(), (long) draw * DRAW_COMMAND_STRIDE, 1,
                DRAW_COMMAND_STRIDE);
    }

    // The table refresh resolves every material texture before the pass opens, including its first upload.
    void prepareTextures(TextureManager textureManager, GpuTextureView overlayView, GpuTextureView lightmapView,
                         GpuSampler loSampler) {
        if (VkPrograms.bindlessTexturesEnabled()) {
            VkBindlessTable.refresh(textureManager);
            VkBindlessTable.setReserved(VkBindlessTable.SLOT_OVERLAY, overlayView, loSampler);
            VkBindlessTable.setReserved(VkBindlessTable.SLOT_LIGHTMAP, lightmapView, loSampler);
            return;
        }
        for (UberDraw multiDraw : uberMultiDraws) {
            textureManager.getTexture(multiDraw.material().texture());
        }
        for (UberDraw multiDraw : uberOitMultiDraws) {
            textureManager.getTexture(multiDraw.material().texture());
        }
        for (UberDraw multiDraw : uberOitAdditiveMultiDraws) {
            textureManager.getTexture(multiDraw.material().texture());
        }
    }

    private void dispatchPass2Compute() {
        VkCommandBuffer cmd = VkContext.beginCommands();
        VkContext.pushLabel(cmd, "flywheel:vk/instance_pass2");
        long pyramidSampler = VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
        dispatchCullPass(cmd, pyramidSampler, frameCull.pass2(), true);
        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT);
        dispatchOrderPass(cmd, true);
        dispatchApplyPass(cmd, true);
        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT | VK10.VK_ACCESS_SHADER_READ_BIT);
        VkContext.popLabel(cmd);
        VkContext.submitCommands(cmd);
        pass2Pending = true;
    }

    private void dispatchCullPass(VkCommandBuffer cmd, long pyramidSampler, VkComputePipeline pipeline, boolean pass2) {
        FrameSet fs = frame();
        VkContext.pushLabel(cmd, "flywheel:vk/instance_cull");
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.handle());
        writer.storage(0, objectStorage.frameDescriptorBuffer())
              .storage(1, objectStorage.objectBuffer())
              .storage(2, pass2 ? fs.indexTable2 : fs.indexTable)
              .storage(3, pass2 ? fs.model2 : fs.model)
              .storage(6, fs.visWords)
              .storage(7, fs.matrices)
              .sampler(10, cullPyramidView, pyramidSampler);
        Uniforms.bindAll(writer, fs.frameUbo.vkBuffer());
        writeHeap(pipeline.layout(), BufferBindings.HEAP_CULL);
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.layout());
        VK10.vkCmdDispatch(cmd, objectStorage.pageSlotCount(), 1, 1);
        VkContext.popLabel(cmd);
    }

    /**
     * Ordered instancers' visible instances in page order, after the pass's cull and its barrier.
     */
    private void dispatchOrderPass(VkCommandBuffer cmd, boolean pass2) {
        int count = orderedInstancers.count();
        if (count == 0) {
            return;
        }
        FrameSet fs = frame();
        VkContext.pushLabel(cmd, "flywheel:vk/instance_order");
        VkComputePipeline pipeline = programs.orderPipeline();
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.handle());
        writer.storage(BufferBindings.PAGE_FRAME_DESCRIPTOR, objectStorage.frameDescriptorBuffer())
              .storage(BufferBindings.ORDERED_MODEL, fs.orderedModels)
              .storage(BufferBindings.DRAW_INSTANCE_INDEX, pass2 ? fs.indexTable2 : fs.indexTable)
              .storage(BufferBindings.MODEL, pass2 ? fs.model2 : fs.model)
              .storage(BufferBindings.ORDERED_PAGE, fs.orderedPages)
              .storage(BufferBindings.VIS_WORDS, fs.visWords);
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.layout());
        VK10.vkCmdDispatch(cmd, count, 1, 1);
        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT);
        VkContext.popLabel(cmd);
    }

    private void dispatchApplyPass(VkCommandBuffer cmd, boolean pass2) {
        FrameSet fs = frame();
        VkContext.pushLabel(cmd, "flywheel:vk/instance_apply");
        VkComputePipeline pipeline = programs.applyPipeline();
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.handle());
        writer.storage(3, pass2 ? fs.model2 : fs.model).storage(4, pass2 ? fs.draw2 : fs.draw);
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.layout());
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VK10.vkCmdPushConstants(cmd, pipeline.layout().pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0,
                    stack.ints(frameDrawCount));
        }
        VK10.vkCmdDispatch(cmd, Mth.positiveCeilDiv(frameDrawCount, VkCaps.SUBGROUP_SIZE), 1, 1);
        VkContext.popLabel(cmd);
    }

    private void drawPass2IfPending() {
        if (!pass2Pending) {
            return;
        }
        pass2Pending = false;
        submitOpaque(renderModelView, true);
    }

    private void publishDirectUploads() {
        VkCommandBuffer cmd = VkContext.beginCommands();
        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT | VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | meshVisualDstStageBits(),
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT);
        VkContext.submitCommands(cmd);
    }

    private void dispatchCompute(long terrainPyramid) {
        VkCommandBuffer cmd = VkContext.beginCommands();
        VkContext.pushLabel(cmd, "flywheel:vk/instance_compute");
        long pyramidSampler = VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));

        if (terrainPyramid != 0L) {
            cullPyramidView = terrainPyramid;
        } else {
            VkContext.pushLabel(cmd, "flywheel:vk/hiz");
            generatePyramid(cmd, pyramidSampler);
            VkContext.popLabel(cmd);
        }

        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT | VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | meshVisualDstStageBits(),
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT);

        dispatchCullPass(cmd, pyramidSampler, frameCull.pass1(), false);
        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT);
        dispatchOrderPass(cmd, false);
        dispatchApplyPass(cmd, false);
        emitMeshVisualCommands(cmd);
        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | meshVisualDstStageBits(),
                VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT | VK10.VK_ACCESS_SHADER_READ_BIT);
        VkContext.popLabel(cmd);
        VkContext.submitCommands(cmd);
    }

    private void generatePyramid(VkCommandBuffer cmd, long sampler) {
        Minecraft mc = Minecraft.getInstance();
        depthPyramid.resize(mc.gameRenderer.mainRenderTarget().width, mc.gameRenderer.mainRenderTarget().height);
        cullPyramidView = depthPyramid.sampledView();

        GpuTextureView depthTexView = mc.gameRenderer.mainRenderTarget().getDepthTextureView();
        if (depthTexView == null) {
            return;
        }
        depthPyramid.regenerate(cmd, VkContext.imageView(depthTexView), sampler, programs.downsampleFirstPipeline(),
                programs.downsampleSecondPipeline(), writer,
                programs.hiZRoute() == VkPrograms.HiZRoute.SINGLE_MIP);
    }

    private void submitOpaque(Matrix4fc modelViewMatrix, boolean pass2) {
        GpuBuffer vertexBuffer = meshPool.vertexBuffer();
        GpuBuffer indexBuffer = meshPool.indexBuffer();
        if (vertexBuffer == null || indexBuffer == null) {
            return;
        }

        GpuBufferSlice projection = RenderSystem.getProjectionMatrixBuffer();
        GpuBufferSlice fog = RenderSystem.getShaderFog();
        GpuBufferSlice lights = RenderSystem.getShaderLights();
        GpuBuffer globals = RenderSystem.getGlobalSettingsUniform();
        if (projection == null || fog == null || lights == null || globals == null) {
            return;
        }
        GpuBufferSlice dynamicTransforms = renderPassUniforms.dynamicTransforms(modelViewMatrix);
        GpuBufferSlice renderOriginSlice = renderPassUniforms.renderOriginSlice();

        Minecraft mc = Minecraft.getInstance();
        RenderTarget target = mc.gameRenderer.mainRenderTarget();
        GpuTextureView colorView = target.getColorTextureView();
        GpuTextureView depthView = target.getDepthTextureView();
        if (colorView == null || depthView == null) {
            return;
        }
        int width = target.width;
        int height = target.height;

        TextureManager textureManager = mc.getTextureManager();
        GpuSampler loSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        prepareTextures(textureManager, mc.gameRenderer.overlayTexture().getTextureView(), mc.gameRenderer.lightmap(),
                loSampler);
        long overlayView = VkContext.imageView(mc.gameRenderer.overlayTexture().getTextureView());
        long lightmapView = VkContext.imageView(mc.gameRenderer.lightmap());
        long overlaySampler = VkContext.sampler(loSampler);

        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        FlwPassBarrier.expectFramebufferProducer();
        var targetPass = pass2 ? opaquePass2 : opaquePass;
        try (RenderPass pass = encoder.createRenderPass(targetPass.descriptor(colorView, depthView, width, height))) {
            VkCommandBuffer cmd = VkContext.renderPass(pass).commandBuffer;
            VkCmd.setViewportScissor(cmd, width, height);

            // Pass 2 submits the indexed disocclusion draws on both backends.
            if (pass2 || !wantsMeshletBounds()) {
                VK10.vkCmdBindIndexBuffer(cmd, VkContext.buffer(indexBuffer), 0L, VK10.VK_INDEX_TYPE_UINT32);
                VkCmd.bindVertexBuffer(cmd, VkContext.buffer(vertexBuffer));
            }

            VkContext.pushLabel(cmd, pass2 ? "flywheel:vk/opaque_pass2" : "flywheel:vk/opaque");
            drawSolid(cmd, projection, dynamicTransforms, fog, lights, globals, renderOriginSlice,
                    textureManager, overlayView, overlaySampler, lightmapView, VkContext.colorFormat(colorView),
                    #if MC >= 26.4 VkContext.subpass(pass), #endif pass2);
            VkContext.popLabel(cmd);
        } finally {
            FlwPassBarrier.clear();
        }
    }

    private void uploadLight(LightStorage light, FrameSet fs) {
        int bytes = light.sectionDataBytes();
        if (bytes == 0) {
            lightReady = false;
            return;
        }
        fs.lightSections.ensureCapacity(bytes);
        if (!light.changed.isEmpty()) {
            frames[0].lightPending.or(light.changed);
            frames[1].lightPending.or(light.changed);
            light.changed.clear();
        }
        BitSet pending = fs.lightPending;
        if (!pending.isEmpty()) {
            long dstBase = fs.lightSections.mappedAddress();
            for (int i = pending.nextSetBit(0); i >= 0; i = pending.nextSetBit(i + 1)) {
                MemoryUtil.memCopy(light.arena.indexToPointer(i),
                        dstBase + (long) i * LightStorage.SECTION_SIZE_BYTES, LightStorage.SECTION_SIZE_BYTES);
            }
            pending.clear();
        }
        if (light.checkNeedsLutRebuildAndClear()) {
            cachedLut = light.createLut();
            for (FrameSet frame : frames) {
                frame.lutPending.clear();
                frame.lutPending.set(0, cachedLut.size());
            }
        }
        if (!fs.lutPending.isEmpty()) {
            assert cachedLut != null;
            int size = cachedLut.size();
            fs.lightLut.ensureCapacity((long) size * Integer.BYTES);
            long ptr = fs.lightLut.mappedAddress();
            for (int start = fs.lutPending.nextSetBit(0); start >= 0; ) {
                int end = fs.lutPending.nextClearBit(start);
                for (int i = start; i < end; i++) {
                    MemoryUtil.memPutInt(ptr + (long) i * Integer.BYTES, cachedLut.getInt(i));
                }
                start = fs.lutPending.nextSetBit(end);
            }
            fs.lutPending.clear();
        }
        lightReady = true;
    }

    void writeAtlasTrio(TextureManager textureManager, Identifier texture, long atlasSampler,
                        long overlayView, long overlaySampler, long lightmapView) {
        long atlasView = VkContext.imageView(textureManager.getTexture(texture).getTextureView());
        writer.sampler(10, atlasView, atlasSampler)
              .sampler(11, overlayView, overlaySampler)
              .sampler(12, lightmapView, overlaySampler);
    }

    private void writeUberCommon(FrameSet fs, VkDescriptorLayout layout, VkBuffer indexTable, VkBuffer drawBuffer) {
        writeHeap(layout, BufferBindings.HEAP_DRAW);
        writer.storage(1, objectStorage.objectBuffer())
              .storage(2, indexTable)
              .storage(4, drawBuffer)
              .storage(7, fs.matrices)
              .uniform(21, renderPassUniforms.material(0));
    }

    private void writeLineFrame(FrameSet fs, Material material) {
        if (material.shaders().vertexSource().equals(StandardMaterialShaders.LINE.vertexSource()))
            writer.uniform(41, fs.frameUbo);
    }

    void writeLight(FrameSet fs) {
        writer.storage(5, lightReady ? fs.lightLut : zeroBuffer)
              .storage(6, lightReady ? fs.lightSections : zeroBuffer);
    }

    void writeLightFog(FrameSet fs, GpuBufferSlice fog, GpuBufferSlice lights, GpuBuffer globals,
                       GpuBufferSlice renderOrigin) {
        writeLight(fs);
        writer.uniform(18, fog)
              .uniform(19, lights)
              .uniform(20, globals)
              .uniform(22, renderOrigin);
    }

    /**
     * {@code additive}: only {@code ORDER_INDEPENDENT_ADDITIVE} draws (the emission pass); otherwise only the occluding
     * ones.
     */
    void drawOitProducerGeometry(VkCommandBuffer cmd, OitMode mode, VkOitRenderer.OitFrame f, boolean folded,
                                 boolean additive) {
        List<UberDraw> draws = additive ? uberOitAdditiveMultiDraws : uberOitMultiDraws;
        if (draws.isEmpty()) {
            return;
        }
        FrameSet fs = frame();
        var smoothness = BackendConfig.INSTANCE.lightSmoothness();
        boolean needsColor = mode != OitMode.DEPTH_RANGE;
        boolean bindless = VkPrograms.bindlessTexturesEnabled();
        materialState.begin();
        VkDescriptorLayout bound = null;
        for (UberDraw multiDraw : draws) {
            Material material = multiDraw.material();
            var selection = additive && mode == OitMode.DEPTH_RANGE
                    ? programs.uber().additiveRangePipeline(material, multiDraw.embedded(), smoothness)
                    : programs.uber().oitProducerPipeline(material, multiDraw.embedded(), smoothness, mode, folded);
            if (selection == null) {
                skipped(multiDraw.start(), multiDraw.end());
                continue;
            }
            VkGraphicsPipeline pipeline = selection.pipeline();
            long handle = oitPipeline(pipeline, DepthState.undepthed(material));
            if (materialState.rebind(handle)) VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
            materialState.producer(cmd, material);
            if (!VkDescriptorWriter.reuseBindless(cmd, bound, pipeline.layout())) {
                writeUberCommon(fs, pipeline.layout(), fs.indexTable, fs.draw);
                writeLineFrame(fs, material);
                writer.uniform(16, f.projection()).uniform(17, f.dynamicTransforms()).uniform(22, f.renderOriginSlice());
                if (!bindless) {
                    writeAtlasTrio(f.textureManager(), material.texture(),
                            VkContext.sampler(MaterialSamplers.get(material)),
                            f.overlayView(), f.overlaySampler(), f.lightmapView());
                    #if MC < 26.4
                    if (needsColor) writer.sampler(15, f.blueNoiseView(), f.blueNoiseSampler());
                    #endif
                }
                writeLightFog(fs, f.fog(), f.lights(), f.globals(), f.renderOriginSlice());
                #if MC >= 26.4
                VkNativeOitPass.writeInputs(writer, mode);
                #else
                if (needsColor) VkWaveletOitChain.writeOitReads(writer, f, mode, folded);
                #endif
                bound = pipeline.layout();
            }
            submitUberDraws(cmd, fs.draw, multiDraw, bound, selection.generation());
        }
    }

    /**
     * The occluding draws, which insert.
     */
    void drawMlabProducerGeometry(OitInsertMode oitMode, VkCommandBuffer cmd, VkOitRenderer.OitFrame f,
                                  VkMlabBuffers mlab) {
        drawMlabGeometry(oitMode, cmd, f, mlab, oit.sortedLayer.blends() ? sortedBlocks.rest() : uberOitMultiDraws, 0,
                null);
    }

    /**
     * {@code ORDER_INDEPENDENT_ADDITIVE} draws, after every insert: they read the finished samples into the emission
     * target. {@code reads} writes what they read besides.
     */
    void drawMlabEmissionGeometry(OitInsertMode oitMode, VkCommandBuffer cmd, VkOitRenderer.OitFrame f,
                                  VkMlabBuffers mlab, Runnable reads) {
        drawMlabGeometry(oitMode, cmd, f, mlab, uberOitAdditiveMultiDraws,
                oit.sortedLayer.slices() ? SortedLayer.ACTIVE : 0, reads);
    }

    private void drawMlabGeometry(OitInsertMode oitMode, VkCommandBuffer cmd, VkOitRenderer.OitFrame f,
                                  VkMlabBuffers mlab, List<UberDraw> draws, int sorted, @Nullable Runnable reads) {
        if (draws.isEmpty()) {
            return;
        }
        FrameSet fs = frame();
        var smoothness = BackendConfig.INSTANCE.lightSmoothness();
        boolean bindless = VkPrograms.bindlessTexturesEnabled();
        materialState.begin();
        VkDescriptorLayout bound = null;
        for (UberDraw multiDraw : draws) {
            Material material = multiDraw.material();
            var selection = programs.uber().mlabProducerPipeline(oitMode, material, multiDraw.embedded(),
                    smoothness, sorted);
            if (selection == null) {
                skipped(multiDraw.start(), multiDraw.end());
                continue;
            }
            VkGraphicsPipeline pipeline = selection.pipeline();
            long handle = oitPipeline(pipeline, DepthState.undepthed(material));
            if (materialState.rebind(handle)) VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
            materialState.producer(cmd, material);
            if (!VkDescriptorWriter.reuseBindless(cmd, bound, pipeline.layout())) {
                writeUberCommon(fs, pipeline.layout(), fs.indexTable, fs.draw);
                writeLineFrame(fs, material);
                writer.uniform(16, f.projection()).uniform(17, f.dynamicTransforms());
                if (!bindless) {
                    writeAtlasTrio(f.textureManager(), material.texture(),
                            VkContext.sampler(MaterialSamplers.get(material)),
                            f.overlayView(), f.overlaySampler(), f.lightmapView());
                }
                writeLightFog(fs, f.fog(), f.lights(), f.globals(), f.renderOriginSlice());
                mlab.bind(writer);
                if (reads != null) reads.run();
                bound = pipeline.layout();
            }
            submitUberDraws(cmd, fs.draw, multiDraw, bound, selection.generation());
        }
    }

    // 26.4: renderpearl passes are VkRenderPasses; draws bind the variant for target, the open pass's subpass.
    void drawSolid(VkCommandBuffer cmd, GpuBufferSlice projection, GpuBufferSlice dynamicTransforms,
                   GpuBufferSlice fog, GpuBufferSlice lights, GpuBuffer globals, GpuBufferSlice renderOriginSlice,
                   TextureManager textureManager, long overlayView, long overlaySampler, long lightmapView,
                   int colorFormat, #if MC >= 26.4 VkGraphicsPipeline.Subpass target, #endif boolean pass2) {
        drawVertexPath(cmd, projection, dynamicTransforms, fog, lights, globals, renderOriginSlice,
                textureManager, overlayView, overlaySampler, lightmapView, colorFormat,
                #if MC >= 26.4 target, #endif pass2);
    }

    private void drawVertexPath(VkCommandBuffer cmd, GpuBufferSlice projection, GpuBufferSlice dynamicTransforms,
                                GpuBufferSlice fog, GpuBufferSlice lights, GpuBuffer globals,
                                GpuBufferSlice renderOriginSlice,
                                TextureManager textureManager, long overlayView, long overlaySampler, long lightmapView,
                                int colorFormat, #if MC >= 26.4 VkGraphicsPipeline.Subpass target, #endif
                                boolean pass2) {
        if (uberMultiDraws.isEmpty()) {
            return;
        }
        FrameSet fs = frame();
        VkBuffer indexTable = pass2 ? fs.indexTable2 : fs.indexTable;
        VkBuffer drawBuffer = pass2 ? fs.draw2 : fs.draw;
        var smoothness = BackendConfig.INSTANCE.lightSmoothness();
        boolean bindless = VkPrograms.bindlessTexturesEnabled();
        materialState.begin();
        VkDescriptorLayout bound = null;
        for (UberDraw multiDraw : uberMultiDraws) {
            Material material = multiDraw.material();
            var selection = programs.uber().drawPipeline(material, multiDraw.embedded(), smoothness, colorFormat,
                    programs.depthFormat());
            if (selection == null) {
                skipped(multiDraw.start(), multiDraw.end());
                continue;
            }
            VkGraphicsPipeline pipeline = selection.pipeline();
            long handle = pipeline.variant(#if MC >= 26.4 target #else null #endif, DepthState.draw(material));
            if (materialState.rebind(handle)) VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
            materialState.draw(cmd, material);

            if (!VkDescriptorWriter.reuseBindless(cmd, bound, pipeline.layout())) {
                if (!bindless) {
                    writeAtlasTrio(textureManager, material.texture(), VkContext.sampler(MaterialSamplers.get(material)),
                            overlayView, overlaySampler, lightmapView);
                }
                writeUberCommon(fs, pipeline.layout(), indexTable, drawBuffer);
                writeLineFrame(fs, material);
                writer.uniform(16, projection).uniform(17, dynamicTransforms);
                writeLightFog(fs, fog, lights, globals, renderOriginSlice);
                bound = pipeline.layout();
            }
            submitUberDraws(cmd, drawBuffer, multiDraw, bound, selection.generation());
        }
    }

    @Override
    public boolean hasTranslucentInstances() {
        return !uberOitMultiDraws.isEmpty() || !uberOitAdditiveMultiDraws.isEmpty();
    }

    @Override
    public boolean renderOit(LightStorage _, EnvironmentStorage _,
                             @Nullable ChunkSectionsToRender chunks, @Nullable BerTranslucentCapture ber,
                             #if MC < 26.3 @Nullable FabulousCaptures fabulous, #endif
                             @Nullable SodiumTerrainOitReplay terrain) {
        drawPass2IfPending();
        if (BackendDebugFlags.SKIP_OIT) {
            return false;
        }
        return oit.render(chunks, ber, #if MC < 26.3 fabulous, #endif terrain);
    }

    @Override
    public boolean renderNativeOit(LightStorage _, EnvironmentStorage _,
                                   NativeOitReplay replay) {
        drawPass2IfPending();
        if (BackendDebugFlags.SKIP_OIT) {
            return false;
        }
        return oit.renderNative(replay);
    }

    @Override
    public void renderCrumbling(List<Engine.CrumblingBlock> crumblingBlocks) {
        var byType = doCrumblingSort(crumblingBlocks, IndirectInstancer::fromState);
        if (byType.isEmpty()) {
            return;
        }
        GpuBuffer vertexBuffer = meshPool.vertexBuffer();
        GpuBuffer indexBuffer = meshPool.indexBuffer();
        if (vertexBuffer == null || indexBuffer == null) {
            return;
        }
        GpuBufferSlice projection = RenderSystem.getProjectionMatrixBuffer();
        GpuBufferSlice fog = RenderSystem.getShaderFog();
        GpuBufferSlice lights = RenderSystem.getShaderLights();
        GpuBuffer globals = RenderSystem.getGlobalSettingsUniform();
        if (projection == null || fog == null || lights == null || globals == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        RenderTarget target = mc.gameRenderer.mainRenderTarget();
        GpuTextureView colorView = target.getColorTextureView();
        GpuTextureView depthView = target.getDepthTextureView();
        if (colorView == null || depthView == null) {
            return;
        }
        GpuBufferSlice dynamicTransforms = renderPassUniforms.dynamicTransforms(renderModelView);
        GpuBufferSlice renderOriginSlice = renderPassUniforms.renderOriginSlice();
        var smoothness = BackendConfig.INSTANCE.lightSmoothness();
        FrameSet fs = frame();

        TextureManager tm = mc.getTextureManager();
        // A crack texture's first lookup uploads it, which a render pass cannot record.
        for (var progress : byType.values()) {
            for (int stage : progress.keySet()) tm.getTexture(ModelBakery.BREAKING_LOCATIONS.get(stage));
        }
        long atlasSampler = VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR, true));
        long loSampler = VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
        long crackSampler = VkContext.sampler(RenderSystem.getSamplerCache().getRepeat(FilterMode.NEAREST));
        long overlayView = VkContext.imageView(mc.gameRenderer.overlayTexture().getTextureView());
        long lightmapView = VkContext.imageView(mc.gameRenderer.lightmap());
        long vertexVk = VkContext.buffer(vertexBuffer);
        long indexVk = VkContext.buffer(indexBuffer);
        int width = mc.gameRenderer.mainRenderTarget().width;
        int height = mc.gameRenderer.mainRenderTarget().height;

        SimpleMaterial.Builder crumblingMaterial = SimpleMaterial.builder();

        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        FlwPassBarrier.expectFramebufferProducer();
        try (RenderPass pass = encoder.createRenderPass(() -> "flywheel:vk/crumbling",
                colorView, Optional.empty(), depthView, OptionalDouble.empty())) {
            VkCommandBuffer cmd = VkContext.renderPass(pass).commandBuffer;
            VkCmd.setViewportScissor(cmd, width, height);
            boolean indexedBound = false;

            VkContext.pushLabel(cmd, "flywheel:vk/crumbling");
            materialState.begin();
            VkBuffer objectBuffer = objectStorage.objectBuffer();
            CrumblingFrame cf = new CrumblingFrame(fs, objectBuffer, tm, crackSampler, overlayView, lightmapView,
                    loSampler, projection, dynamicTransforms, fog, lights, renderOriginSlice, vertexVk, indexVk,
                    VkContext.colorFormat(colorView) #if MC >= 26.4 , VkContext.subpass(pass) #endif);
            for (var groupEntry : byType.entrySet()) {
                InstanceType<?> instanceType = groupEntry.getKey().instanceType();

                for (var progressEntry : groupEntry.getValue().int2ObjectEntrySet()) {
                    long crackView = VkContext.imageView(tm.getTexture(
                            ModelBakery.BREAKING_LOCATIONS.get(progressEntry.getIntKey())).getTextureView());

                    for (var pair : progressEntry.getValue()) {
                        IndirectInstancer<?> instancer = pair.getFirst();
                        // Without a drawable mesh its instances have no pages.
                        if (instancer.draws().isEmpty()) continue;
                        int firstInstance = instancer.local2ObjectUintOffset(pair.getSecond().index);

                        for (IndirectDraw draw : instancer.draws()) {
                            var mesh = draw.mesh();
                            if (mesh.isInvalid()) {
                                continue;
                            }
                            CommonCrumbling.applyCrumblingProperties(crumblingMaterial, draw.material());
                            if (drawMeshCrumbling(cmd, cf, instanceType, draw, firstInstance, crumblingMaterial,
                                    crackView)) {
                                continue;
                            }
                            VkGraphicsPipeline pipeline = programs.uber().crumblingPipeline(instanceType,
                                    smoothness, cf.colorFormat(), programs.depthFormat());
                            if (pipeline == null) {
                                ShaderWarmup.skipped(draw.material(), instanceType);
                                continue;
                            }
                            long handle = pipeline.variant(#if MC >= 26.4 cf.target() #else null #endif,
                                    DepthState.undepthed(crumblingMaterial));
                            if (materialState.rebind(handle)) {
                                VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
                            }
                            materialState.crumbling(cmd, crumblingMaterial);

                            writer.storage(1, objectBuffer);
                            writeHeap(pipeline.layout(), BufferBindings.HEAP_DRAW);
                            writeLight(fs);
                            writeAtlasTrio(tm, draw.material().texture(), atlasSampler, overlayView, loSampler,
                                    lightmapView);
                            writer.sampler(13, crackView, crackSampler)
                                  .uniform(16, projection)
                                  .uniform(17, dynamicTransforms)
                                  .uniform(18, fog)
                                  .uniform(19, lights)
                                  .uniform(20, globals)
                                  .uniform(21, renderPassUniforms.material(
                                          MaterialEncoder.packProperties(crumblingMaterial)))
                                  .uniform(22, renderOriginSlice);
                            writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout());

                            if (!indexedBound) {
                                VK10.vkCmdBindIndexBuffer(cmd, indexVk, 0L, VK10.VK_INDEX_TYPE_UINT32);
                                VkCmd.bindVertexBuffer(cmd, vertexVk);
                                indexedBound = true;
                            }
                            VK10.vkCmdDrawIndexed(cmd, mesh.indexCount(), 1, mesh.firstIndex(), mesh.baseVertex(),
                                    firstInstance);
                        }
                    }
                }
            }
            VkContext.popLabel(cmd);
        } finally {
            FlwPassBarrier.clear();
        }
    }

    boolean drawMeshCrumbling(VkCommandBuffer _, CrumblingFrame _, InstanceType<?> _, IndirectDraw _,
                              int _, SimpleMaterial.Builder _, long _) {
        return false;
    }

    @Override
    public void triggerFallback() {
        VkPrograms.kill();
        Minecraft mc = Minecraft.getInstance();
        mc.levelExtractor.allChanged();
    }

    @Override
    public MeshPool meshPool() {
        return meshPool;
    }

    @Override
    public void delete() {
        if (compute != null) compute.delete();
        instancers.values()
                  .forEach(IndirectInstancer::delete);

        super.delete();
        groups.clear();
        frameModels.clear();
        objectStorage.delete();
        meshPool.delete();
        renderPassUniforms.delete();
        zeroBuffer.delete();
        copyRegions.free();
        frames[0].delete();
        frames[1].delete();
        depthPyramid.delete();
        oit.delete();
        programs.release();
    }

    /**
     * {@code required}: the generation covering every draw.
     */
    record UberDraw(Material material, boolean embedded, int start, int end, ProgramGeneration required) {
    }

    record MeshDrawRun(Material material, boolean embedded, InstanceType<?> type, int start, int end,
                       ProgramGeneration required) {
    }

    IndirectDraw draw(int index) {
        return allDraws.get(index);
    }

    void skipped(int start, int end) {
        IndirectDraw.skipped(allDraws, start, end);
    }

    int cullTypes() {
        return cullTypes;
    }

    static final class FrameSet {
        // Port: the host's two-submit fence protects these snapshots along with the other frame buffers.
        final VkBuffer instanceUpload = new VkBuffer(VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT
                | VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, 256);
        final VkBuffer instanceCopies = storage(256);
        final BitSet lutPending = new BitSet();
        final VkBuffer indexTable = storage(256);
        final VkBuffer model = storage(256);
        final VkBuffer draw = indirectStorage(256);
        final VkBuffer visWords = storage(256);
        final VkBuffer indexTable2 = storage(256);
        final VkBuffer model2 = storage(256);
        final VkBuffer draw2 = indirectStorage(256);
        final VkBuffer orderedModels = storage(256);
        final VkBuffer orderedPages = storage(256);
        int orderedPageVersion = -1;
        int drawVersion = -1;
        final VkBuffer lightLut = storage(1L << 12);
        final VkBuffer lightSections = storage(1L << 16);
        final BitSet lightPending = new BitSet();
        final VkBuffer frameUbo = new VkBuffer(VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, Uniforms.VK_BYTES);
        final VkBuffer matrices = storage(1L << 12);
        @Nullable
        VkBuffer meshTaskCommands;
        @Nullable
        VkBuffer meshVisualModelView;

        private static VkBuffer storage(long size) {
            return new VkBuffer(VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, size);
        }

        private static VkBuffer indirectStorage(long size) {
            return new VkBuffer(VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT,
                    size);
        }

        void delete() {
            instanceUpload.delete();
            instanceCopies.delete();
            indexTable.delete();
            model.delete();
            draw.delete();
            visWords.delete();
            indexTable2.delete();
            model2.delete();
            draw2.delete();
            orderedModels.delete();
            orderedPages.delete();
            if (meshTaskCommands != null) {
                meshTaskCommands.delete();
            }
            lightLut.delete();
            lightSections.delete();
            frameUbo.delete();
            matrices.delete();
            if (meshVisualModelView != null) {
                meshVisualModelView.delete();
            }
        }
    }

    record CrumblingFrame(FrameSet fs, VkBuffer objectBuffer, TextureManager tm, long crackSampler, long overlayView,
                          long lightmapView, long loSampler, GpuBufferSlice projection,
                          GpuBufferSlice dynamicTransforms,
                          GpuBufferSlice fog, GpuBufferSlice lights, GpuBufferSlice renderOriginSlice,
                          long vertexVk, long indexVk, int colorFormat
                          #if MC >= 26.4 , VkGraphicsPipeline.Subpass target #endif) {
    }

    private final class Group<I extends Instance> {
        private final InstanceType<I> type;
        private final List<IndirectInstancer<I>> instancers = new ArrayList<>();
        private final List<IndirectDraw> indirectDraws = new ArrayList<>();

        Group(InstanceType<I> type) {
            this.type = type;
        }

        void add(IndirectInstancer<I> instancer, InstancerKey<I> key, MeshPool meshPool) {
            instancer.map(objectStorage);
            instancer.update(instancers.size(), -1);
            instancers.add(instancer);
            List<Model.ConfiguredMesh> meshes = key.model().meshes();
            for (int i = 0; i < meshes.size(); i++) {
                Model.ConfiguredMesh entry = meshes.get(i);
                MeshPool.PooledMesh mesh = meshPool.alloc(entry.mesh());
                IndirectDraw draw = new IndirectDraw(instancer, entry.material(), mesh, key.bias(), i, null);
                indirectDraws.add(draw);
                instancer.addDraw(draw);
                instancer.ordered |= SubmissionOrder.matters(entry.material());
            }
            if (ordersSortedBlocks()) instancer.listNearFirst();
            needsDrawSort = true;
        }

        boolean flushInstancers() {
            for (var it = instancers.iterator(); it.hasNext(); ) {
                IndirectInstancer<I> instancer = it.next();
                if (instancer.instanceCount() == 0) {
                    it.remove();
                    instancer.delete();
                }
            }
            if (indirectDraws.removeIf(IndirectDraw::deleted)) {
                needsDrawSort = true;
            }
            return indirectDraws.isEmpty();
        }
    }
}
