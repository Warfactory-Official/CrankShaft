package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.FilterMode;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.backend.compile.*;
import dev.engine_room.flywheel.backend.engine.MaterialEncoder;
import dev.engine_room.flywheel.backend.engine.MaterialSamplers;
import dev.engine_room.flywheel.backend.engine.uniform.FrameUniforms;
import dev.engine_room.flywheel.backend.vk.VkCmd;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.buffer.VkBuffer;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkComputePipeline;
#if MC >= 26.4
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
#endif
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline.DepthState;
import dev.engine_room.flywheel.backend.vk.shader.VkMeshPipeline;
import dev.engine_room.flywheel.lib.material.SimpleMaterial;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.util.Mth;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTMeshShader;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.List;

/**
 * The vk_mesh_shader VISUAL DrawManager: solid + OIT draws go through vkCmdDrawMeshTasksIndirectEXT (per-type EXT mesh pipelines over the same cull/apply output); crumbling via the EXT crumbling mesh variant.
 */
public final class VkMeshVisualDrawManager extends VkIndirectDrawManager {
    public VkMeshVisualDrawManager(VkPrograms programs) {
        super(programs, programs.meshHeap());
    }

    private static void pushMeshVisualConstants(VkCommandBuffer cmd, VkMeshPipeline pipeline, MeshVisualInputs in,
                                                int baseDraw) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long pc = stack.nmalloc(VkMeshVisualPipelines.PUSH_BYTES);
            MemoryUtil.memPutLong(pc, in.vertsAddr());
            MemoryUtil.memPutLong(pc + 8L, in.indicesAddr());
            MemoryUtil.memPutLong(pc + 16L, in.boundsAddr());
            MemoryUtil.memPutInt(pc + 24L, baseDraw);
            VK10.nvkCmdPushConstants(cmd, pipeline.layout().pipelineLayout(),
                    EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT | EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT,
                    0, VkMeshVisualPipelines.PUSH_BYTES, pc);
        }
    }

    // The run's draws the selected pipeline generation and the frame's cull cover.
    private void drawCovered(VkCommandBuffer cmd, VkMeshPipeline pipeline, MeshVisualInputs in, MeshDrawRun run,
                             ProgramGeneration generation) {
        ProgramGeneration coverage = generation.culledBy(cullTypes());
        if (coverage.covers(run.required())) {
            drawMeshTasksIndirect(cmd, pipeline, in, run.start(), run.end());
            return;
        }
        int start = run.start();
        for (int i = run.start(); i < run.end(); i++) {
            IndirectDraw draw = draw(i);
            if (coverage.covers(draw.required())) continue;
            ShaderWarmup.skipped(draw.material(), draw.instanceType());
            if (start < i) drawMeshTasksIndirect(cmd, pipeline, in, start, i);
            start = i + 1;
        }
        if (start < run.end()) drawMeshTasksIndirect(cmd, pipeline, in, start, run.end());
    }

    private static void drawMeshTasksIndirect(VkCommandBuffer cmd, VkMeshPipeline pipeline, MeshVisualInputs in,
                                              int start, int end) {
        pushMeshVisualConstants(cmd, pipeline, in, start);
        EXTMeshShader.vkCmdDrawMeshTasksIndirectEXT(cmd, in.commands().vkBuffer(),
                (long) start * VkMeshVisualPipelines.COMMAND_STRIDE, end - start, VkMeshVisualPipelines.COMMAND_STRIDE);
    }

    private VkMeshVisualPipelines meshVisualPipelines() {
        return programs.meshVisual();
    }

    @Override
    boolean wantsMeshletBounds() {
        return true;
    }

    @Override
    boolean ordersSortedBlocks() {
        return false;
    }

    @Override
    int meshVisualDstStageBits() {
        return EXTMeshShader.VK_PIPELINE_STAGE_TASK_SHADER_BIT_EXT | EXTMeshShader.VK_PIPELINE_STAGE_MESH_SHADER_BIT_EXT;
    }

    @Override
    void emitMeshVisualCommands(VkCommandBuffer cmd) {
        FrameSet fs = frame();
        if (fs.meshVisualModelView == null) {
            fs.meshVisualModelView = new VkBuffer(VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
                    MeshVisualShaders.FRAME_UBO_BYTES);
        }
        long framePtr = fs.meshVisualModelView.mappedAddress();
        renderModelView.getToAddress(framePtr);
        MemoryUtil.memPutFloat(framePtr + 64L, (float) ((double) (System.nanoTime() / 1000000L) / 1000.0));
        MemoryUtil.memPutFloat(framePtr + 68L, Minecraft.getInstance().options.glintSpeed()
                                                                              .get()
                                                                              .floatValue());
        MemoryUtil.memPutFloat(framePtr + 72L, Minecraft.getInstance().options.glintStrength()
                                                                              .get()
                                                                              .floatValue());
        MemoryUtil.memPutFloat(framePtr + 76L, FrameUniforms.partialTick());
        MemoryUtil.memPutFloat(framePtr + 80L, FrameUniforms.renderTicks());
        MemoryUtil.memPutFloat(framePtr + 84L, FrameUniforms.renderSeconds());
        MemoryUtil.memPutInt(framePtr + 88L, FrameUniforms.gameMillis());

        int n = frameDrawCount;
        if (n == 0) {
            return;
        }
        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT);
        VkComputePipeline pipeline = meshVisualPipelines().builderPipeline();
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.handle());
        VkContext.pushLabel(cmd, "flywheel:vk/mesh_visual_emit");
        long bytes = (long) n * VkMeshVisualPipelines.COMMAND_STRIDE;
        if (fs.meshTaskCommands == null) {
            fs.meshTaskCommands = new VkBuffer(
                    VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT, bytes);
        } else {
            fs.meshTaskCommands.ensureCapacity(bytes);
        }
        writer.storage(4, fs.draw).storage(15, fs.meshTaskCommands);
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.layout());
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long pc = stack.nmalloc(Integer.BYTES);
            MemoryUtil.memPutInt(pc, n);
            VK10.nvkCmdPushConstants(cmd, pipeline.layout().pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT,
                    0, Integer.BYTES, pc);
        }
        VK10.vkCmdDispatch(cmd, Mth.positiveCeilDiv(n, 64), 1, 1);
        VkContext.popLabel(cmd);
    }

    @Nullable
    private MeshVisualInputs meshVisualInputs() {
        FrameSet fs = frame();
        VkBuffer cmds = fs.meshTaskCommands;
        GpuBuffer poolVerts = meshPool.vertexBuffer();
        GpuBuffer poolIndices = meshPool.indexBuffer();
        VkBuffer mvUbo = fs.meshVisualModelView;
        if (cmds == null || poolVerts == null || poolIndices == null || mvUbo == null) {
            return null;
        }
        GpuBuffer bounds = meshPool.meshletBounds();
        return new MeshVisualInputs(cmds,
                VkMeshVisualPipelines.deviceAddress(VkContext.buffer(poolVerts)),
                VkMeshVisualPipelines.deviceAddress(VkContext.buffer(poolIndices)),
                bounds == null ? 0L : VkMeshVisualPipelines.deviceAddress(VkContext.buffer(bounds)),
                mvUbo);
    }

    private void writeMeshVisualCommon(FrameSet fs, VkDescriptorLayout layout, MeshVisualInputs in,
                                       long pyramidSampler) {
        writeHeap(layout, BufferBindings.HEAP_DRAW);
        writer.storage(1, objectStorage.objectBuffer())
              .storage(2, fs.indexTable)
              .storage(4, fs.draw)
              .storage(7, fs.matrices)
              .sampler(23, cullPyramidView, pyramidSampler)
              .uniform(8, fs.frameUbo)
              .uniform(9, in.modelViewUbo());
    }

    @Override
    void drawSolid(VkCommandBuffer cmd, GpuBufferSlice projection, GpuBufferSlice dynamicTransforms,
                   GpuBufferSlice fog, GpuBufferSlice lights, GpuBuffer globals, GpuBufferSlice renderOriginSlice,
                   TextureManager textureManager, long overlayView, long overlaySampler, long lightmapView,
                   int colorFormat, #if MC >= 26.4 VkGraphicsPipeline.Subpass target, #endif boolean pass2) {
        if (pass2) {
            super.drawSolid(cmd, projection, dynamicTransforms, fog, lights, globals, renderOriginSlice,
                    textureManager, overlayView, overlaySampler, lightmapView, colorFormat,
                    #if MC >= 26.4 target, #endif true);
            return;
        }
        if (meshMultiDraws.isEmpty()) {
            return;
        }
        MeshVisualInputs in = meshVisualInputs();
        if (in == null) {
            return;
        }
        FrameSet fs = frame();
        long pyramidSampler = VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));

        boolean bindless = VkPrograms.bindlessTexturesEnabled();
        materialState.begin();
        VkDescriptorLayout bound = null;

        for (MeshDrawRun multiDraw : meshMultiDraws) {
            Material material = multiDraw.material();
            var selection = meshVisualPipelines().solidPipeline(multiDraw.type(), material, multiDraw.embedded(),
                    colorFormat, programs.depthFormat());
            if (selection == null) {
                skipped(multiDraw.start(), multiDraw.end());
                continue;
            }
            VkMeshPipeline pipeline = selection.pipeline();
            long handle = pipeline.variant(#if MC >= 26.4 target #else null #endif, DepthState.draw(material));
            if (materialState.rebind(handle)) VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
            materialState.draw(cmd, material);
            if (!VkDescriptorWriter.reuseBindless(cmd, bound, pipeline.layout())) {
                if (!bindless) {
                    writeAtlasTrio(textureManager, material.texture(), VkContext.sampler(MaterialSamplers.get(material)),
                            overlayView, overlaySampler, lightmapView);
                }
                writeMeshVisualCommon(fs, pipeline.layout(), in, pyramidSampler);
                writeLight(fs);
                writer.uniform(16, projection)
                      .uniform(17, dynamicTransforms)
                      .uniform(18, fog)
                      .uniform(19, lights)
                      .uniform(22, renderOriginSlice);
                bound = pipeline.layout();
                writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, bound);
            }
            drawCovered(cmd, pipeline, in, multiDraw, selection.generation());
        }
    }

    @Override
    void drawOitProducerGeometry(VkCommandBuffer cmd, OitMode mode, VkOitRenderer.OitFrame f, boolean folded,
                                 boolean additive) {
        List<MeshDrawRun> draws = additive ? meshOitAdditiveMultiDraws : meshOitMultiDraws;
        if (draws.isEmpty()) {
            return;
        }
        MeshVisualInputs in = meshVisualInputs();
        if (in == null) {
            return;
        }
        FrameSet fs = frame();
        long pyramidSampler = VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
        boolean needsColor = mode != OitMode.DEPTH_RANGE;
        boolean bindless = VkPrograms.bindlessTexturesEnabled();
        materialState.begin();
        VkDescriptorLayout bound = null;

        for (MeshDrawRun multiDraw : draws) {
            var selection = meshVisualPipelines().oitPipeline(multiDraw.type(), multiDraw.material(),
                    multiDraw.embedded(), mode, programs.depthFormat(), folded);
            if (selection == null) {
                skipped(multiDraw.start(), multiDraw.end());
                continue;
            }
            VkMeshPipeline pipeline = selection.pipeline();
            long handle = oitPipeline(pipeline, DepthState.undepthed(multiDraw.material()));
            if (materialState.rebind(handle)) VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
            materialState.producer(cmd, multiDraw.material());
            if (!VkDescriptorWriter.reuseBindless(cmd, bound, pipeline.layout())) {
                writeMeshVisualCommon(fs, pipeline.layout(), in, pyramidSampler);
                writer.uniform(16, f.projection()).uniform(17, f.dynamicTransforms()).uniform(22, f.renderOriginSlice());
                if (needsColor) {
                    Material material = multiDraw.material();
                    if (!bindless) {
                        writeAtlasTrio(f.textureManager(), material.texture(),
                                VkContext.sampler(MaterialSamplers.get(material)),
                                f.overlayView(), f.overlaySampler(), f.lightmapView());
                        #if MC < 26.4
                        writer.sampler(15, f.blueNoiseView(), f.blueNoiseSampler());
                        #endif
                    }
                    writeLight(fs);
                    writer.uniform(18, f.fog()).uniform(19, f.lights());
                    #if MC >= 26.4
                    VkNativeOitPass.writeInputs(writer, mode);
                    #else
                    VkWaveletOitChain.writeOitReads(writer, f, mode, folded);
                    #endif
                }
                bound = pipeline.layout();
                writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, bound);
            }
            drawCovered(cmd, pipeline, in, multiDraw, selection.generation());
        }
    }

    @Override
    void drawMlabProducerGeometry(OitInsertMode oitMode, VkCommandBuffer cmd, VkOitRenderer.OitFrame f,
                                  VkMlabBuffers mlab) {
        drawMlabGeometry(oitMode, cmd, f, mlab, meshOitMultiDraws #if MC < 26.3 , null #endif);
    }

    @Override
    void drawMlabEmissionGeometry(OitInsertMode oitMode, VkCommandBuffer cmd, VkOitRenderer.OitFrame f,
                                  VkMlabBuffers mlab, Runnable reads) {
        drawMlabGeometry(oitMode, cmd, f, mlab, meshOitAdditiveMultiDraws #if MC < 26.3 , reads #endif);
    }

    private void drawMlabGeometry(OitInsertMode oitMode, VkCommandBuffer cmd, VkOitRenderer.OitFrame f,
                                  VkMlabBuffers mlab, List<MeshDrawRun> draws
                                  #if MC < 26.3 , @Nullable Runnable layers #endif) {
        if (draws.isEmpty()) {
            return;
        }
        MeshVisualInputs in = meshVisualInputs();
        if (in == null) {
            return;
        }
        FrameSet fs = frame();
        long pyramidSampler = VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
        boolean bindless = VkPrograms.bindlessTexturesEnabled();
        materialState.begin();
        VkDescriptorLayout bound = null;

        for (MeshDrawRun multiDraw : draws) {
            var selection = meshVisualPipelines().mlabPipeline(multiDraw.type(), multiDraw.material(),
                    multiDraw.embedded(), oitMode, programs.depthFormat());
            if (selection == null) {
                skipped(multiDraw.start(), multiDraw.end());
                continue;
            }
            VkMeshPipeline pipeline = selection.pipeline();
            long handle = oitPipeline(pipeline, DepthState.undepthed(multiDraw.material()));
            if (materialState.rebind(handle)) VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
            materialState.producer(cmd, multiDraw.material());
            if (!VkDescriptorWriter.reuseBindless(cmd, bound, pipeline.layout())) {
                writeMeshVisualCommon(fs, pipeline.layout(), in, pyramidSampler);
                writer.uniform(16, f.projection()).uniform(17, f.dynamicTransforms());
                Material material = multiDraw.material();
                if (!bindless) {
                    writeAtlasTrio(f.textureManager(), material.texture(),
                            VkContext.sampler(MaterialSamplers.get(material)),
                            f.overlayView(), f.overlaySampler(), f.lightmapView());
                }
                writeLight(fs);
                writer.uniform(18, f.fog()).uniform(19, f.lights()).uniform(22, f.renderOriginSlice());
                mlab.bind(writer);
                #if MC < 26.3
                if (layers != null) layers.run();
                #endif
                bound = pipeline.layout();
                writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, bound);
            }
            drawCovered(cmd, pipeline, in, multiDraw, selection.generation());
        }
    }

    @Override
    boolean drawMeshCrumbling(VkCommandBuffer cmd, CrumblingFrame cf, InstanceType<?> instanceType, IndirectDraw draw,
                              int objectSlot, SimpleMaterial.Builder crumblingMaterial, long crackView) {
        FrameSet fs = cf.fs();
        if (fs.meshVisualModelView == null) {
            return false;
        }
        var mesh = draw.mesh();
        int triCount = mesh.indexCount() / 3;
        if (triCount == 0) {
            return true;
        }
        VkMeshPipeline pipeline = meshVisualPipelines().crumblingPipeline(instanceType, cf.colorFormat(),
                programs.depthFormat());
        if (pipeline == null) {
            ShaderWarmup.skipped(draw.material(), instanceType);
            return true;
        }
        long handle = pipeline.variant(#if MC >= 26.4 cf.target() #else null #endif,
                DepthState.undepthed(crumblingMaterial));
        if (materialState.rebind(handle)) VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
        materialState.crumbling(cmd, crumblingMaterial);

        Material material = draw.material();
        writer.storage(1, cf.objectBuffer());
        writeHeap(pipeline.layout(), BufferBindings.HEAP_DRAW);
        writeLight(fs);
        writeAtlasTrio(cf.tm(), material.texture(), VkContext.sampler(MaterialSamplers.get(material)),
                cf.overlayView(), cf.loSampler(), cf.lightmapView());
        writer.sampler(13, crackView, cf.crackSampler())
              .uniform(9, fs.meshVisualModelView)
              .uniform(16, cf.projection())
              .uniform(17, cf.dynamicTransforms())
              .uniform(18, cf.fog())
              .uniform(19, cf.lights())
              .uniform(22, cf.renderOriginSlice());
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout());

        try (MemoryStack stack = MemoryStack.stackPush()) {
            long pc = stack.nmalloc(VkMeshVisualPipelines.PUSH_BYTES);
            MemoryUtil.memPutLong(pc, VkMeshVisualPipelines.deviceAddress(cf.vertexVk()));
            MemoryUtil.memPutLong(pc + 8L, VkMeshVisualPipelines.deviceAddress(cf.indexVk()));
            MemoryUtil.memPutLong(pc + 16L, 0L);
            MemoryUtil.memPutInt(pc + 24L, 0);
            MemoryUtil.memPutInt(pc + 28L, objectSlot);
            MemoryUtil.memPutInt(pc + 32L, mesh.firstIndex());
            MemoryUtil.memPutInt(pc + 36L, mesh.baseVertex());
            MemoryUtil.memPutInt(pc + 40L, triCount);
            MemoryUtil.memPutInt(pc + 44L, MaterialEncoder.packProperties(crumblingMaterial));
            VK10.nvkCmdPushConstants(cmd, pipeline.layout().pipelineLayout(),
                    EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT, 0, VkMeshVisualPipelines.PUSH_BYTES, pc);
        }
        EXTMeshShader.vkCmdDrawMeshTasksEXT(cmd, (triCount + 63) / 64, 1, 1);
        return true;
    }

    private record MeshVisualInputs(VkBuffer commands, long vertsAddr, long indicesAddr, long boundsAddr,
                                    VkBuffer modelViewUbo) {
    }
}
