package dev.engine_room.flywheel.backend.engine.indirect;

import dev.engine_room.flywheel.compat.backend.GameTexture;
#if MC >= 26.3
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.backend.engine.ChunkReplayData;
#endif
#if MC >= 26.3 && MC < 26.4
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
#endif
#if MC >= 26.4
import com.mojang.blaze3d.systems.RenderSystem;
import dev.engine_room.flywheel.backend.compile.NativeOitScope;
import net.minecraft.client.renderer.oit.OitStage;
#endif

import com.mojang.renderpearl.api.commands.CommandEncoder;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.OitConfig;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.ProgramAvailability;
import dev.engine_room.flywheel.backend.engine.*;
import dev.engine_room.flywheel.backend.vk.FlwPassBarrier;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.buffer.VkBuffer;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import dev.engine_room.flywheel.compat.backend.RenderPassOps;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

#if MC < 26.3
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import net.minecraft.client.renderer.texture.TextureManager;
#endif

import java.util.List;
import java.util.OptionalDouble;

import static dev.engine_room.flywheel.backend.vk.VkCmd.*;

abstract class VkInsertOitChain extends VkOitChain {
    final OitInsertMode mode;
    private final RenderTargetPass resolvePass = new RenderTargetPass(() -> "flywheel:vk/oit/resolve", new Vector4f(-1.0f));
    private final String producerLabel;
    private final String chunkLabel;
    private final String indirectChunkLabel;
    private final String blockEntityLabel;
    #if MC < 26.3
    private final String fabulousLabel;
    #endif

    @Nullable
    VkBuffer countOrHead;
    @Nullable
    VkBuffer ubo;

    VkInsertOitChain(VkIndirectDrawManager m, OitFramebuffer framebuffer, OitInsertMode mode) {
        super(m, framebuffer);
        this.mode = mode;
        producerLabel = "flywheel:vk/oit/" + mode;
        chunkLabel = "flywheel:vk/oit/chunk/" + mode;
        indirectChunkLabel = "flywheel:vk/oit/chunk_indirect/" + mode;
        blockEntityLabel = "flywheel:vk/oit/ber/" + mode;
        #if MC < 26.3
        fabulousLabel = "flywheel:vk/oit/fabulous/" + mode;
        #endif
    }

    abstract void ensurePayload(long pixels, int layers, int maxNodes);

    abstract void releasePayload();

    abstract VkMlabBuffers buffers();

    abstract int headClearValue();

    void recordClearExtra(VkCommandBuffer _) {
    }

    int maxNodes(long _) {
        return 0;
    }

    /**
     * {@code instanceAdditive}: engine {@code ORDER_INDEPENDENT_ADDITIVE} draws, read after every insert.
     */
    void render(VkOitRenderer.ChainInputs in, boolean instanceAdditive #if MC < 26.4 , boolean fused #endif) {
        #if MC < 26.3
        FabulousCaptures fabulous = in.replay().fabulous();
        int layerMask = fabulous != null ? fabulous.layerMask(!OitConfig.exactFabulous()) : 0;
        #else
        int layerMask = 0;
        #endif
        VkMlabBuffers mlab;
        try {
            mlab = ensureStorage(in.width(), in.height());
        } catch (ProgramAvailability.Failure failure) {
            throw failure;
        } catch (BackendUnavailableException failure) {
            throw new ProgramAvailability.Failure(ProgramAvailability.insert(mode), failure);
        }
        boolean emission = producers(in, mlab, layerMask, instanceAdditive #if MC < 26.4 , fused #endif);
        framebuffer.prepareNearestDepth();
        var resolveDescriptor = resolvePass.descriptor(in.colorView(), in.depthView(), in.width(), in.height(),
                framebuffer.nearestDepthView());
        resolve(in, resolveDescriptor, emission);
        nearestDepth(in.encoder(), in.compositeDescriptor(), in.frame(), in.width(), in.height(),
                VkContext.colorFormat(in.colorView()));
    }

    private VkMlabBuffers ensureStorage(int width, int height) {
        long pixels = (long) width * height;
        int storage = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT;
        if (ubo == null) {
            ubo = new VkBuffer(VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, 32L,
                    true);
        }
        long countBytes = pixels * (m.oit.sortedLayer.front() ? 3 : 1) * Integer.BYTES;
        if (countOrHead == null) {
            countOrHead = new VkBuffer(storage, countBytes, true);
        } else {
            countOrHead.ensureCapacityExact(countBytes);
        }
        ensurePayload(pixels, OitConfig.layersFor(mode), maxNodes(pixels));
        return buffers();
    }

    // Recorded: the frames in flight still read theirs.
    private void updateUniforms(VkCommandBuffer cmd, int width, int height, int layerMask) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VK10.vkCmdUpdateBuffer(cmd, ubo.vkBuffer(), 0L, stack.ints(width, height, maxNodes((long) width * height),
                    OitConfig.layersFor(mode), layerMask, m.oit.sortedLayer.front() ? 1 : 0));
        }
    }

    /**
     * Returns whether the emission target holds additive emission.
     */
    private boolean producers(VkOitRenderer.ChainInputs in, VkMlabBuffers mlab, int layerMask, boolean instanceAdditive
                              #if MC < 26.4 , boolean fused #endif) {
        int width = in.width();
        int height = in.height();
        long pixels = (long) width * height;
        NativeOitReplay nativeReplay = in.nativeReplay();
        // 26.4: no fused insert graph; native producers replay into separate passes.
        boolean graph = #if MC >= 26.4 false #else fused && nativeReplay != null #endif;

        VkCommandBuffer cmd = VkContext.beginCommands();
        VkContext.pushLabel(cmd, producerLabel);
        VkContext.pushLabel(cmd, "flywheel:vk/oit/mlab/barrier");
        memoryBarrier(cmd,
                VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT | VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT | VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT | VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
        VkContext.popLabel(cmd);
        VkContext.pushLabel(cmd, "flywheel:vk/oit/mlab/clear");
        VK10.vkCmdFillBuffer(cmd, countOrHead.vkBuffer(), 0L, pixels * Integer.BYTES, headClearValue());
        recordClearExtra(cmd);
        updateUniforms(cmd, width, height, layerMask);
        memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT
                        | VK10.VK_ACCESS_UNIFORM_READ_BIT);
        VkContext.popLabel(cmd);

        if (graph) {
            #if MC < 26.4
            nativeProducers(in, nativeReplay, mlab);
            #endif
        } else {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkRenderingInfo rendering = VkRenderingInfo.calloc(stack).sType$Default();
                rendering.renderArea().extent().set(width, height);
                rendering.layerCount(1);
                VkContext.attachDepth(stack, rendering, in.depthView());
                KHRDynamicRendering.vkCmdBeginRenderingKHR(cmd, rendering);
            }
            try {
                setViewportScissor(cmd, width, height);

                VkOitRenderer.OitFrame frame = in.frame();
                VkOitRenderer.OitReplay replay = in.replay();
                if (in.hasInstanceOit()) {
                    #if MC >= 26.3
                    if (ClassicSky.clouds()) {
                        insertLayer(cmd, mlab, frame.oitSampler(), framebuffer.cloudsColorView(), framebuffer.cloudsDepthView());
                    }
                    if (ClassicSky.weather()) {
                        insertLayer(cmd, mlab, frame.oitSampler(), framebuffer.weatherColorView(), framebuffer.weatherDepthView());
                    }
                    #endif
                    VkContext.pushLabel(cmd, "flywheel:vk/oit/mlab/instances");
                    bindInstances(cmd, in.vertexVk(), in.indexVk());
                    m.drawMlabProducerGeometry(mode, cmd, frame, mlab);
                    VkContext.popLabel(cmd);
                }
                in.producers().draw(cmd, null, mode, false, VkRawOitPass.Route.INSERT, _ -> {
                }, mlab);
                if (replay.terrain() instanceof VkFoldedOitReplay t) {
                    t.replayMlab(cmd, mode, mlab, replay.lightmapView(), replay.loSampler());
                }
                #if MC < 26.4
                if (replay.chunks() != null) {
                    insertChunks(cmd, frame, replay.chunks(), mlab);
                }
                #endif
                if (replay.ber() != null && !replay.ber().isEmpty()) {
                    insertBer(cmd, frame, replay.ber(), mlab);
                }
                #if MC < 26.3
                if (OitConfig.exactFabulous() && replay.fabulous() != null && replay.fabulous().hasWeather()) {
                    insertWeather(cmd, frame, replay.fabulous(), mlab);
                }
                #endif

            } finally {
                KHRDynamicRendering.vkCmdEndRenderingKHR(cmd);
            }
            #if MC >= 26.4
            ChunkSectionsToRender chunks = in.replay().chunks();
            if (chunks != null) {
                // Vanilla chunks replay through their own accumulate producers, adapted in a renderpearl pass.
                memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                        VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                        VK10.VK_ACCESS_SHADER_WRITE_BIT,
                        VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
                try (RenderPass pass = in.encoder().createRenderPass(RenderPassOps.builder(
                                () -> "flywheel:vk/oit/chunk_insert")
                        .withDepthAttachment(in.depthView(), OptionalDouble.empty())
                        .withRenderArea(new RenderPass.RenderArea(0, 0, width, height)).build())) {
                    RenderSystem.bindDefaultUniforms(pass);
                    NativeOitScope.runInsert(mode, false, mlab,
                            () -> ChunkReplayData.replay(pass, chunks, OitStage.ACCUMULATE));
                }
            }
            #endif
            if (nativeReplay != null) {
                // Raw pass: no renderpearl post-pass barrier; native passes append to its storage.
                memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                        VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                        VK10.VK_ACCESS_SHADER_WRITE_BIT,
                        VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
                nativeReplay.replayInsert(RenderPassOps.builder(() -> "flywheel:vk/oit/native_insert")
                                                       .withDepthAttachment(in.depthView(), OptionalDouble.empty())
                                                       .withRenderArea(new RenderPass.RenderArea(0, 0, width, height))
                                                       .build(),
                        mode, false, mlab, in.nativeFrame());
            }
        }
        VkContext.pushLabel(cmd, "flywheel:vk/oit/mlab/publish");
        publish(cmd, VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
                        | VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT | VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
                        | VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
        VkContext.popLabel(cmd);
        VkContext.popLabel(cmd);
        VkContext.submitCommands(cmd);
        VkSortedLayer blocks = m.oit.sortedLayer;
        if (blocks.blends()) {
            blocks.draw(in, mode, mlab, () -> {
                #if MC < 26.3
                writeLayers(in);
                #endif
            });
        }
        boolean emission = instanceAdditive || nativeReplay != null && nativeReplay.hasAdditive()
                || in.producers().hasEmission();
        if (emission) {
            #if MC >= 26.3 && MC < 26.4
            if (graph) emissionGraph(in, nativeReplay, mlab, instanceAdditive);
            else emission(in, mlab, instanceAdditive);
            #else
            emission(in, mlab, instanceAdditive);
            #endif
        }
        return emission;
    }

    #if MC < 26.4
    /**
     * Fused insert graph.
     */
    private void nativeProducers(VkOitRenderer.ChainInputs in, NativeOitReplay replay, VkMlabBuffers storage) {
        #if MC >= 26.3
        var targets = replay.vulkanTargets(framebuffer, true);
        VkNativeOitPass.get(VkNativeOitPass.spec(targets, true)).record(targets, true,
                in.width(), in.height(), in.far(), owner -> {
                    if (owner.phase() == VkNativeOitPass.Phase.INSERT_MAIN) {
                        if (in.hasInstanceOit()) {
                            bindInstances(owner.commandBuffer(), in.vertexVk(), in.indexVk());
                            m.drawMlabProducerGeometry(mode, owner.commandBuffer(), in.frame(), storage);
                        }
                        in.producers().draw(owner.commandBuffer(), null, mode, false, VkRawOitPass.Route.INSERT,
                                _ -> {
                                }, storage);
                    }
                    replay.replayVulkanCategory(owner, mode, storage, framebuffer, in.nativeFrame());
                });
        #else
        throw new UnsupportedOperationException("Native OIT categories require Minecraft 26.3");
        #endif
    }
    #endif

    #if MC >= 26.3 && MC < 26.4
    /**
     * After the fused insert graph: the one-subpass emission pass reads the storage its inserts wrote.
     */
    private void emissionGraph(VkOitRenderer.ChainInputs in, NativeOitReplay replay, VkMlabBuffers storage,
                               boolean instanceAdditive) {
        framebuffer.prepareSize();
        framebuffer.prepareEmission();
        var targets = replay.vulkanTargets(framebuffer, true);
        VkNativeOitPass.getEmission(VulkanConst.toVk(targets.mainDepth().texture().getFormat())).record(targets,
                false, in.width(), in.height(), 0.0f, owner -> {
                    if (instanceAdditive) {
                        bindInstances(owner.commandBuffer(), in.vertexVk(), in.indexVk());
                        m.drawMlabEmissionGeometry(mode, owner.commandBuffer(), in.frame(), storage,
                                () -> writeEmissionReads(in));
                    }
                    in.producers().draw(owner.commandBuffer(), null, mode, true, VkRawOitPass.Route.EMISSION, _ -> {
                    }, storage);
                    // Native additive selections happened in the insert graph.
                    if (replay.hasAdditive()) {
                        replay.replayVulkanCategory(owner, mode, storage, framebuffer, in.nativeFrame());
                    }
                });
    }
    #endif

    /**
     * Separate route: the engine's emission pass clears the target, then native additive draws replay in their own.
     */
    private void emission(VkOitRenderer.ChainInputs in, VkMlabBuffers mlab, boolean instanceAdditive) {
        framebuffer.prepareSize();
        framebuffer.prepareEmission();
        RenderPassDescriptor descriptor = framebuffer.emissionDescriptor(in.depthView());
        FlwPassBarrier.expectFramebufferSample();
        try (RenderPass pass = in.encoder().createRenderPass(descriptor)) {
            VkCommandBuffer cmd = VkContext.renderPass(pass).commandBuffer;
            setViewportScissor(cmd, in.width(), in.height());
            VkContext.pushLabel(cmd, "flywheel:vk/oit/mlab/emission");
            if (instanceAdditive) {
                bindInstances(cmd, in.vertexVk(), in.indexVk());
                #if MC >= 26.4
                VkNativeOitPass.within(pass, null, () -> m.drawMlabEmissionGeometry(mode, cmd, in.frame(), mlab,
                        () -> writeEmissionReads(in)));
                #else
                m.drawMlabEmissionGeometry(mode, cmd, in.frame(), mlab, () -> writeEmissionReads(in));
                #endif
            }
            #if MC >= 26.4
            VkNativeOitPass.within(pass, null, () -> in.producers().draw(cmd, null, mode, true, VkRawOitPass.Route.EMISSION,
                    _ -> {
                    }, mlab));
            #else
            in.producers().draw(cmd, null, mode, true, VkRawOitPass.Route.EMISSION, _ -> {
            }, mlab);
            #endif
            VkContext.popLabel(cmd);
        } finally {
            FlwPassBarrier.clear();
        }
        NativeOitReplay nativeReplay = in.nativeReplay();
        if (nativeReplay != null && nativeReplay.hasAdditive()) {
            nativeReplay.replayInsert(descriptor, mode, true, mlab, in.nativeFrame());
        }
    }

    // What the engine's additive draws read besides the storage.
    private void writeEmissionReads(VkOitRenderer.ChainInputs in) {
        #if MC < 26.3
        writeLayers(in);
        #endif
        if (m.oit.sortedLayer.slices()) m.oit.sortedLayer.bindEmissionReads(in);
    }

    #if MC < 26.4
    private void insertChunks(VkCommandBuffer cmd, VkOitRenderer.OitFrame frame, ChunkSectionsToRender chunks,
                              VkMlabBuffers mlab) {
        #if MC >= 26.3
        if (chunks instanceof ChunkSectionsToRender.DrawIndirect indirect) {
            if (indirect.drawGroupsPerLayer.get(ChunkSectionLayer.TRANSLUCENT).isEmpty()) return;
            VkContext.pushLabel(cmd, indirectChunkLabel);
            VkGraphicsPipeline pipeline = m.programs.oit().chunkMlabPipeline(mode, true);
            VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.handle());
            writeIndirectChunkUniforms(frame, indirect, VkContext.imageView(ChunkReplayData.textureView()));
            mlab.bind(m.writer);
            m.writer.flush(cmd, VK12.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout());
            drawIndirectChunks(cmd, indirect, chunkSharedIndexBuffer(chunks));
            VkContext.popLabel(cmd);
            return;
        }
        var draws = ChunkReplayData.separateDraws(chunks);
        if (draws.isEmpty()) return;
        VkContext.pushLabel(cmd, chunkLabel);
        VkGraphicsPipeline pipeline = m.programs.oit().chunkMlabPipeline(mode);
        VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.handle());
        long atlasView = VkContext.imageView(ChunkReplayData.textureView());
        long sharedIndexBuffer = chunkSharedIndexBuffer(chunks);
        for (var draw : draws) {
            bindChunkDraw(cmd, frame, chunks, atlasView, sharedIndexBuffer, draw);
            mlab.bind(m.writer);
            m.writer.flush(cmd, VK12.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout());
            VK12.vkCmdDrawIndexed(cmd, draw.indexCount(), 1, draw.firstIndex(), draw.baseVertex(), 0);
        }
        VkContext.popLabel(cmd);
        #else
        var drawGroup = chunks.drawGroupsPerLayer().get(ChunkSectionLayer.TRANSLUCENT);
        if (drawGroup == null || drawGroup.isEmpty()) {
            return;
        }
        VkContext.pushLabel(cmd, chunkLabel);
        VkGraphicsPipeline pipeline = m.programs.oit().chunkMlabPipeline(mode);
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.handle());
        long atlasView = VkContext.imageView(chunks.textureView());
        long sharedIndexBuffer = chunkSharedIndexBuffer(chunks);
        for (var draws : drawGroup.values()) {
            for (RenderPass.Draw<GpuBufferSlice[]> draw : draws.reversed()) {
                bindChunkDraw(cmd, frame, chunks, atlasView, sharedIndexBuffer, draw);
                mlab.bind(m.writer);
                m.writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout());
                VK10.vkCmdDrawIndexed(cmd, draw.indexCount(), 1, draw.firstIndex(), draw.baseVertex(), 0);
            }
        }
        VkContext.popLabel(cmd);
        #endif
    }

    #endif

    #if MC >= 26.3
    private void insertLayer(VkCommandBuffer cmd, VkMlabBuffers mlab, long sampler,
                             GpuTextureView color, GpuTextureView depth) {
        var pipeline = m.programs.oit().skyMlabPipeline(mode);
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.handle());
        m.writer.sampler(29, VkContext.imageView(color), sampler);
        m.writer.sampler(30, VkContext.imageView(depth), sampler);
        mlab.bind(m.writer);
        m.writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout());
        VK10.vkCmdDraw(cmd, 3, 1, 0, 0);
    }
    #endif

    private void insertBer(VkCommandBuffer cmd, VkOitRenderer.OitFrame frame, BerTranslucentCapture ber,
                           VkMlabBuffers mlab) {
        VkContext.pushLabel(cmd, blockEntityLabel);
        for (BerFamily family : BerFamily.VALUES) {
            List<BerTranslucentCapture.CapturedDraw> draws = ber.draws(family);
            if (draws.isEmpty()) {
                continue;
            }
            VkGraphicsPipeline pipeline = m.programs.oit().berMlabPipeline(family, mode);
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.handle());
            for (BerTranslucentCapture.CapturedDraw draw : draws) {
                bindBerDraw(cmd, frame, family, draw);
                mlab.bind(m.writer);
                m.writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout());
                StagedVertexBuffer.ExecuteInfo info = draw.info();
                VK10.vkCmdDrawIndexed(cmd, info.indexCount(), 1, info.firstIndex(), info.baseVertex(), 0);
            }
        }
        VkContext.popLabel(cmd);
    }

    #if MC < 26.3
    private void insertWeather(VkCommandBuffer cmd, VkOitRenderer.OitFrame frame, FabulousCaptures fab,
                               VkMlabBuffers mlab) {
        VkContext.pushLabel(cmd, fabulousLabel);
        VkGraphicsPipeline pipeline = m.programs.oit().fabulous().weatherMlabPipeline(mode);
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.handle());
        bindVertexBuffer(cmd, VkContext.buffer(fab.weatherVertices));
        RenderSystem.AutoStorageIndexBuffer indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        GpuBuffer indexGpu = indices.getBuffer(6 * (fab.rainColumns + fab.snowColumns));
        int indexType = indices.type() == IndexType.SHORT ? VK10.VK_INDEX_TYPE_UINT16 : VK10.VK_INDEX_TYPE_UINT32;
        VK10.vkCmdBindIndexBuffer(cmd, VkContext.buffer(indexGpu), 0L, indexType);

        TextureManager textureManager = frame.textureManager();
        drawWeatherRange(cmd, frame, fab, mlab, pipeline,
                textureManager.getTexture(WeatherLayer.RAIN), 0, fab.rainColumns);
        drawWeatherRange(cmd, frame, fab, mlab, pipeline,
                textureManager.getTexture(WeatherLayer.SNOW), fab.rainColumns, fab.snowColumns);
        VkContext.popLabel(cmd);
    }

    private void drawWeatherRange(VkCommandBuffer cmd, VkOitRenderer.OitFrame frame, FabulousCaptures fab,
                                  VkMlabBuffers mlab,
                                  VkGraphicsPipeline pipeline, GameTexture texture, int startColumn,
                                  int columnCount) {
        if (columnCount == 0) {
            return;
        }
        m.writer.sampler(10, VkContext.imageView(texture.getTextureView()), VkContext.sampler(texture.getSampler()))
                .sampler(12, frame.lightmapView(), frame.overlaySampler())
                .uniform(16, frame.projection())
                .uniform(17, fab.weatherTransform)
                .uniform(18, frame.fog());
        mlab.bind(m.writer);
        m.writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout());
        VK10.vkCmdDrawIndexed(cmd, columnCount * 6, 1, startColumn * 6, 0, 0);
    }
    #endif

    #if MC < 26.3
    private void writeLayers(VkOitRenderer.ChainInputs in) {
        VkOitRenderer.OitFrame frame = in.frame();
        long placeholder = frame.lightmapView();
        FabulousCaptures fab = in.replay().fabulous();
        boolean clouds = fab != null && fab.hasClouds();
        boolean item = fab != null && fab.hasItemLayer();
        boolean particle = fab != null && fab.hasParticleLayer();
        m.writer.sampler(29, clouds ? VkContext.imageView(framebuffer.cloudsColorView()) : placeholder,
                frame.oitSampler());
        m.writer.sampler(30, clouds ? VkContext.imageView(framebuffer.cloudsDepthView()) : placeholder,
                frame.oitSampler());
        m.writer.sampler(32, item ? VkContext.imageView(fab.itemLayerColor) : placeholder, frame.oitSampler());
        m.writer.sampler(33, item ? VkContext.imageView(fab.itemLayerDepth) : placeholder, frame.oitSampler());
        m.writer.sampler(34, particle ? VkContext.imageView(fab.particleLayerColor) : placeholder,
                frame.oitSampler());
        m.writer.sampler(35, particle ? VkContext.imageView(fab.particleLayerDepth) : placeholder,
                frame.oitSampler());
        boolean weather = fab != null && fab.hasWeather() && !OitConfig.exactFabulous();
        m.writer.sampler(36, weather ? VkContext.imageView(framebuffer.weatherColorView()) : placeholder,
                frame.oitSampler());
        m.writer.sampler(37, weather ? VkContext.imageView(framebuffer.weatherDepthView()) : placeholder,
                frame.oitSampler());
    }
    #endif

    private void resolve(VkOitRenderer.ChainInputs in, RenderPassDescriptor descriptor, boolean emission) {
        VkOitRenderer.OitFrame frame = in.frame();
        FlwPassBarrier.expectFramebufferSample();
        try (RenderPass pass = in.encoder().createRenderPass(descriptor)) {
            VkCommandBuffer cmd = VkContext.renderPass(pass).commandBuffer;
            setViewportScissor(cmd, in.width(), in.height());
            VkContext.pushLabel(cmd, "flywheel:vk/oit/composite");
            VkSortedLayer blocks = m.oit.sortedLayer;
            VkGraphicsPipeline pipeline = blocks.blends()
                    ? m.programs.oit().sortedResolvePipeline(mode, emission, blocks.resolveFlags())
                    : m.programs.oit().mlabResolvePipeline(mode, emission);
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                    #if MC >= 26.4 pipeline.variant(VkContext.subpass(pass), null)
                    #else pipeline.handle(VkContext.colorFormat(in.colorView())) #endif);
            #if MC < 26.3
            writeLayers(in);
            #endif
            if (emission) {
                m.writer.sampler(38, VkContext.imageView(framebuffer.emissionView()), frame.oitSampler());
            }
            buffers().bind(m.writer);
            if (blocks.blends()) blocks.bindResolveReads(in);
            m.writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout());
            VK10.vkCmdDraw(cmd, 3, 1, 0, 0);
            VkContext.popLabel(cmd);
        } finally {
            FlwPassBarrier.clear();
        }
    }

    private void nearestDepth(CommandEncoder encoder, RenderPassDescriptor descriptor, VkOitRenderer.OitFrame frame,
                              int width, int height, int colorFormat) {
        FlwPassBarrier.expectFramebufferProducer();
        try (RenderPass pass = encoder.createRenderPass(descriptor)) {
            VkCommandBuffer cmd = VkContext.renderPass(pass).commandBuffer;
            setViewportScissor(cmd, width, height);
            VkContext.pushLabel(cmd, "flywheel:vk/oit/nearest_depth");
            VkGraphicsPipeline pipeline = m.programs.oit().mlabNearestDepthPipeline(mode);
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                    #if MC >= 26.4 pipeline.variant(VkContext.subpass(pass), null) #else pipeline.handle(colorFormat) #endif);
            m.writer.sampler(39, VkContext.imageView(framebuffer.nearestDepthView()), frame.oitSampler());
            m.writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout());
            VK10.vkCmdDraw(cmd, 3, 1, 0, 0);
            VkContext.popLabel(cmd);
        } finally {
            FlwPassBarrier.clear();
        }
    }

    void delete() {
        releasePayload();
        if (countOrHead != null) {
            countOrHead.delete();
            countOrHead = null;
        }
        if (ubo != null) {
            ubo.delete();
            ubo = null;
        }
    }
}
