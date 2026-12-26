// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2023-2026 Cortex and Nvidium contributors
// Copyright (C) 2026 movblock (modifications: the VK_EXT_mesh_shader port + CrankShaft OIT integration)
// Derivative work of Nvidium GlTranslucentTerrainRasterizer (the OIT-producer mesh-task draw scheme).

package me.mlbv.meshlet.mesh.vk;

import com.mojang.blaze3d.systems.RenderSystem;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.compile.TerrainOverlayPipelines;
#if MC < 26.4
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;
#endif
import dev.engine_room.flywheel.backend.engine.indirect.VkMlabBuffers;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainOverlayDraw;
#if MC >= 26.3
import dev.engine_room.flywheel.backend.engine.indirect.VkNativeOitPass;
#endif
import dev.engine_room.flywheel.backend.engine.terrain.TerrainAtlasFilter;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainDrawDispatcher.VisibleRegionBatch;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainRegionInput;
import dev.engine_room.flywheel.backend.engine.terrain.VkTerrainDrawManager;
import dev.engine_room.flywheel.backend.engine.terrain.VkTerrainTranslucentMeshDrawStrategy;
import dev.engine_room.flywheel.backend.vk.VkCmd;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.buffer.VkBuffer;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkComputePipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkMeshPipeline;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTMeshShader;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.List;

/**
 * The translucent vk_mesh_shader draw strategy: the VK twin of {@code GlTranslucentTerrainRasterizer}. A peer
 * producer into the engine's OIT chain: {@code prepareCull} emits the mesh-task command stream (outside any pass);
 * {@code draw} runs once per OitMode producer pass, reusing flw_chunk_oit's fragment.
 */
final class VkTranslucentTerrainRasterizer implements VkTerrainTranslucentMeshDrawStrategy {
    private static final int REGION_INPUT_STRIDE = TerrainRegionInput.STRIDE;
    private static final int COMPACT_BYTES = (VkMeshUtil.REGION_SIZE + 1) * Integer.BYTES;
    private static final int STORAGE = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
    private static final int INDIRECT = VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT;
    private static final int UNIFORM = VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT;
    private static final int TRANSFER_DST = VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT;
    private static final int CACHED_VERT_BYTES = 24;
    private static final int DRAW_COMMAND_BYTES = 16;
    private static final int GATHER_GROUPS_PER_REGION = 32;
    // Per-frame SLOT-keyed live-section mask (8 uints/slot) filled by the manager from Sodium's CURRENT translucent
    // storage; the emit AND-gates on it (binding 14) so a stale resident-union mirror slot never emits garbage into
    // the shared OIT -- under ABUFFER that garbage stalls the resolve past vanilla's 5s submit timeout.
    private static final int LIVE_MASK_SLOT_BYTES = VkMeshUtil.REGION_SIZE / Integer.SIZE * Integer.BYTES;
    private final VkMeshPipelines pipelines;
    private final VkDescriptorWriter writer = new VkDescriptorWriter();
    private final VkBuffer[] regionInput = new VkBuffer[2];
    private final VkBuffer[] compactSections = new VkBuffer[2];
    private final VkBuffer[] geoAddrTable = new VkBuffer[2];
    private final VkBuffer[] receiverAddrTable = new VkBuffer[2];
    private final VkBuffer[] liveMask = new VkBuffer[2];
    private final VkBuffer[] modelViewUbo = new VkBuffer[2];
    private final VkBuffer[] cache = new VkBuffer[2];
    private final VkBuffer[] quadFade = new VkBuffer[2];
    private final VkBuffer[] quadReceiver = new VkBuffer[2];
    private final VkBuffer[] drawCommand = new VkBuffer[2];

    private final Long2LongOpenHashMap geoAddrCache = new Long2LongOpenHashMap();
    private int phase;
    private int count;
    private int cacheMaxQuads;
    private boolean receiverData;

    VkTranslucentTerrainRasterizer(VkMeshPipelines pipelines) {
        this.pipelines = pipelines;
        geoAddrCache.defaultReturnValue(0L);
    }

    @Override
    public void prepareCull(VkTerrainDrawManager manager, GpuTexture _, int _, int _) {
        phase ^= 1;
        VisibleRegionBatch batch = manager.translucentRegionBatch();
        count = batch.count;
        cacheMaxQuads = 0;
        if (count == 0) {
            return;
        }
        long totalIndex = 0L;
        for (int i = 0; i < count; i++) {
            totalIndex += manager.registry.translucentIndexCountSum(batch.regionIds[i]);
        }
        cacheMaxQuads = (int) (totalIndex / 6L);
        if (cacheMaxQuads == 0) {
            return;
        }

        ensureBuffers(phase, count);
        packRegionInput(batch, phase, count);
        manager.fillTranslucentLiveMask(liveMask[phase].mappedAddress());
        manager.boundModelView().getToAddress(modelViewUbo[phase].mappedAddress());
        receiverData = !TerrainOverlayDraw.isEmpty();
        ensureCacheBuffers(phase, cacheMaxQuads);

        VkCommandBuffer cmd = VkContext.beginCommands();
        VkContext.pushLabel(cmd, "flywheel:vk/terrain/mesh/translucent_gather");
        buildGeoAddrTable(batch, phase, count);
        if (receiverData) {
            if (receiverAddrTable[phase] == null) receiverAddrTable[phase] = new VkBuffer(STORAGE, count * 8L);
            else receiverAddrTable[phase].ensureCapacity(count * 8L);
            VkMeshUtil.writeReceiverAddrTable(receiverAddrTable[phase].mappedAddress(), batch, count);
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            long init = stack.nmalloc(Integer.BYTES, DRAW_COMMAND_BYTES);
            MemoryUtil.memPutInt(init, 0);
            MemoryUtil.memPutInt(init + 4L, 1);
            MemoryUtil.memPutInt(init + 8L, 1);
            MemoryUtil.memPutInt(init + 12L, 0);
            VK10.nvkCmdUpdateBuffer(cmd, drawCommand[phase].vkBuffer(), 0L, DRAW_COMMAND_BYTES, init);
        }

        VkComputePipeline emit = pipelines.emitPipeline();
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, emit.handle());
        long pyramidSampler = ((VulkanGpuSampler) RenderSystem.getSamplerCache()
                                                              .getClampToEdge(FilterMode.NEAREST)).vkSampler();
        writer.storage(0, regionInput[phase]);
        writer.storage(7, compactSections[phase]);
        writer.storage(14, liveMask[phase]);
        writer.uniform(5, manager.hizUboVk(), 0L, manager.hizUboBytes());
        writer.sampler(10, manager.terrainPyramidView(), pyramidSampler);
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, emit.layout());
        VK10.vkCmdDispatch(cmd, count, 1, 1);

        VkMeshUtil.gatherInputBarrier(cmd);

        GpuTextureView lightmapView = Minecraft.getInstance().gameRenderer.lightmap();
        long lightmapSampler = ((VulkanGpuSampler) RenderSystem.getSamplerCache()
                                                               .getClampToEdge(FilterMode.LINEAR)).vkSampler();
        VkComputePipeline gather = pipelines.gatherPipeline(receiverData);
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, gather.handle());
        writer.storage(0, regionInput[phase]);
        writer.storage(1, manager.registry.translucentSectionDataVkBuffer(), 0L,
                manager.registry.translucentSectionDataByteCapacity());
        writer.storage(2, compactSections[phase]);
        writer.storage(3, geoAddrTable[phase]);
        writer.storage(4, manager.registry.translucentVisVkBuffer(), 0L, manager.registry.translucentVisByteSize());
        writer.uniform(5, manager.hizUboVk(), 0L, manager.hizUboBytes());
        writer.sampler(12, ((VulkanGpuTextureView) lightmapView).vkImageView(), lightmapSampler);
        writer.storage(16, cache[phase]);
        writer.storage(17, quadFade[phase]);
        writer.storage(18, drawCommand[phase]);
        if (receiverData) {
            writer.storage(TerrainOverlayPipelines.RECEIVER_BINDING, receiverAddrTable[phase]);
            writer.storage(VkMeshPipelines.QUAD_RECEIVER_BINDING, quadReceiver[phase]);
        }
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, gather.layout());
        VK10.vkCmdDispatch(cmd, count, GATHER_GROUPS_PER_REGION, 1);

        VkCmd.publish(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT);
        VkContext.popLabel(cmd);
        VkContext.submitCommands(cmd);
    }

    #if MC >= 26.4
    @Override
    public void draw(VkTerrainDrawManager _, OitMode mode, VkCommandBuffer cmd, boolean fading, GpuTextureView _,
                     GpuSampler _) {
    #else
    @Override
    public void draw(VkTerrainDrawManager _, OitMode mode, VkCommandBuffer cmd, OitFramebuffer framebuffer,
                     boolean fading, GpuTextureView _, GpuTextureView blueNoiseView, GpuSampler _,
                     GpuSampler oitSampler, GpuSampler noiseSampler, boolean localRead) {
    #endif
        if (fading || count == 0 || cacheMaxQuads == 0) {
            return; // single stream: all translucent rides the settled (fading=false) call
        }
        Minecraft mc = Minecraft.getInstance();
        VkContext.pushLabel(cmd, switch (mode) {
            case DEPTH_RANGE -> "flywheel:vk/terrain/mesh/translucent_oit/_depth_range";
            case GENERATE_COEFFICIENTS -> "flywheel:vk/terrain/mesh/translucent_oit/_generate_coefficients";
            case EVALUATE -> "flywheel:vk/terrain/mesh/translucent_oit/_resolve";
            case OFF -> "flywheel:vk/terrain/mesh/translucent_oit/";
        });
        var sources = TerrainOverlayDraw.sources();
        VkMeshPipeline pipeline = #if MC >= 26.4 pipelines.producerPipeline(mode, sources)
                #else pipelines.producerPipeline(mode, localRead, sources) #endif;
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                #if MC >= 26.3 VkNativeOitPass.enginePipeline(pipeline) #else pipeline.handle() #endif);

        long atlasView = ((VulkanGpuTextureView) mc.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS)
                                                   .getTextureView()).vkImageView();
        long atlasSampler = ((VulkanGpuSampler) TerrainAtlasFilter.sampler()).vkSampler();
        GpuBufferSlice proj = RenderSystem.getProjectionMatrixBuffer();
        GpuBufferSlice fog = RenderSystem.getShaderFog();
        GpuBuffer globals = RenderSystem.getGlobalSettingsUniform();

        // Pull the decoded cache (the gather already decoded/folded/culled); lightmap is baked in, so no b12 here.
        writer.storage(2, cache[phase]);
        writer.storage(3, quadFade[phase]);
        writer.storage(4, drawCommand[phase]);
        writer.sampler(10, atlasView, atlasSampler);
        writer.uniform(16, ((VulkanGpuBuffer) proj.buffer()).vkBuffer(), proj.offset(), proj.length());
        writer.uniform(18, ((VulkanGpuBuffer) fog.buffer()).vkBuffer(), fog.offset(), fog.length());
        writer.uniform(20, ((VulkanGpuBuffer) globals).vkBuffer(), 0L, globals.size());
        writer.uniform(21, modelViewUbo[phase].vkBuffer(), 0L, modelViewUbo[phase].sizeBytes());
        #if MC >= 26.4
        VkNativeOitPass.writeInputs(writer, mode);
        #else
        if (mode != OitMode.DEPTH_RANGE) {
            long depthRangeView = ((VulkanGpuTextureView) framebuffer.depthBoundsView()).vkImageView();
            if (localRead) {
                writer.inputAttachment(14, depthRangeView);
            } else {
                writer.sampler(14, depthRangeView, ((VulkanGpuSampler) oitSampler).vkSampler());
            }
            writer.sampler(15, ((VulkanGpuTextureView) blueNoiseView).vkImageView(),
                    ((VulkanGpuSampler) noiseSampler).vkSampler());
        }
        if (mode == OitMode.EVALUATE) {
            long oitSamplerVk = ((VulkanGpuSampler) oitSampler).vkSampler();
            for (int i = 0; i < 4; i++) {
                long coeffView = ((VulkanGpuTextureView) framebuffer.coefficientsView(i)).vkImageView();
                if (localRead) {
                    writer.inputAttachment(24 + i, coeffView);
                } else {
                    writer.sampler(24 + i, coeffView, oitSamplerVk);
                }
            }
        }
        #endif
        bindOverlay(sources);
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout());

        EXTMeshShader.vkCmdDrawMeshTasksIndirectEXT(cmd, drawCommand[phase].vkBuffer(), 0L, 1, DRAW_COMMAND_BYTES);
        VkContext.popLabel(cmd);
    }

    @Override
    public void drawMlab(VkTerrainDrawManager _, OitInsertMode oitMode, VkCommandBuffer cmd, boolean fading,
                         VkMlabBuffers mlab, GpuTextureView _, GpuSampler _) {
        if (fading || count == 0 || cacheMaxQuads == 0) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        VkContext.pushLabel(cmd, switch (oitMode) {
            case KBUFFER -> "flywheel:vk/terrain/mesh/translucent_mlab/KBUFFER";
            case MLAB -> "flywheel:vk/terrain/mesh/translucent_mlab/MLAB";
            case ABUFFER -> "flywheel:vk/terrain/mesh/translucent_mlab/ABUFFER";
        });
        var sources = TerrainOverlayDraw.sources();
        VkMeshPipeline pipeline = pipelines.insertPipeline(oitMode, sources);
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                #if MC >= 26.3 VkNativeOitPass.enginePipeline(pipeline) #else pipeline.handle() #endif);

        long atlasView = ((VulkanGpuTextureView) mc.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS)
                                                   .getTextureView()).vkImageView();
        long atlasSampler = ((VulkanGpuSampler) TerrainAtlasFilter.sampler()).vkSampler();
        GpuBufferSlice proj = RenderSystem.getProjectionMatrixBuffer();
        GpuBufferSlice fog = RenderSystem.getShaderFog();
        GpuBuffer globals = RenderSystem.getGlobalSettingsUniform();

        writer.storage(2, cache[phase]);
        writer.storage(3, quadFade[phase]);
        writer.storage(4, drawCommand[phase]);
        writer.sampler(10, atlasView, atlasSampler);
        writer.uniform(16, ((VulkanGpuBuffer) proj.buffer()).vkBuffer(), proj.offset(), proj.length());
        writer.uniform(18, ((VulkanGpuBuffer) fog.buffer()).vkBuffer(), fog.offset(), fog.length());
        writer.uniform(20, ((VulkanGpuBuffer) globals).vkBuffer(), 0L, globals.size());
        writer.uniform(21, modelViewUbo[phase].vkBuffer(), 0L, modelViewUbo[phase].sizeBytes());
        mlab.bind(writer);
        bindOverlay(sources);
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout());

        EXTMeshShader.vkCmdDrawMeshTasksIndirectEXT(cmd, drawCommand[phase].vkBuffer(), 0L, 1, DRAW_COMMAND_BYTES);
        VkContext.popLabel(cmd);
    }

    private void packRegionInput(VisibleRegionBatch batch, int p, int n) {
        long ptr = regionInput[p].mappedAddress();
        for (int i = 0; i < n; i++) {
            long dst = ptr + (long) i * REGION_INPUT_STRIDE;
            TerrainRegionInput.write(dst, batch.originChunkX[i], batch.originChunkY[i],
                    batch.originChunkZ[i], batch.regionIds[i], 0);
        }
    }

    // Overlay sources only shrink within a frame, so they imply the receiver data the frame's gather wrote.
    private void bindOverlay(List<Identifier> sources) {
        if (sources.isEmpty()) return;
        writer.storage(VkMeshPipelines.QUAD_RECEIVER_BINDING, quadReceiver[phase]);
        var lightmap = Minecraft.getInstance().gameRenderer.lightmap();
        writer.sampler(12, VkContext.imageView(lightmap), VkContext.sampler(RenderSystem.getSamplerCache()
                                                                                        .getClampToEdge(
                                                                                                FilterMode.LINEAR)));
        TerrainOverlayDraw.bind(writer);
    }

    private void buildGeoAddrTable(VisibleRegionBatch batch, int p, int n) {
        geoAddrCache.clear();
        VkMeshUtil.writeGeoAddrTable(geoAddrTable[p].mappedAddress(), batch, n, geoAddrCache);
    }

    private void ensureBuffers(int p, int n) {
        if (regionInput[p] == null) {
            regionInput[p] = new VkBuffer(STORAGE, (long) n * REGION_INPUT_STRIDE);
            compactSections[p] = new VkBuffer(STORAGE, (long) n * COMPACT_BYTES);
            geoAddrTable[p] = new VkBuffer(STORAGE, (long) n * VkMeshUtil.GEO_ENTRY_BYTES);
            liveMask[p] = new VkBuffer(STORAGE, (long) n * LIVE_MASK_SLOT_BYTES);
            modelViewUbo[p] = new VkBuffer(UNIFORM, 64L);
        } else {
            regionInput[p].ensureCapacity((long) n * REGION_INPUT_STRIDE);
            compactSections[p].ensureCapacityDiscard((long) n * COMPACT_BYTES);
            geoAddrTable[p].ensureCapacity((long) n * VkMeshUtil.GEO_ENTRY_BYTES);
            liveMask[p].ensureCapacity((long) n * LIVE_MASK_SLOT_BYTES);
        }
    }

    private void ensureCacheBuffers(int p, int maxQuads) {
        long cacheBytes = (long) maxQuads * 4L * CACHED_VERT_BYTES;
        long quadBytes = (long) maxQuads * Integer.BYTES;
        if (cache[p] == null) {
            cache[p] = new VkBuffer(STORAGE, cacheBytes, true);
            quadFade[p] = new VkBuffer(STORAGE, quadBytes, true);
            drawCommand[p] = new VkBuffer(STORAGE | INDIRECT | TRANSFER_DST, DRAW_COMMAND_BYTES, true);
        } else {
            cache[p].ensureCapacity(cacheBytes);
            quadFade[p].ensureCapacity(quadBytes);
        }
        if (!receiverData) return;
        if (quadReceiver[p] == null) quadReceiver[p] = new VkBuffer(STORAGE, quadBytes, true);
        else quadReceiver[p].ensureCapacity(quadBytes);
    }

    @Override
    public void delete() {
        for (int p = 0; p < 2; p++) {
            if (receiverAddrTable[p] != null) receiverAddrTable[p].delete();
            if (quadReceiver[p] != null) quadReceiver[p].delete();
            if (regionInput[p] != null) {
                regionInput[p].delete();
            }
            if (compactSections[p] != null) {
                compactSections[p].delete();
            }
            if (geoAddrTable[p] != null) {
                geoAddrTable[p].delete();
            }
            if (liveMask[p] != null) {
                liveMask[p].delete();
            }
            if (modelViewUbo[p] != null) {
                modelViewUbo[p].delete();
            }
            if (cache[p] != null) {
                cache[p].delete();
            }
            if (quadFade[p] != null) {
                quadFade[p].delete();
            }
            if (drawCommand[p] != null) {
                drawCommand[p].delete();
            }
        }
    }
}
