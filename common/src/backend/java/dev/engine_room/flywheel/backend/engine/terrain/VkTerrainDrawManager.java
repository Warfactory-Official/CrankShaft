package dev.engine_room.flywheel.backend.engine.terrain;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.FlwBackend;
import dev.engine_room.flywheel.backend.compile.ShaderWarmup;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.engine.RenderTargetPass;
import dev.engine_room.flywheel.backend.engine.SodiumTerrainOitReplay;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainDrawDispatcher.TranslucentBatch;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainDrawDispatcher.VisibleRegionBatch;
import dev.engine_room.flywheel.backend.vk.FlwPassBarrier;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkCmd;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.buffer.VkBuffer;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkComputePipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.SharedQuadIndexBuffer;
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataStorage;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.util.iterator.ReversibleObjectArrayIterator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTMeshShader;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferDeviceAddressInfo;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.Collection;
import java.util.Objects;

/**
 * Raw-Vulkan FULL terrain tier -- the VK twin of the GL {@code TerrainDrawDispatcher}, selected on a Vulkan host
 * by {@code TerrainDispatchers}.
 */
public final class VkTerrainDrawManager implements TerrainDispatcher {
    static final int REGION_SIZE = 256;
    static final int MAX_VISIBLE_REGIONS = 4096;
    private static final int STORAGE = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
    private static final int INDIRECT = VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT;
    private static final int UNIFORM = VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT;
    private static final int PASS_SOLID = 0;
    private static final int PASS_CUTOUT = 1;
    private static final int PASS_COUNT = 2;
    private static final int MAX_COMMANDS_PER_REGION = 7 * REGION_SIZE;
    private static final int MAX_TEMPORAL_COMMANDS_PER_REGION = MAX_COMMANDS_PER_REGION;
    private static final int COMMAND_STRIDE = 20;
    private static final int REGION_INPUT_STRIDE = TerrainRegionInput.STRIDE;
    private static final long CMD_BYTES_PER_REGION = ((long) MAX_COMMANDS_PER_REGION + MAX_TEMPORAL_COMMANDS_PER_REGION) * COMMAND_STRIDE;
    private static final long REGION_GEO_STRIDE = 8;
    private static final long REGION_RECEIVER_STRIDE = 16;
    private static final long DRAW_DATA_STRIDE = 32;
    private static final int PHASE_1 = 1;
    private static final int PHASE_2 = 2;
    @Nullable
    static VkTerrainTranslucentMeshDrawStrategy translucentMeshDrawStrategy;
    private static boolean unsupportedLogged;
    private static boolean initFailed;
    @Nullable
    private static VkTerrainMeshDrawStrategy meshDrawStrategy;
    private static long pendingPyramidView;
    @Nullable
    private static Runnable deferredPhase2;
    public final TerrainSectionRegistry registry;
    final VkDescriptorWriter writer = new VkDescriptorWriter();
    final VkTerrainHiZ hiz;
    final SharedQuadIndexBuffer sharedIndexBuffer = new SharedQuadIndexBuffer(
            SharedQuadIndexBuffer.IndexFormat.INTEGER);
    private final VkTerrainResidentBuffers residentBuffers;
    private final Long2LongOpenHashMap geoAddrCache = new Long2LongOpenHashMap();
    private final VkTerrainTranslucent translucent;
    private final VisibleRegionBatch solidBatch = new VisibleRegionBatch(PASS_SOLID);
    private final VisibleRegionBatch cutoutBatch = new VisibleRegionBatch(PASS_CUTOUT);
    private final CullBuffers[][] cull;
    private final VkBuffer[] chunkSectionUbo;
    /**
     * The (batch, parity, phase) cursor the registered mesh strategy reads during a drawOpaque call; the batch is null
     * between passes.
     */
    @Nullable
    public VisibleRegionBatch boundBatch;
    public int boundParity;
    public int boundPhase = PHASE_1;
    int frameParity;
    @Nullable
    private VkTerrainClassicDrawManager classicTranslucent;
    private final RenderTargetPass terrainPass = new RenderTargetPass(() -> "flywheel:vk/terrain");
    private final RenderTargetPass meshPass = new RenderTargetPass(() -> "flywheel:vk/terrain/mesh");
    private boolean opaqueReceiverData;
    private int residentParity;
    private boolean metadataSyncedThisFrame;

    public VkTerrainDrawManager() {
        cull = new CullBuffers[PASS_COUNT][2];
        chunkSectionUbo = new VkBuffer[2];
        try {
            residentBuffers = new VkTerrainResidentBuffers();
            registry = new TerrainSectionRegistry(residentBuffers, initialVisibilityRegions());
            hiz = new VkTerrainHiZ();
            translucent = new VkTerrainTranslucent(this);
            for (int p = 0; p < PASS_COUNT; p++) {
                cull[p][0] = new CullBuffers();
                cull[p][1] = new CullBuffers();
            }
            chunkSectionUbo[0] = new VkBuffer(UNIFORM, 256);
            chunkSectionUbo[1] = new VkBuffer(UNIFORM, 256);
            VkPrograms programs = Objects.requireNonNull(VkPrograms.get());
            if (!programs.usesGpuTranslucentTerrain()) {
                classicTranslucent = new VkTerrainClassicDrawManager(programs);
            }
        } catch (Throwable t) {
            deleteConstructed();
            throw t;
        }
    }

    // A window spanning N sections can straddle ceil((N - 1) / regionSize) + 1 regions.
    // Region IDs can be sparse during streaming, so the registry still grows on demand.
    private static int initialVisibilityRegions() {
        var client = Minecraft.getInstance();
        int diameter = client.options.getEffectiveRenderDistance() * 2;
        int columns = Math.ceilDiv(diameter, RenderRegion.REGION_WIDTH) + 1;
        int rows = Math.ceilDiv(diameter, RenderRegion.REGION_LENGTH) + 1;
        int layers = Math.ceilDiv(client.level.getSectionsCount() - 1, RenderRegion.REGION_HEIGHT) + 1;
        return Math.min(MAX_VISIBLE_REGIONS, columns * rows * layers);
    }

    private static int phaseSlot(int phase) {
        return phase == PHASE_2 ? 1 : 0;
    }

    /**
     * The main level's engine installs its mesh strategies at construction, replacing any installed pair. Render
     * thread.
     */
    public static void installMeshDrawStrategies(VkTerrainMeshDrawStrategy opaque,
                                                 VkTerrainTranslucentMeshDrawStrategy translucent) {
        meshDrawStrategy = opaque;
        translucentMeshDrawStrategy = translucent;
    }

    /**
     * Engine deletion: uninstalls the pair {@code opaque} belongs to unless a later engine replaced it. Render thread.
     */
    public static void releaseMeshDrawStrategies(VkTerrainMeshDrawStrategy opaque) {
        if (meshDrawStrategy != opaque) return;
        meshDrawStrategy = null;
        translucentMeshDrawStrategy = null;
    }

    public static boolean isSupported() {
        VkPrograms programs = VkPrograms.get();
        return VkContext.isVulkanHost() && programs != null
                && (programs.usesGpuTerrain() || programs.usesGpuTranslucentTerrain()) && !initFailed;
    }

    public static void logUnsupportedOnce() {
        if (unsupportedLogged) {
            return;
        }
        unsupportedLogged = true;
        String reason = !VkCaps.DRAW_INDIRECT_COUNT_NEGOTIATED ? "VK_KHR_draw_indirect_count not negotiated by the device"
                : !VkCaps.BUFFER_DEVICE_ADDRESS_NEGOTIATED ? "bufferDeviceAddress not negotiated by the device"
                : !VkPrograms.allLoaded() ? "vk programs did not load"
                : initFailed ? "terrain initialization failed" : "unsupported";
        FlwBackend.LOGGER.warn("Flywheel VK terrain disabled; Sodium terrain will render normally ({})", reason);
    }

    public static void disableAfterInitFailure(RuntimeException e) {
        initFailed = true;
        if (!unsupportedLogged) {
            unsupportedLogged = true;
            FlwBackend.LOGGER.warn(
                    "Flywheel VK terrain disabled after initialization failure; Sodium terrain will render normally",
                    e);
        }
    }

    /** Phase 2 replaces the previous depth in this same image. Valid for the current terrain draw only. */
    public static long pendingPyramidView() {
        return pendingPyramidView;
    }

    public static void runDeferredPhase2() {
        Runnable r = deferredPhase2;
        deferredPhase2 = null;
        pendingPyramidView = 0L;
        if (r != null) {
            r.run();
        }
    }

    static int maxRegionId(VisibleRegionBatch batch) {
        int max = -1;
        for (int i = 0; i < batch.count; i++) {
            max = Math.max(max, batch.regionIds[i]);
        }
        return max;
    }

    private static void packRegionInput(VisibleRegionBatch visible, CullBuffers b) {
        long ptr = b.regionInput.mappedAddress();
        for (int i = 0; i < visible.count; i++) {
            long dst = ptr + (long) i * REGION_INPUT_STRIDE;
            TerrainRegionInput.write(dst, visible.originChunkX[i], visible.originChunkY[i],
                    visible.originChunkZ[i], visible.regionIds[i], 0);
        }
    }

    void syncResidentMetadata() {
        if (metadataSyncedThisFrame) {
            return;
        }
        residentParity ^= 1;
        residentBuffers.setReadParity(residentParity);
        if (residentBuffers.hasDirty(residentParity)) {
            VkCommandBuffer cmd = VkContext.beginCommands();
            VkContext.pushLabel(cmd, "flywheel:vk/terrain/resident_upload");
            residentBuffers.recordUploads(cmd, residentParity);
            VkContext.popLabel(cmd);
            VkContext.submitCommands(cmd);
        }
        metadataSyncedThisFrame = true;
    }

    private void deleteConstructed() {
        if (registry != null) {
            registry.delete();
        }
        for (CullBuffers[] perPass : cull) {
            for (CullBuffers b : perPass) {
                if (b != null) {
                    b.delete();
                }
            }
        }
        for (VkBuffer ubo : chunkSectionUbo) {
            if (ubo != null) {
                ubo.delete();
            }
        }
        if (translucent != null) {
            translucent.delete();
        }
        if (hiz != null) {
            hiz.delete();
        }
        if (classicTranslucent != null) {
            classicTranslucent.delete();
        }
    }

    @Override
    public boolean drawOpaqueSolid(ChunkRenderMatrices matrices, RenderSectionManager manager,
                                   @Nullable Collection<RenderRegion> _) {
        VkPrograms programs = VkPrograms.get();
        if (programs == null) {
            return false;
        }
        if (!programs.usesGpuTerrain()) {
            if (BackendConfig.INSTANCE.terrainMode().compositesTranslucent()) {
                prepareResidentTranslucent(matrices, manager);
            }
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        RenderTarget target = mc.gameRenderer.mainRenderTarget();
        GpuTextureView colorView = target.getColorTextureView();
        GpuTextureView depthView = target.getDepthTextureView();
        if (colorView == null || depthView == null) {
            return false;
        }

        opaqueReceiverData = !TerrainOverlayDraw.isEmpty();
        geoAddrCache.clear();
        registry.flushPendingUploads();
        collect(manager);
        int maxRegionId = Math.max(maxRegionId(solidBatch), maxRegionId(cutoutBatch));
        if (maxRegionId >= 0) {
            registry.ensureSectionVisCapacity(maxRegionId + 1);
        }
        if (BackendConfig.INSTANCE.terrainMode().compositesTranslucent()) {
            if (classicTranslucent != null) {
                classicTranslucent.captureTranslucentArena(matrices, manager);
            } else {
                translucent.capture(matrices, manager);
            }
        } else {
            translucent.rampFadesOnly();
        }
        int parity = prepareView(matrices, mc);
        if (solidBatch.count == 0 && cutoutBatch.count == 0) {
            return true;
        }
        VkTerrainMeshDrawStrategy strategy = meshDrawStrategy;
        long maxCommands = (long) Math.max(solidBatch.count, cutoutBatch.count) * MAX_COMMANDS_PER_REGION;
        if (strategy == null && maxCommands > VkCaps.MAX_DRAW_INDIRECT_COUNT) {
            ShaderWarmup.configureDeferred(programs::rejectGpuTerrain);
            FlwBackend.LOGGER.warn("Vulkan opaque terrain uses Sodium: indirect draw count {} exceeds {}",
                    maxCommands, VkCaps.MAX_DRAW_INDIRECT_COUNT);
            return false;
        }

        hiz.pyramid.resize(mc.gameRenderer.mainRenderTarget().width, mc.gameRenderer.mainRenderTarget().height);
        syncResidentMetadata();
        Frame f = buildFrame(programs, matrices, mc, colorView, strategy == null);

        if (f != null) {
            drawTwoPhase(f, strategy, colorView, depthView, parity, mc);
        }
        return true;
    }

    private void drawTwoPhase(Frame f, @Nullable VkTerrainMeshDrawStrategy strategy,
                              GpuTextureView colorView, GpuTextureView depthView, int parity, Minecraft mc) {
        VkPrograms programs = f.programs();
        long pyramidSampler = f.pyramidSampler();
        boolean mdi = strategy == null;
        packRegions(solidBatch, parity, mdi);
        packRegions(cutoutBatch, parity, mdi);
        if (mdi) cullPhase(programs, parity, pyramidSampler, PHASE_1);
        drawPhase(f, strategy, colorView, depthView, parity, mc, PHASE_1);

        pendingPyramidView = hiz.pyramid.sampledView();
        deferredPhase2 = () -> {
            VkCommandBuffer regen = VkContext.beginCommands();
            VkContext.pushLabel(regen, "flywheel:vk/terrain/hiz_pyramid");
            hiz.pyramid.regenerate(regen, ((VulkanGpuTextureView) depthView).vkImageView(), pyramidSampler,
                    programs.downsampleFirstPipeline(), programs.downsampleSecondPipeline(), writer,
                    programs.hiZRoute() == VkPrograms.HiZRoute.SINGLE_MIP);
            VkContext.popLabel(regen);
            VkContext.submitCommands(regen);

            if (mdi) cullPhase(programs, parity, pyramidSampler, PHASE_2);
            drawPhase(f, strategy, colorView, depthView, parity, mc, PHASE_2);

            hiz.markFresh();
        };
    }

    private void drawPhase(Frame f, @Nullable VkTerrainMeshDrawStrategy strategy, GpuTextureView colorView,
                           GpuTextureView depthView, int parity, Minecraft mc, int phase) {
        if (strategy != null) {
            drawMeshStrategy(strategy, f, colorView, depthView, parity, mc, phase);
        } else {
            drawPass(f, colorView, depthView, parity, mc, phase);
        }
    }

    private void collect(RenderSectionManager manager) {
        solidBatch.reset();
        cutoutBatch.reset();
        ReversibleObjectArrayIterator<ChunkRenderList> it = manager.getRenderLists().iterator(false);
        while (it.hasNext()) {
            collectRegion(it.next().getRegion());
        }
    }

    private void collectRegion(RenderRegion region) {
        int regionId = region.getId();
        if (regionId < 0) {
            return;
        }
        int ox = region.getChunkX();
        int oy = region.getChunkY();
        int oz = region.getChunkZ();
        var resources = region.getResources();
        GpuBuffer geo = resources == null ? null : resources.getGeometryBuffer();
        int liveHandle = geo instanceof VulkanGpuBuffer vk && !geo.isClosed() ? (int) vk.vkBuffer() : -1;
        if (!registry.isLive(regionId) || registry.cachedGeometryHandle(regionId) != liveHandle) {
            primeRegion(region, regionId, ox, oy, oz);
            return;
        }
        if (geo == null || geo.isClosed()) {
            return;
        }
        if (solidBatch.count < MAX_VISIBLE_REGIONS && registry.hasPresent(PASS_SOLID, regionId)) {
            appendSlot(solidBatch, regionId, ox, oy, oz, geo);
        }
        if (cutoutBatch.count < MAX_VISIBLE_REGIONS && registry.hasPresent(PASS_CUTOUT, regionId)) {
            appendSlot(cutoutBatch, regionId, ox, oy, oz, geo);
        }
    }

    private void appendSlot(VisibleRegionBatch out, int regionId, int ox, int oy, int oz, GpuBuffer geo) {
        int idx = out.count;
        int pass = out.passIndex;
        int mic = registry.maxIndexCount(pass, regionId);
        out.regionIds[idx] = regionId;
        out.originChunkX[idx] = ox;
        out.originChunkY[idx] = oy;
        out.originChunkZ[idx] = oz;
        out.geometryBuffers[idx] = geo;
        out.maxSectionIndexCount[idx] = mic;
        if (mic > out.maxIndexCount) {
            out.maxIndexCount = mic;
        }
        out.count = idx + 1;
    }

    private void primeRegion(RenderRegion region, int regionId, int ox, int oy, int oz) {
        var resources = region.getResources();
        if (resources == null) {
            return;
        }
        GpuBuffer geo = resources.getGeometryBuffer();
        int handle = geo == null || geo.isClosed() || !(geo instanceof VulkanGpuBuffer vk) ? -1 : (int) vk.vkBuffer();
        SectionRenderDataStorage solid = region.getStorage(DefaultTerrainRenderPasses.SOLID);
        SectionRenderDataStorage cutout = region.getStorage(DefaultTerrainRenderPasses.CUTOUT);
        SectionRenderDataStorage translucentStorage = region.getStorage(DefaultTerrainRenderPasses.TRANSLUCENT);
        if (solid == null && cutout == null && translucentStorage == null) {
            return;
        }
        registry.noteRegionIdentity(regionId, ox, oy, oz, handle);
        for (int s = 0; s < REGION_SIZE; s++) {
            registry.onSectionMeshed(regionId, ox, oy, oz, s,
                    solid == null ? 0L : solid.getDataPointer(s),
                    cutout == null ? 0L : cutout.getDataPointer(s),
                    translucentStorage == null ? 0L : translucentStorage.getDataPointer(s), handle);
        }
    }

    // Both phases read the frame's packing; the mesh strategy's task stage culls from the region inputs alone.
    private void packRegions(VisibleRegionBatch visible, int parity, boolean mdi) {
        if (visible.count == 0) {
            return;
        }
        CullBuffers b = cull[visible.passIndex][parity];
        packRegionInput(visible, b);
        if (mdi) {
            packRegionGeo(visible, b, opaqueReceiverData);
        }
    }

    private void cullPhase(VkPrograms programs, int parity, long pyramidSampler, int phase) {
        VkCommandBuffer cmd = VkContext.beginCommands();
        dispatchCull(cmd, programs, solidBatch, parity, pyramidSampler, phase);
        dispatchCull(cmd, programs, cutoutBatch, parity, pyramidSampler, phase);
        VkContext.submitCommands(cmd);
    }

    private void dispatchCull(VkCommandBuffer cmd, VkPrograms programs, VisibleRegionBatch visible, int parity,
                              long pyramidSampler, int phase) {
        int pass = visible.passIndex;
        int n = visible.count;
        if (n == 0) {
            return;
        }
        int slot = phaseSlot(phase);
        CullBuffers b = cull[pass][parity];
        long rcPtr = b.regionCountUbo[slot].mappedAddress();
        MemoryUtil.memPutInt(rcPtr, n);
        MemoryUtil.memPutInt(rcPtr + 4L, phase);
        b.command.ensureCapacity((long) n * CMD_BYTES_PER_REGION);
        b.drawData.ensureCapacity((long) n * MAX_COMMANDS_PER_REGION * 2L * DRAW_DATA_STRIDE);
        MemoryUtil.memPutLong(b.count.mappedAddress(), 0L);

        long pyramidView = hiz.pyramid.sampledView();

        VkContext.pushLabel(cmd, pass == PASS_SOLID ? "flywheel:vk/terrain/cull/solid" : "flywheel:vk/terrain/cull/cutout");
        VkComputePipeline cull = programs.terrain().cullPipeline(opaqueReceiverData);
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, cull.handle());
        writer.storage(0, b.regionInput)
              .storage(1, registry.sectionDataVkBuffer(pass), 0L, registry.sectionDataByteCapacity(pass))
              .storage(2, b.regionVis)
              .storage(3, registry.sectionVisVkBuffer(pass), 0L, registry.sectionVisByteSize())
              .storage(4, b.command)
              .storage(5, b.count)
              .storage(6, b.regionGeo)
              .storage(7, b.drawData)
              .storage(11, registry.presentMaskVkBuffer(pass), 0L, registry.presentMaskByteCapacity(pass));
        bindHizAndCount(b, parity, slot);
        writer.sampler(10, pyramidView, pyramidSampler);
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, cull.layout());
        VK10.vkCmdDispatch(cmd, n, 1, 1);
        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT | VK10.VK_ACCESS_SHADER_READ_BIT);
        VkContext.popLabel(cmd);
    }

    private void bindHizAndCount(CullBuffers b, int parity, int slot) {
        writer.uniform(8, hiz.ubo(parity))
              .uniform(9, b.regionCountUbo[slot]);
    }

    private void packRegionGeo(VisibleRegionBatch visible, CullBuffers b, boolean receiverData) {
        var stride = receiverData ? REGION_RECEIVER_STRIDE : REGION_GEO_STRIDE;
        if (b.receiverData != receiverData) {
            var previous = b.regionGeo;
            b.regionGeo = new VkBuffer(STORAGE, MAX_VISIBLE_REGIONS * stride);
            previous.delete();
            b.receiverData = receiverData;
        }
        long ptr = b.regionGeo.mappedAddress();
        for (int i = 0; i < visible.count; i++) {
            GpuBuffer geo = visible.geometryBuffers[i];
            long addr = geo == null || geo.isClosed() ? 0L : geoDeviceAddress(((VulkanGpuBuffer) geo).vkBuffer());
            MemoryUtil.memPutLong(ptr + i * stride, addr);
            if (receiverData) {
                var receivers = (VulkanGpuBuffer) TerrainReceiverBuffers.find(geo);
                MemoryUtil.memPutLong(ptr + i * stride + 8, geoDeviceAddress(receivers.vkBuffer()));
            }
        }
    }

    @Nullable
    private Frame buildFrame(VkPrograms programs, ChunkRenderMatrices matrices, Minecraft mc,
                             GpuTextureView colorView, boolean indexed) {
        int maxIndex = Math.max(solidBatch.maxIndexCount, cutoutBatch.maxIndexCount);
        if (maxIndex <= 0) {
            return null;
        }
        long indexVk = 0L;
        if (indexed) {
            sharedIndexBuffer.ensureCapacity(maxIndex);
            GpuBuffer sharedIndexGpu = sharedIndexBuffer.getBufferObject();
            if (sharedIndexGpu == null) {
                return null;
            }
            indexVk = ((VulkanGpuBuffer) sharedIndexGpu).vkBuffer();
        }

        MemoryUtil.memSet(chunkSectionUbo[frameParity].mappedAddress(), 0, chunkSectionUbo[frameParity].sizeBytes());
        matrices.modelView().getToAddress(chunkSectionUbo[frameParity].mappedAddress());

        GpuBufferSlice projection = RenderSystem.getProjectionMatrixBuffer();
        GpuBufferSlice fog = RenderSystem.getShaderFog();
        GpuBuffer globals = RenderSystem.getGlobalSettingsUniform();
        if (projection == null || fog == null || globals == null) {
            return null;
        }
        long atlasView = ((VulkanGpuTextureView) mc.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS)
                                                   .getTextureView()).vkImageView();
        long lightmapView = ((VulkanGpuTextureView) mc.gameRenderer.lightmap()).vkImageView();
        long atlasSampler = ((VulkanGpuSampler) TerrainAtlasFilter.sampler()).vkSampler();
        long loSampler = ((VulkanGpuSampler) RenderSystem.getSamplerCache()
                                                         .getClampToEdge(FilterMode.LINEAR)).vkSampler();
        GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        return new Frame(programs, indexVk, projection, fog, globals, atlasView, lightmapView, atlasSampler, loSampler,
                VkContext.sampler(nearest), VkContext.colorFormat(colorView));
    }

    private void drawPass(Frame f, GpuTextureView colorView, GpuTextureView depthView, int parity, Minecraft mc,
                          int phase) {
        int width = mc.gameRenderer.mainRenderTarget().width;
        int height = mc.gameRenderer.mainRenderTarget().height;
        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        boolean temporal = phase == PHASE_2;
        FlwPassBarrier.expectFramebufferProducer();
        var descriptor = terrainPass.descriptor(colorView, depthView, width, height);
        try (RenderPass pass = encoder.createRenderPass(descriptor)) {
            VkCommandBuffer cmd = VkContext.renderPass(pass).commandBuffer;
            VkCmd.setViewportScissor(cmd, width, height);
            VkContext.pushLabel(cmd, "flywheel:vk/terrain/mdi");
            #if MC >= 26.4
            var target = VkContext.subpass(pass);
            #else
            int target = f.colorFormat();
            #endif
            drawCommandStream(cmd, f, solidBatch, temporal, parity, target);
            drawCommandStream(cmd, f, cutoutBatch, temporal, parity, target);
            VkContext.popLabel(cmd);
        } finally {
            FlwPassBarrier.clear();
        }
    }

    private void drawMeshStrategy(VkTerrainMeshDrawStrategy strategy, Frame f, GpuTextureView colorView,
                                  GpuTextureView depthView, int parity, Minecraft mc, int phase) {
        boundParity = parity;
        boundPhase = phase;
        if (phase == PHASE_1) {
            if (solidBatch.count > 0) {
                boundBatch = solidBatch;
                strategy.prepare(this, PASS_SOLID);
            }
            if (cutoutBatch.count > 0) {
                boundBatch = cutoutBatch;
                strategy.prepare(this, PASS_CUTOUT);
            }
        }
        // Pyramid writes and the previous phase's sectionVis accesses before this phase's task-stage cull.
        VkCommandBuffer barrier = VkContext.beginCommands();
        VkCmd.memoryBarrier(barrier,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | EXTMeshShader.VK_PIPELINE_STAGE_TASK_SHADER_BIT_EXT,
                EXTMeshShader.VK_PIPELINE_STAGE_TASK_SHADER_BIT_EXT, VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
        VkContext.submitCommands(barrier);
        int width = mc.gameRenderer.mainRenderTarget().width;
        int height = mc.gameRenderer.mainRenderTarget().height;
        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        FlwPassBarrier.expectFramebufferProducer();
        var descriptor = meshPass.descriptor(colorView, depthView, width, height);
        try (RenderPass pass = encoder.createRenderPass(descriptor)) {
            VkCommandBuffer cmd = VkContext.renderPass(pass).commandBuffer;
            VkCmd.setViewportScissor(cmd, width, height);
            VkContext.pushLabel(cmd, "flywheel:vk/terrain/mesh");
            #if MC >= 26.4
            var target = VkContext.subpass(pass);
            #endif
            if (solidBatch.count > 0) {
                boundBatch = solidBatch;
                strategy.drawOpaque(this, f, PASS_SOLID, #if MC >= 26.4 target, #endif cmd);
            }
            if (cutoutBatch.count > 0) {
                boundBatch = cutoutBatch;
                strategy.drawOpaque(this, f, PASS_CUTOUT, #if MC >= 26.4 target, #endif cmd);
            }
            boundBatch = null;
            VkContext.popLabel(cmd);
        } finally {
            FlwPassBarrier.clear();
        }
    }

    public long regionInputVk(int pass) {
        return cull[pass][boundParity].regionInput.vkBuffer();
    }

    public long regionInputBytes(int pass) {
        return cull[pass][boundParity].regionInput.sizeBytes();
    }

    public long hizUboVk() {
        return hiz.ubo(boundParity).vkBuffer();
    }

    public long hizUboBytes() {
        return hiz.ubo(boundParity).sizeBytes();
    }

    public long chunkSectionUboVk() {
        return chunkSectionUbo[frameParity].vkBuffer();
    }

    public long chunkSectionUboSize() {
        return chunkSectionUbo[frameParity].sizeBytes();
    }

    public long terrainPyramidView() {
        return hiz.pyramid.sampledView();
    }

    public Matrix4f boundModelView() {
        return translucent.lastModelView;
    }

    public TranslucentBatch translucentBatch() {
        return translucent.batch;
    }

    public VisibleRegionBatch translucentRegionBatch() {
        return translucent.regionBatch;
    }

    public void fillTranslucentLiveMask(long ptr) {
        translucent.fillLiveMask(ptr);
    }

    #if MC >= 26.4
    // 26.4: Mojang's passes are VkRenderPasses; the pipeline binds as the pass's subpass variant, which
    // VkTerrainPrograms.warm prepares.
    private void drawCommandStream(VkCommandBuffer cmd, Frame f, VisibleRegionBatch visible, boolean temporal,
                                   int commandParity, VkGraphicsPipeline.Subpass subpass) {
        int colorFormat = f.colorFormat();
    #else
    private void drawCommandStream(VkCommandBuffer cmd, Frame f, VisibleRegionBatch visible, boolean temporal,
                                   int commandParity, int colorFormat) {
    #endif
        int pass = visible.passIndex;
        int n = visible.count;
        if (n == 0) {
            return;
        }
        CullBuffers b = cull[pass][commandParity];
        var overlays = TerrainOverlayDraw.sources();
        VkGraphicsPipeline pipeline = overlays.isEmpty() ? f.programs().terrain()
                                                            .drawPipeline(pass == PASS_CUTOUT, colorFormat)
                : f.programs().terrain().overlayPipeline(pass == PASS_CUTOUT, colorFormat, overlays);
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                #if MC >= 26.4 pipeline.variant(subpass, null) #else pipeline.handle() #endif);
        VK10.vkCmdBindIndexBuffer(cmd, f.indexVk(), 0L, VK10.VK_INDEX_TYPE_UINT32);

        writer.storage(1, registry.translucentVisVkBuffer(), 0L, registry.translucentVisByteSize())
              .storage(2, b.drawData)
              .sampler(10, f.atlasView(), f.atlasSampler())
              .sampler(12, f.lightmapView(), f.loSampler())
              .uniform(16, f.projection())
              .uniform(18, f.fog())
              .uniform(20, f.globals())
              .uniform(21, chunkSectionUbo[frameParity]);
        TerrainOverlayDraw.bind(writer);
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout());

        int maxCmds = n * MAX_COMMANDS_PER_REGION;
        long cmdOffset = temporal ? (long) maxCmds * COMMAND_STRIDE : 0L;
        long countOffset = temporal ? 4L : 0L;
        VK12.vkCmdDrawIndexedIndirectCount(cmd, b.command.vkBuffer(), cmdOffset,
                b.count.vkBuffer(), countOffset, maxCmds, COMMAND_STRIDE);
    }

    long geoDeviceAddress(long vkBuffer) {
        long addr = geoAddrCache.get(vkBuffer);
        if (addr == 0L) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkBufferDeviceAddressInfo info = VkBufferDeviceAddressInfo.calloc(stack).sType$Default()
                                                                          .buffer(vkBuffer);
                addr = VK12.vkGetBufferDeviceAddress(VkContext.vkDevice(), info);
            }
            geoAddrCache.put(vkBuffer, addr);
        }
        return addr;
    }

    void useClassicTranslucent(ChunkRenderMatrices matrices, RenderSectionManager manager, int count) {
        VkPrograms programs = Objects.requireNonNull(VkPrograms.get());
        ShaderWarmup.configureDeferred(programs::rejectGpuTranslucentTerrain);
        if (classicTranslucent == null) {
            classicTranslucent = new VkTerrainClassicDrawManager(programs);
        }
        classicTranslucent.captureTranslucentArena(matrices, manager);
        FlwBackend.LOGGER.warn("Vulkan translucent terrain uses classic replay: indirect draw count {} exceeds {}",
                count, VkCaps.MAX_DRAW_INDIRECT_COUNT);
    }

    private int prepareView(ChunkRenderMatrices matrices, Minecraft mc) {
        frameParity ^= 1;
        hiz.writeFrame(matrices, mc, frameParity);
        return frameParity;
    }

    @Override
    public void prepareResidentTranslucent(ChunkRenderMatrices matrices, RenderSectionManager manager) {
        if (classicTranslucent != null) {
            classicTranslucent.captureTranslucentArena(matrices, manager);
            return;
        }
        geoAddrCache.clear();
        registry.flushPendingUploads();
        translucent.capture(matrices, manager);
        prepareView(matrices, Minecraft.getInstance());
    }

    @Override
    public void captureTranslucentArena(ChunkRenderMatrices matrices, RenderSectionManager manager) {
        if (classicTranslucent != null) {
            classicTranslucent.captureTranslucentArena(matrices, manager);
            return;
        }
        geoAddrCache.clear();
        translucent.capture(matrices, manager);
        prepareView(matrices, Minecraft.getInstance());
    }

    @Override
    @Nullable
    public SodiumTerrainOitReplay translucentOitReplay() {
        if (classicTranslucent != null) {
            return classicTranslucent.translucentOitReplay();
        }
        return translucent.owns() ? translucent : null;
    }

    @Override
    public void publishRegistry() {
        registry.publish();
    }

    @Override
    public void unpublishRegistry() {
        registry.unpublish();
    }

    @Override
    public void endFrame() {
        translucent.lastModelViewValid = false;
        metadataSyncedThisFrame = false;
        if (classicTranslucent != null) {
            classicTranslucent.endFrame();
        }
    }

    @Override
    public void delete() {
        deferredPhase2 = null;
        pendingPyramidView = 0L;
        sharedIndexBuffer.delete();
        deleteConstructed();
    }

    static final class CullBuffers {
        final VkBuffer regionInput;
        final VkBuffer regionVis;
        final VkBuffer command;
        final VkBuffer count;
        final VkBuffer drawData;
        final VkBuffer[] regionCountUbo;
        VkBuffer regionGeo;
        boolean receiverData;

        CullBuffers() {
            VkBuffer[] built = new VkBuffer[8];
            try {
                regionInput = built[0] = new VkBuffer(STORAGE, MAX_VISIBLE_REGIONS * REGION_INPUT_STRIDE);
                regionVis = built[1] = new VkBuffer(STORAGE, MAX_VISIBLE_REGIONS * Integer.BYTES);
                command = built[2] = new VkBuffer(STORAGE | INDIRECT, CMD_BYTES_PER_REGION);
                count = built[3] = new VkBuffer(STORAGE | INDIRECT, 8);
                regionGeo = built[4] = new VkBuffer(STORAGE, MAX_VISIBLE_REGIONS * REGION_GEO_STRIDE);
                drawData = built[5] = new VkBuffer(STORAGE, MAX_COMMANDS_PER_REGION * 2L * DRAW_DATA_STRIDE);
                regionCountUbo = new VkBuffer[]{built[6] = new VkBuffer(UNIFORM, 16), built[7] = new VkBuffer(UNIFORM,
                        16)};
            } catch (Throwable t) {
                for (VkBuffer b : built) {
                    if (b != null) {
                        b.delete();
                    }
                }
                throw t;
            }
        }

        void delete() {
            regionInput.delete();
            regionVis.delete();
            command.delete();
            count.delete();
            regionGeo.delete();
            drawData.delete();
            regionCountUbo[0].delete();
            regionCountUbo[1].delete();
        }
    }

    /** Opaque terrain bindings captured once for both phases on the render thread. Only indexed draws use indexVk. */
    public record Frame(VkPrograms programs, long indexVk, GpuBufferSlice projection, GpuBufferSlice fog,
                        GpuBuffer globals, long atlasView, long lightmapView, long atlasSampler, long loSampler,
                        long pyramidSampler, int colorFormat) {
    }
}
