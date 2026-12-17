// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2023-2026 Cortex and Nvidium contributors
// Copyright (C) 2026 movblock (modifications: the VK_EXT_mesh_shader port + CrankShaft integration)
// Derivative work of Nvidium GlPrimaryTerrainRasterizer (the single-multidraw mesh-task scheme).

package me.mlbv.meshlet.mesh.vk;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.engine_room.flywheel.backend.compile.TerrainOverlayPipelines;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainAtlasFilter;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainDrawDispatcher.VisibleRegionBatch;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainOverlayDraw;
import dev.engine_room.flywheel.backend.engine.terrain.VkTerrainDrawManager;
import dev.engine_room.flywheel.backend.engine.terrain.VkTerrainMeshDrawStrategy;

import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.buffer.VkBuffer;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
#if MC >= 26.4
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
#endif
import dev.engine_room.flywheel.backend.vk.shader.VkMeshPipeline;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTMeshShader;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * The opaque vk_mesh_shader terrain draw strategy: the VK twin of {@code GlPrimaryTerrainRasterizer}. Replaces the
 * MDI opaque draw with one {@code vkCmdDrawMeshTasksEXT} per pass whose task stage culls; geometry is read by device
 * address (BDA).
 */
final class VkPrimaryTerrainRasterizer implements VkTerrainMeshDrawStrategy {
    private static final int PASS_COUNT = 2;
    private static final int TASK_SECTIONS = 32; // payload.glsl
    private static final int MASK_WORDS = VkMeshUtil.REGION_SIZE / Integer.SIZE;
    private static final int STORAGE = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
    private final VkMeshPipelines pipelines;
    private final VkDescriptorWriter writer = new VkDescriptorWriter();

    private final VkBuffer[][] taskList = new VkBuffer[PASS_COUNT][2];
    private final int[][] taskCount = new int[PASS_COUNT][2];
    private final VkBuffer[][] geoAddrTable = new VkBuffer[PASS_COUNT][2];
    private final VkBuffer[][] receiverAddrTable = new VkBuffer[PASS_COUNT][2];

    private final Long2LongOpenHashMap geoAddrCache = new Long2LongOpenHashMap();
    private int cacheParity = -1;

    VkPrimaryTerrainRasterizer(VkMeshPipelines pipelines) {
        this.pipelines = pipelines;
        geoAddrCache.defaultReturnValue(0L);
    }

    // One entry per task workgroup: slot << 3 | k for the k-th TASK_SECTIONS present sections of the slot's region.
    private static int writeTaskList(long ptr, VisibleRegionBatch batch, int[] presentMask) {
        int count = 0;
        for (int slot = 0; slot < batch.count; slot++) {
            int base = batch.regionIds[slot] * MASK_WORDS;
            int present = 0;
            for (int w = 0; w < MASK_WORDS; w++) {
                present += Integer.bitCount(presentMask[base + w]);
            }
            for (int k = 0; k * TASK_SECTIONS < present; k++) {
                MemoryUtil.memPutInt(ptr + (long) count++ * Integer.BYTES, slot << 3 | k);
            }
        }
        return count;
    }

    @Override
    public void prepare(VkTerrainDrawManager manager, int pass) {
        VisibleRegionBatch batch = manager.boundBatch;
        int n = batch.count;
        int parity = manager.boundParity;
        ensureBuffers(pass, parity, n);
        if (parity != cacheParity) {
            geoAddrCache.clear();
            cacheParity = parity;
        }
        VkMeshUtil.writeGeoAddrTable(geoAddrTable[pass][parity].mappedAddress(), batch, n, geoAddrCache);
        taskCount[pass][parity] = writeTaskList(taskList[pass][parity].mappedAddress(), batch,
                manager.registry.presentMaskShadow(pass));
        if (!TerrainOverlayDraw.isEmpty()) {
            if (receiverAddrTable[pass][parity] == null)
                receiverAddrTable[pass][parity] = new VkBuffer(STORAGE, n * 8L);
            else receiverAddrTable[pass][parity].ensureCapacity(n * 8L);
            VkMeshUtil.writeReceiverAddrTable(receiverAddrTable[pass][parity].mappedAddress(), batch, n);
        }
    }

    #if MC >= 26.4
    // 26.4: Mojang's passes are VkRenderPasses; the pipeline binds as the pass's subpass variant, which
    // VkMeshTerrainPrograms.warm prepares.
    @Override
    public void drawOpaque(VkTerrainDrawManager manager, int pass, VkGraphicsPipeline.Subpass subpass,
                           VkCommandBuffer cmd) {
        int colorFormat = VkContext.mainColorFormat();
    #else
    @Override
    public void drawOpaque(VkTerrainDrawManager manager, int pass, int colorFormat, VkCommandBuffer cmd) {
    #endif
        int parity = manager.boundParity;
        Minecraft mc = Minecraft.getInstance();
        VkContext.pushLabel(cmd, "flywheel:vk/terrain/mesh/draw/" + (pass == 0 ? "solid" : "cutout"));
        var sources = TerrainOverlayDraw.sources();
        VkMeshPipeline draw = pipelines.opaquePipeline(pass != 0, colorFormat, sources);
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                #if MC >= 26.4 draw.variant(subpass, null) #else draw.handle() #endif);

        long atlasView = ((VulkanGpuTextureView) mc.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS)
                                                   .getTextureView()).vkImageView();
        long atlasSampler = ((VulkanGpuSampler) TerrainAtlasFilter.sampler()).vkSampler();
        long lightmapView = ((VulkanGpuTextureView) mc.gameRenderer.lightmap()).vkImageView();
        long lightmapSampler = ((VulkanGpuSampler) RenderSystem.getSamplerCache()
                                                               .getClampToEdge(FilterMode.LINEAR)).vkSampler();
        long pyramidSampler = ((VulkanGpuSampler) RenderSystem.getSamplerCache()
                                                              .getClampToEdge(FilterMode.NEAREST)).vkSampler();
        GpuBufferSlice fog = RenderSystem.getShaderFog();
        GpuBufferSlice projection = RenderSystem.getProjectionMatrixBuffer();
        GpuBuffer globals = RenderSystem.getGlobalSettingsUniform();

        writer.storage(0, manager.regionInputVk(pass), 0L, manager.regionInputBytes(pass));
        writer.storage(1, manager.registry.sectionDataVkBuffer(pass), 0L,
                manager.registry.sectionDataByteCapacity(pass));
        writer.storage(2, manager.registry.sectionVisVkBuffer(pass), 0L, manager.registry.sectionVisByteSize());
        writer.storage(3, geoAddrTable[pass][parity]);
        writer.storage(4, manager.registry.translucentVisVkBuffer(), 0L, manager.registry.translucentVisByteSize());
        writer.uniform(5, manager.hizUboVk(), 0L, manager.hizUboBytes());
        writer.storage(7, manager.registry.presentMaskVkBuffer(pass), 0L,
                manager.registry.presentMaskByteCapacity(pass));
        writer.storage(8, taskList[pass][parity]);
        writer.sampler(10, atlasView, atlasSampler);
        writer.sampler(11, manager.terrainPyramidView(), pyramidSampler);
        writer.sampler(12, lightmapView, lightmapSampler);
        writer.uniform(16, ((VulkanGpuBuffer) projection.buffer()).vkBuffer(), projection.offset(),
                projection.length());
        writer.uniform(18, ((VulkanGpuBuffer) fog.buffer()).vkBuffer(), fog.offset(), fog.length());
        writer.uniform(20, ((VulkanGpuBuffer) globals).vkBuffer(), 0L, globals.size());
        writer.uniform(21, manager.chunkSectionUboVk(), 0L, manager.chunkSectionUboSize());
        if (!sources.isEmpty()) {
            writer.storage(TerrainOverlayPipelines.RECEIVER_BINDING, receiverAddrTable[pass][parity]);
            TerrainOverlayDraw.bind(writer);
        }
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, draw.layout());
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VK10.vkCmdPushConstants(cmd, draw.layout().pipelineLayout(), EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT, 0,
                    stack.ints(manager.boundPhase));
        }

        EXTMeshShader.vkCmdDrawMeshTasksEXT(cmd, taskCount[pass][parity], 1, 1);
        VkContext.popLabel(cmd);
    }

    private void ensureBuffers(int pass, int parity, int n) {
        long tasks = (long) n * (VkMeshUtil.REGION_SIZE / TASK_SECTIONS) * Integer.BYTES;
        long geo = (long) n * VkMeshUtil.GEO_ENTRY_BYTES;
        if (taskList[pass][parity] == null) {
            taskList[pass][parity] = new VkBuffer(STORAGE, tasks);
            geoAddrTable[pass][parity] = new VkBuffer(STORAGE, geo);
        } else {
            taskList[pass][parity].ensureCapacity(tasks);
            geoAddrTable[pass][parity].ensureCapacity(geo);
        }
    }

    @Override
    public void delete() {
        for (int p = 0; p < PASS_COUNT; p++) {
            for (int q = 0; q < 2; q++) {
                if (taskList[p][q] != null) {
                    taskList[p][q].delete();
                }
                if (geoAddrTable[p][q] != null) {
                    geoAddrTable[p][q].delete();
                }
                if (receiverAddrTable[p][q] != null) receiverAddrTable[p][q].delete();
            }
        }
    }
}
