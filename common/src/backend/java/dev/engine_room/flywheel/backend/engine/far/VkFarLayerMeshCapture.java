package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.textures.FilterMode;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.compile.ProgramGeneration;
import dev.engine_room.flywheel.backend.compile.VkAsyncBuilds;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.engine.MaterialEncoder;
import dev.engine_room.flywheel.backend.engine.MaterialSamplers;
import dev.engine_room.flywheel.backend.vk.VkCmd;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkComputePipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderCompiler;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;

import java.util.List;
import java.util.function.Consumer;

/**
 * Vulkan implementation of the mesh capture service: per window, a kernel cuts the batch's command to its primitive
 * and instance window, then {@link VkFarLayerCapture}'s attachment-free rendering records the hits. Render thread,
 * outside any pass.
 */
final class VkFarLayerMeshCapture extends FarLayerMeshCapture {
    private static final int DRAW_BYTES = 48;
    private final VkAsyncBuilds.Build<VkComputePipeline> slice = VkAsyncBuilds.request(() -> {
        var layout = new VkDescriptorLayout(List.of(storage(0), storage(3)), 5 * Integer.BYTES,
                VkDescriptorLayout.STAGE_COMPUTE);
        return new VkComputePipeline(layout, VkShaderCompiler.compileModule("far_mesh_window", "#version 450\n"
                + SLICE_BUFFERS + """
                layout(push_constant) uniform Slice {
                    uint sourceWord;
                    uint firstPrimitive;
                    uint primitiveCount;
                    uint firstInstance;
                    uint instanceCount;
                };
                """ + SLICE, VkShaderCompiler.KIND_COMPUTE));
    }, VkComputePipeline::delete);
    private final VkServiceBuffer window = new VkServiceBuffer();
    private final VkDescriptorWriter writer = new VkDescriptorWriter();
    private final VkGraphicsPipeline.MaterialState materialState = new VkGraphicsPipeline.MaterialState();

    VkFarLayerMeshCapture() {
        window.ensure(WINDOW_BYTES);
    }

    private static VkDescriptorLayout.Binding storage(int binding) {
        return new VkDescriptorLayout.Binding(binding, VkDescriptorLayout.TYPE_STORAGE_BUFFER,
                VkDescriptorLayout.STAGE_COMPUTE);
    }

    @Override
    public boolean drawReady() {
        return slice.result() != null;
    }

    @Override
    public boolean ready(FarStore store) {
        boolean sliceReady = drawReady();
        var pipelines = VkPrograms.get().farPipelines();
        var smoothness = BackendConfig.INSTANCE.lightSmoothness();
        boolean meshesReady = store.prepareTranslucentMaterials(material -> {
            var capture = pipelines.irisMeshCapture(material, smoothness);
            return capture != null && capture.generation().covers(ProgramGeneration.current());
        });
        return sliceReady && meshesReady;
    }

    @Override
    void drawBatch(FarStore store, FarLayerView view, FarStore.MeshBatch batch, FarLayerCapture capture,
                   Consumer<FarLayerCapture.Window> shade) {
        if (batch.primitiveCount() == 0 || batch.maximumInstances() == 0) return;
        var material = batch.material();
        var group = VkPrograms.get().farPipelines().irisMeshCapture(material, BackendConfig.INSTANCE.lightSmoothness());
        if (group == null || !group.generation().covers(batch.required())) return;
        var built = group.stage(0);
        var windows = (VkFarLayerCapture) capture;
        var gpu = (VkFarGpu) store.gpu();
        int maximumRecords = FarLayerCapture.maximumRecords(store);
        int desiredPixels = (int) Math.min((long) batch.width() * batch.height(), maximumRecords);
        int sourceBudget = Math.max(1, maximumRecords / desiredPixels);
        int instanceWindow = Math.min(batch.maximumInstances(), sourceBudget);
        int primitiveWindow = Math.min(batch.primitiveCount(), Math.max(1, sourceBudget / instanceWindow));
        int pixelWindow = maximumRecords / (instanceWindow * primitiveWindow);
        int width = Math.min(batch.width(), pixelWindow);
        int height = Math.min(batch.height(), pixelWindow / width);
        long handle = built.pipeline().variant(null, VkGraphicsPipeline.DepthState.undepthed(material));
        int flags = FarStore.layerFlags(material);
        for (int firstInstance = 0; firstInstance < batch.maximumInstances(); firstInstance += instanceWindow) {
            int instances = Math.min(instanceWindow, batch.maximumInstances() - firstInstance);
            for (int firstPrimitive = 0; firstPrimitive < batch.primitiveCount(); firstPrimitive += primitiveWindow) {
                int primitives = Math.min(primitiveWindow, batch.primitiveCount() - firstPrimitive);
                window(batch, firstPrimitive, primitives, firstInstance, instances);
                int sourcePrimitive = firstPrimitive;
                VkFarLayerCapture.Parameters parameters = (block, address) -> {
                    block.putInt(address, "_flw_farIrisWidth", view.width());
                    block.putInt(address, "_flw_farIrisSourcePrimitive", sourcePrimitive);
                    block.putInt(address, "_flw_farIrisFirstPrimitive", 0);
                    block.putInt(address, "_flw_farIrisPrimitiveCount", primitives);
                    block.putInt(address, "_flw_farIrisMeshPrimitiveCount", primitives);
                    block.putInt(address, "_flw_farIrisFlags", flags);
                };
                for (int y = batch.y(); y < batch.y() + batch.height(); y += height) {
                    int rows = Math.min(height, batch.y() + batch.height() - y);
                    for (int x = batch.x(); x < batch.x() + batch.width(); x += width) {
                        int columns = Math.min(width, batch.x() + batch.width() - x);
                        int maximumHits = columns * rows * primitives * instances;
                        var cmd = windows.begin(view, x, y, columns, rows, maximumHits);
                        materialState.begin();
                        materialState.rebind(handle);
                        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
                        materialState.producer(cmd, material);
                        windows.bind(cmd, built, view, parameters, (binding, bound) -> bindBatch(store, batch,
                                binding, bound), gpu);
                        VK10.vkCmdBindIndexBuffer(cmd, VkContext.buffer(batch.indexBuffer()), 0L,
                                VK10.VK_INDEX_TYPE_UINT32);
                        VkCmd.bindVertexBuffer(cmd, VkContext.buffer(batch.vertexBuffer()));
                        VK10.vkCmdDrawIndexedIndirect(cmd, window.vk(), 0, 1, DRAW_BYTES);
                        shade.accept(new FarLayerCapture.Window(windows.finish(cmd), maximumHits, view));
                    }
                }
            }
        }
    }

    // The batch's original mesh, row and part inputs and its material's samplers and blocks, as the producers bind them.
    private static boolean bindBatch(FarStore store, FarStore.MeshBatch batch, int binding, VkDescriptorWriter writer) {
        var material = batch.material();
        var mc = Minecraft.getInstance();
        long lightSampler = VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
        var uniforms = store.renderPassUniforms();
        switch (binding) {
            case 1 -> storage(writer, binding, batch.objectBuffer());
            case 2 -> storage(writer, binding, batch.indexBufferTable());
            case 4 -> storage(writer, binding, batch.drawBuffer());
            case 15 + VkShaderTransform.FAR_SSBO_OFFSET -> storage(writer, binding, batch.partBuffer());
            case 5, 6 -> writer.storage(binding, VkFarGpu.vkBuffer(store.noLightBuffer()), 0,
                    store.noLightBuffer().capacity());
            case 10 -> writer.sampler(binding, VkContext.imageView(mc.getTextureManager().getTexture(material.texture())
                                                                          .getTextureView()),
                    VkContext.sampler(MaterialSamplers.get(material)));
            case 11 -> writer.sampler(binding, VkContext.imageView(mc.gameRenderer.overlayTexture().getTextureView()),
                    lightSampler);
            case 12 -> writer.sampler(binding, VkContext.imageView(mc.gameRenderer.lightmap()), lightSampler);
            case 16, 17, 18, 19 -> writer.uniform(binding, store.frameBlock(binding - 16));
            case 20 -> writer.uniform(binding, RenderSystem.getGlobalSettingsUniform());
            case 21 -> writer.uniform(binding, uniforms.material(MaterialEncoder.packProperties(material)));
            case 22 -> writer.uniform(binding, uniforms.renderOriginSlice());
            case 23 -> writer.uniform(binding, uniforms.embedDraw((int) (batch.commandOffset() / DRAW_BYTES)));
            case VkShaderTransform.FAR_UBO -> writer.uniform(binding, VkFarGpu.vkBuffer(store.farBuffer()), 0,
                    store.farBuffer().capacity());
            default -> {
                return false;
            }
        }
        return true;
    }

    private static void storage(VkDescriptorWriter writer, int binding, GpuBuffer buffer) {
        writer.storage(binding, VkContext.buffer(buffer), 0, buffer.size());
    }

    // The batch's source command cut to the window, for the window's indirect draw.
    private void window(FarStore.MeshBatch batch, int firstPrimitive, int primitives, int firstInstance,
                        int instances) {
        var kernel = slice.result();
        var source = batch.commandBuffer();
        var cmd = VkContext.beginCommands();
        // The previous window's draw read this command.
        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_MEMORY_WRITE_BIT | VK10.VK_ACCESS_MEMORY_READ_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, kernel.handle());
        writer.storage(0, VkContext.buffer(source), 0, source.size()).storage(3, window.vk(), 0, WINDOW_BYTES)
              .flush(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, kernel.layout());
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var constants = stack.mallocInt(5);
            constants.put(0, (int) (batch.commandOffset() / Integer.BYTES));
            constants.put(1, firstPrimitive);
            constants.put(2, primitives);
            constants.put(3, firstInstance);
            constants.put(4, instances);
            VK10.vkCmdPushConstants(cmd, kernel.layout().pipelineLayout(), VkDescriptorLayout.STAGE_COMPUTE, 0,
                    constants);
        }
        VK10.vkCmdDispatch(cmd, 1, 1, 1);
        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
        VkContext.submitCommands(cmd);
    }

    @Override
    public void close() {
        VkAsyncBuilds.TRACKER.release(slice);
        window.delete();
    }
}
