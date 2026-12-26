package dev.engine_room.flywheel.iris.engine;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.FlwBackend;
#if MC < 26.4
import dev.engine_room.flywheel.backend.compile.OitMode;
#endif
import dev.engine_room.flywheel.backend.compile.TerrainOverlayPipelines;
import dev.engine_room.flywheel.backend.engine.SodiumTerrainOitReplay;
#if MC < 26.4
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;
#endif
import dev.engine_room.flywheel.backend.engine.terrain.GuestTerrainGate;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainDispatcher;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainOverlayDraw;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainReceiverBuffers;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainRegionInput;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainSectionRegistry;
import dev.engine_room.flywheel.backend.mixin.ChunkRenderListAccessor;
import dev.engine_room.flywheel.iris.compile.GuestOit;
import dev.engine_room.flywheel.iris.compile.GuestPipelines;
import dev.engine_room.flywheel.iris.compile.OitPass;
import dev.engine_room.flywheel.iris.IndirectCommands;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.caffeinemc.mods.sodium.api.texture.SpriteUtil;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.SharedQuadIndexBuffer;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.WorldPassCommands;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.minecraft.client.Minecraft;
#if MC >= 26.4
import net.minecraft.client.renderer.oit.OitStage;
#endif
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;
import org.joml.Vector3i;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Native-list terrain with resident metadata and GPU-built Iris commands.
 */
public final class GuestTerrainDispatcher implements TerrainDispatcher, SodiumTerrainOitReplay {
    private static final int COMMANDS_PER_REGION = 256 * 7;
    private static final long COMMAND_BYTES = COMMANDS_PER_REGION * 20L;
    private static final Identifier CULL = ResourceUtil.rl("iris/guest_terrain_cull.comp");
    private static final Set<String> STORAGE = Set.of("_FlwTerrainRegions", "_FlwTerrainSections",
            "_FlwTerrainVisibility", "_FlwTerrainCommands", "_FlwTerrainCounts");
    private final GuestTerrainBuffers resident = new GuestTerrainBuffers();
    private final TerrainSectionRegistry registry = new TerrainSectionRegistry(resident);
    private final SharedQuadIndexBuffer indices = new SharedQuadIndexBuffer(SharedQuadIndexBuffer.IndexFormat.INTEGER);
    private static boolean initFailed;
    private final List<RenderRegion> regions = new ArrayList<>();
    private final List<long[]> nativeMasks = new ArrayList<>();
    private final ByteBuffer parameters = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder());
    private final Map<String, List<GpuBufferSlice>> cullBuffers = new HashMap<>();
    private final Map<String, List<GpuBufferSlice>> drawBuffers = new HashMap<>();
    private final boolean capturesTerrain;
    private boolean translucentCommandsReady;
    private boolean captured;
    private boolean hasTranslucent;
    private GpuBuffer regionBuffer;
    private GpuBuffer visibility;
    private GpuBuffer times;
    private GpuBuffer commands;
    private GpuBuffer counts;
    private ByteBuffer countData = ByteBuffer.allocateDirect(256);
    private ByteBuffer regionData = ByteBuffer.allocateDirect(256).order(ByteOrder.nativeOrder());
    private ByteBuffer masks = ByteBuffer.allocateDirect(256).order(ByteOrder.nativeOrder());
    private ByteBuffer clocks = ByteBuffer.allocateDirect(256).order(ByteOrder.nativeOrder());

    public GuestTerrainDispatcher() {
        var parent = (IrisRenderingPipeline) Iris.getPipelineManager().getPipelineNullable();
        try {
            capturesTerrain = GuestPipelines.deferredCapture(parent)
                    || GuestOit.get(parent, false) != null;
            // Warmed, or built here: the terrain owner leaves terrain to Sodium when initialization fails.
            GuestPipelines.compute(CULL, STORAGE);
        } catch (RuntimeException failure) {
            registry.delete();
            indices.delete();
            throw failure;
        }
    }

    /**
     * Guest terrain draws no more this session: Sodium's terrain stands in. Render thread.
     */
    public static void disableAfterInitFailure(RuntimeException failure) {
        if (initFailed) return;
        initFailed = true;
        FlwBackend.LOGGER.warn("Iris guest terrain disabled after a program initialization failure; "
                + "Sodium terrain will render normally", failure);
    }

    public static boolean initFailed() {
        return initFailed;
    }

    /**
     * Warm-up: the cull kernel and the programs this dispatcher's draws take under the terrain mode, in every overlay
     * variant; shadow draws take none.
     */
    static void warm(IrisRenderingPipeline pipeline, boolean gpuDriven, boolean shadows) {
        var mode = BackendConfig.INSTANCE.terrainMode();
        boolean opaque = mode.ownsOpaque() && gpuDriven;
        boolean captured = mode.compositesTranslucent() && GuestPipelines.deferredCapture(pipeline);
        var wavelet = mode.compositesTranslucent() ? GuestOit.get(pipeline, false) : null;
        if (!opaque && !captured && wavelet == null) return;
        GuestPipelines.compute(CULL, STORAGE);
        for (var overlays : TerrainOverlayPipelines.warmVariants()) {
            if (opaque) {
                GuestPipelines.warmTerrain(false, false, false, null, overlays);
                GuestPipelines.warmTerrain(true, false, false, null, overlays);
            }
            if (captured) GuestPipelines.warmTerrain(true, true, false, null, overlays);
            if (wavelet != null) for (var pass : OitPass.VALUES) {
                if (pass != OitPass.COEFFICIENTS || wavelet.hasCoefficients())
                    GuestPipelines.warmTerrain(true, true, false, pass, overlays);
            }
        }
        if (opaque && shadows) {
            GuestPipelines.warmTerrain(false, false, true, null, List.of());
            GuestPipelines.warmTerrain(true, false, true, null, List.of());
        }
    }

    private static ByteBuffer capacity(ByteBuffer old, int bytes) {
        if (old.capacity() < bytes) old = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
        return old.clear();
    }

    private static GpuBuffer grow(GpuBuffer old, long bytes, String name) {
        if (old != null && old.size() >= bytes) return old;
        var next = Iris.getRenderBackend().createStorageBuffer(name, bytes, null);
        if (old != null) Iris.getRenderBackend().retire(old::close);
        return next;
    }

    @Override
    public boolean drawOpaqueSolid(ChunkRenderMatrices _, RenderSectionManager manager,
                                   Collection<RenderRegion> _) {
        return draw(manager, false);
    }

    @Override
    public boolean drawShadowTerrain(ChunkRenderMatrices _, RenderSectionManager manager) {
        // A dispatcher outliving a terrain warm-up failure; the main view checks support itself.
        return !initFailed && draw(manager, true);
    }

    private boolean draw(RenderSectionManager manager, boolean shadow) {
        capture(manager);
        if (!regions.isEmpty()) {
            submit(0, shadow);
            submit(1, shadow);
        }
        return true;
    }

    private void capture(RenderSectionManager manager) {
        GuestTerrainGate.packActive = GuestTerrainGate.enabled() && Iris.isPackInUseQuick();
        captured = true;
        hasTranslucent = false;
        translucentCommandsReady = false;
        regions.clear();
        var lists = manager.getRenderLists().iterator(false);
        int maxIndices = 0;
        while (lists.hasNext()) {
            var list = lists.next();
            var region = list.getRegion();
            var resources = region.getResources();
            if (resources == null || resources.getGeometryBuffer() == null || resources.getGeometryBuffer().isClosed())
                continue;
            if (!registry.isLive(region.getId())) registry.markRegion(region);
            regions.add(region);
            nativeMasks.add(((ChunkRenderListAccessor) list).flywheel$sectionsWithGeometryMap());
            var sections = list.sectionsWithSpritesIterator();
            if (sections != null) while (sections.hasNext()) {
                var sprites = region.getAnimatedSprites(sections.nextByteAsInt());
                if (sprites == null) continue;
                for (var sprite : sprites) SpriteUtil.INSTANCE.markSpriteActive(sprite);
            }
        }
        registry.flushPendingUploads();
        if (regions.isEmpty()) return;
        int count = regions.size();
        regionData = capacity(regionData, count * 16);
        masks = capacity(masks, count * 32);
        clocks = capacity(clocks, count * 4);
        long now = System.currentTimeMillis();
        int run = 0;
        for (int slot = 0; slot < count; slot++) {
            var region = regions.get(slot);
            hasTranslucent |= registry.hasTranslucentPresent(region.getId());
            if (slot > 0 && region.getResources().getGeometryBuffer() != regions.get(slot - 1).getResources()
                                                                                .getGeometryBuffer()) run = slot;
            TerrainRegionInput.write(MemoryUtil.memAddress(regionData) + slot * 16L,
                    region.getChunkX(), region.getChunkY(), region.getChunkZ(), region.getId(), run);
            for (long word : nativeMasks.get(slot)) masks.putLong(word);
            clocks.putInt(Math.toIntExact(now - region.getCreationTime()));
            maxIndices = Math.max(maxIndices, Math.max(registry.translucentMaxIndexCount(region.getId()),
                    Math.max(registry.maxIndexCount(0, region.getId()), registry.maxIndexCount(1, region.getId()))));
        }
        nativeMasks.clear();
        indices.ensureCapacity(maxIndices);
        regionBuffer = grow(regionBuffer, count * 16L, "flywheel guest terrain regions");
        visibility = grow(visibility, count * 32L, "flywheel guest terrain native visibility");
        times = grow(times, count * 4L, "flywheel guest terrain clocks");
        commands = grow(commands, count * COMMAND_BYTES, "flywheel guest terrain commands");
        counts = grow(counts, count * 4L, "flywheel guest terrain draw counts");
        countData = capacity(countData, count * 4);
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        encoder.writeToBuffer(regionBuffer.slice(0, count * 16L), regionData.limit(count * 16));
        encoder.writeToBuffer(visibility.slice(0, count * 32L), masks.flip());
        encoder.writeToBuffer(times.slice(0, count * 4L), clocks.flip());
    }

    private void submit(int terrainPass, boolean shadow) {
        var program = GuestPipelines.terrain(terrainPass != 0, terrainPass == 2, shadow);
        prepareCommands(terrainPass, shadow);
        record(program);
    }

    private void prepareCommands(int terrainPass, boolean shadow) {
        int count = regions.size();
        boolean translucent = terrainPass == 2;
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        parameters.clear();
        parameters.putInt(GuestTerrainGate.cameraIntX).putInt(GuestTerrainGate.cameraIntY)
                  .putInt(GuestTerrainGate.cameraIntZ).putInt(shadow ? 1 : translucent ? 2 : 0).flip();
        var params = encoder.transientMemory().uploadGpu(parameters,
                RenderSystem.getDevice().getDeviceInfo().limits().minUniformOffsetAlignment(), GpuBuffer.USAGE_UNIFORM);
        encoder.writeToBuffer(counts.slice(0, count * 4L), countData.position(0).limit(count * 4));
        var sections = translucent ? registry.translucentSectionDataSlice() : registry.sectionDataSlice(terrainPass);
        cullBuffers.put("_FlwTerrainRegions", List.of(regionBuffer.slice()));
        cullBuffers.put("_FlwTerrainSections", List.of(sections));
        cullBuffers.put("_FlwTerrainVisibility", List.of(visibility.slice()));
        cullBuffers.put("_FlwTerrainCommands", List.of(commands.slice()));
        cullBuffers.put("_FlwTerrainCounts", List.of(counts.slice()));
        cullBuffers.put("_FlwTerrainCull", List.of(params));
        GuestPipelines.compute(CULL, STORAGE).dispatch(cullBuffers, new Vector3i(count, 1, 1));
        GuestPipelines.computeToDraws();
    }

    private void record(GuestPipelines.Program program) {
        int count = regions.size();
        try (var pass = program.open()) {
            var buffers = drawBuffers;
            buffers.clear();
            buffers.put("u_Globals", List.of(GuestTerrainGate.globals()));
            buffers.put("iris_Globals", List.of(RenderSystem.getGlobalSettingsUniform().slice()));
            buffers.put("_flw_RegionInputBuf", List.of(regionBuffer.slice()));
            buffers.put("_flw_RegionTimeBuf", List.of(times.slice()));
            long timeInfo = ((WorldPassCommands) pass).getTexelBufferView(GuestTerrainGate.sectionTimeInfo().slice(),
                    GpuFormat.R32_SINT);
            boolean overlays = !TerrainOverlayDraw.isEmpty();
            if (overlays) {
                buffers.put("TerrainOverlayFrame", List.of(TerrainOverlayDraw.frameUniforms()));
                for (int index = 0; index < TerrainOverlayDraw.overlays().size(); index++)
                    buffers.put("TerrainOverlayData" + index, List.of(TerrainOverlayDraw.overlays().get(index)
                                                                                        .uniforms()));
            }
            var texture = Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS)
                                   .getTextureView();
            var sampler = RenderSystem.getSamplerCache().getRepeat(FilterMode.NEAREST, true);
            if (!overlays) program.bind(pass, buffers, Map.of("u_SectionTimeInfo", timeInfo), texture, sampler);
            pass.setIndexBuffer(indices.getBufferObject(), IndexType.INT);
            for (int first = 0; first < count; ) {
                GpuBuffer geometry = regions.get(first).getResources().getGeometryBuffer();
                int end = first + 1;
                while (end < count && regions.get(end).getResources().getGeometryBuffer() == geometry) end++;
                if (overlays) {
                    program.bind(pass, buffers, Map.of("u_SectionTimeInfo", timeInfo, "TerrainReceiverIds",
                            ((WorldPassCommands) pass).getTexelBufferView(TerrainReceiverBuffers.get(geometry),
                                    GpuFormat.R32_UINT)), texture, sampler);
                }
                pass.setVertexBuffer(0, geometry.slice());
                ((IndirectCommands) pass).flywheel$drawIndexedIndirectCount(
                        commands.slice(first * COMMAND_BYTES, (end - first) * COMMAND_BYTES),
                        counts.slice(first * 4L, 4),
                        (end - first) * COMMANDS_PER_REGION);
                first = end;
            }
        }
    }

    @Override
    public void prepareResidentTranslucent(ChunkRenderMatrices _, RenderSectionManager manager) {
        capture(manager);
    }

    @Override
    public void captureTranslucentArena(ChunkRenderMatrices _, RenderSectionManager manager) {
        // Guests use resident metadata even with instanced visuals; keep mesh rebuilds observable.
        publishRegistry();
        capture(manager);
    }

    @Override
    public SodiumTerrainOitReplay translucentOitReplay() {
        return captured && hasTranslucent && capturesTerrain && BackendConfig.INSTANCE.terrainMode()
                                                                                      .compositesTranslucent()
                ? this : null;
    }

    boolean drawCaptured() {
        if (!captured || !capturesTerrain) return false;
        if (!regions.isEmpty()) {
            if (!translucentCommandsReady) {
                prepareCommands(2, false);
                translucentCommandsReady = true;
            }
            record(GuestPipelines.terrain(true, true, false));
        }
        return true;
    }

    void drawWavelet(OitPass pass) {
        if (regions.isEmpty()) return;
        if (!translucentCommandsReady) {
            prepareCommands(2, false);
            translucentCommandsReady = true;
        }
        record(GuestPipelines.terrain(true, true, false, pass));
    }

    @Override
    public void prepareCull(GpuTextureView _, int _, int _,
                            boolean _) {
        if (!regions.isEmpty()) prepareCommands(2, false);
        translucentCommandsReady = true;
    }

    #if MC >= 26.4
    @Override
    public void replayStage(RenderPass _, OitStage _, GpuTextureView _, GpuSampler _) {
        throw new UnsupportedOperationException("Iris guest terrain requires an Iris-owned producer pass");
    }
    #else
    @Override
    public void replay(RenderPass _,
                       OitMode _,
                       OitFramebuffer _,
                       GpuTextureView _,
                       GpuTextureView _,
                       GpuSampler _,
                       GpuSampler _,
                       GpuSampler _) {
        throw new UnsupportedOperationException("Iris guest terrain requires an Iris-owned producer pass");
    }
    #endif

    @Override
    public void replayGuest(RenderPipeline _, int pass,
                            GpuTextureView _,
                            GpuSampler _) {
        if (pass == 3) drawCaptured();
        else drawWavelet(OitPass.VALUES[pass]);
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
        captured = false;
        translucentCommandsReady = false;
    }

    @Override
    public void delete() {
        GuestTerrainGate.packActive = false;
        registry.delete();
        indices.delete();
        GuestTerrainBuffers.retire(regionBuffer);
        GuestTerrainBuffers.retire(visibility);
        GuestTerrainBuffers.retire(times);
        GuestTerrainBuffers.retire(commands);
        GuestTerrainBuffers.retire(counts);
    }
}
