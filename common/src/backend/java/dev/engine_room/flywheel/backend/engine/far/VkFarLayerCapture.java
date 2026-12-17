package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.engine_room.flywheel.backend.compile.VkFarPipelines;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.vk.VkCmd;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.buffer.VkUniformRing;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import dev.engine_room.flywheel.backend.vk.shader.VkUniformBlock;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderingInfo;


/**
 * Vulkan implementation of the capture service: each window is attachment-free dynamic rendering in Minecraft's
 * command stream, between the far device's work and the host pass that shades its hits. Render thread, outside any
 * pass.
 */
final class VkFarLayerCapture extends FarLayerCapture {
    private static final int HITS_BINDING = 13 + VkShaderTransform.FAR_SSBO_OFFSET;
    private static final int FRAGMENT_STAGES = VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT
            | VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
    private static final int SHADER_ACCESS = VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT;
    private final VkServiceBuffer hits = new VkServiceBuffer();
    private final VkDescriptorWriter writer = new VkDescriptorWriter();
    private final VkUniformRing uniforms = new VkUniformRing();

    @Override
    public boolean ready() {
        return VkPrograms.get().farPipelines().layerCapture() != null;
    }

    @Override
    GpuBuffer capture(FarStore store, FarLayerView view, int partSlot, int x, int y, int width, int height,
                      int firstSurface, int surfaceCount, int maximumHits, int classes) {
        var built = VkPrograms.get().farPipelines().layerCapture();
        var gpu = (VkFarGpu) store.gpu();
        store.layers().bind();
        gpu.storage(15, store.partBuffer());
        gpu.storage(12, store.tileBuffer());
        gpu.storage(5, store.levelBuffer());
        gpu.uniform(9, store.farBuffer());
        var cmd = begin(view, x, y, width, height, maximumHits);
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, built.pipeline().handle());
        var inverse = new Matrix4f(view.viewProjection()).invert();
        Parameters box = (block, address) -> {
            block.putInt(address, "_flw_farLayerSingle", 1);
            block.putInt(address, "_flw_farLayerPart", partSlot);
            block.putInt(address, "_flw_farIrisClasses", classes);
            block.putInt(address, "_flw_farIrisFirstSurface", firstSurface);
            block.putInt(address, "_flw_farIrisSurfaceCount", surfaceCount);
            block.putInt(address, "_flw_farIrisWidth", view.width());
            block.putFloats(address, "_flw_farIrisSize", view.width(), view.height());
            block.putInt(address, "_flw_farIrisReverseZ", view.reverseZ() ? 1 : 0);
            block.putMat4(address, "_flw_farIrisInverseViewProjection", inverse);
        };
        bind(cmd, built, view, box, (_, _) -> false, gpu);
        VK10.vkCmdDraw(cmd, 36, 1, 0, 0);
        return finish(cmd);
    }

    /**
     * Opens a window's attachment-free rendering over {@code view}, scissored to the window, its hits emptied.
     */
    VkCommandBuffer begin(FarLayerView view, int x, int y, int width, int height, int maximumHits) {
        hits.ensure(FarLayerPixels.HEADER_BYTES + (long) maximumHits * FarLayerPixels.HIT_BYTES);
        var cmd = VkContext.beginCommands();
        // The previous window's host reads of the hits, and the far work before.
        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT | FRAGMENT_STAGES,
                VK10.VK_ACCESS_MEMORY_WRITE_BIT | VK10.VK_ACCESS_MEMORY_READ_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT | SHADER_ACCESS);
        VK10.vkCmdFillBuffer(cmd, hits.vk(), 0, FarLayerPixels.HEADER_BYTES, 0);
        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, FRAGMENT_STAGES,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT, SHADER_ACCESS);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var rendering = VkRenderingInfo.calloc(stack).sType$Default().layerCount(1);
            rendering.renderArea().extent().set(view.width(), view.height());
            KHRDynamicRendering.vkCmdBeginRenderingKHR(cmd, rendering);
            VkCmd.setViewportScissor(cmd, view.width(), view.height());
            var scissor = VkRect2D.calloc(1, stack);
            scissor.offset().set(x, y);
            scissor.extent().set(width, height);
            VK10.vkCmdSetScissor(cmd, 0, scissor);
        }
        return cmd;
    }

    /**
     * Writes {@code built}'s declared bindings: the hits, the parameter blocks of {@code view} and
     * {@code parameters}, the draw's {@code own} bindings, and the rest from {@code gpu}'s table.
     */
    void bind(VkCommandBuffer cmd, VkFarPipelines.Built built, FarLayerView view, Parameters parameters,
              Binder own, VkFarGpu gpu) {
        var vertex = uniforms.allocate(Math.max(built.vertex().size(), 16));
        fill(built.vertex(), vertex.address(), view, parameters);
        var fragment = uniforms.allocate(Math.max(built.fragment().size(), 16));
        fill(built.fragment(), fragment.address(), view, parameters);
        for (var declared : built.bindings().entrySet()) {
            int binding = declared.getKey();
            if (binding == HITS_BINDING) {
                writer.storage(binding, hits.vk(), 0, hits.size());
            } else if (binding == VkFarPipelines.VERTEX_PARAMETERS) {
                writer.uniform(binding, vertex.buffer(), vertex.offset(), vertex.size());
            } else if (binding == VkFarPipelines.FRAGMENT_PARAMETERS) {
                writer.uniform(binding, fragment.buffer(), fragment.offset(), fragment.size());
            } else if (!own.write(binding, writer)) {
                gpu.writeBound(writer, binding, declared.getValue());
            }
        }
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, built.pipeline().layout());
    }

    // The layer view, as GL sets it by name.
    private static void fill(VkUniformBlock block, long address, FarLayerView view, Parameters parameters) {
        block.putMat4(address, "_flw_farLayerViewProjection", view.viewProjection());
        block.putInts(address, "_flw_farLayerRenderOrigin", view.renderOrigin().getX(), view.renderOrigin().getY(),
                view.renderOrigin().getZ());
        block.putFloats(address, "_flw_farLayerCamera", (float) (view.camera().x - view.renderOrigin().getX()),
                (float) (view.camera().y - view.renderOrigin().getY()),
                (float) (view.camera().z - view.renderOrigin().getZ()));
        block.putInt(address, "_flw_farLayerZeroToOne", view.zeroToOne() ? 1 : 0);
        boolean hardwareZeroToOne = view.hardwareZeroToOne();
        block.putFloats(address, "_flw_farLayerDepthTransform", view.zeroToOne() == hardwareZeroToOne ? 1.0f
                        : hardwareZeroToOne ? 0.5f : 2.0f,
                view.zeroToOne() == hardwareZeroToOne ? 0.0f : hardwareZeroToOne ? 0.5f : -1.0f);
        var matrix = view.viewProjection();
        block.putFloat(address, "_flw_farLayerPixelScale", (float) Math.sqrt(matrix.m01() * matrix.m01()
                + matrix.m11() * matrix.m11() + matrix.m21() * matrix.m21()) * view.height() * 0.5f);
        parameters.put(block, address);
    }

    /**
     * A draw's own parameter values, by name into one stage's block.
     */
    interface Parameters {
        void put(VkUniformBlock block, long address);
    }

    /**
     * A draw's own resource at {@code binding}; false: none.
     */
    interface Binder {
        boolean write(int binding, VkDescriptorWriter writer);
    }

    /**
     * Ends the window; its hit writes reach every later command.
     */
    GpuBuffer finish(VkCommandBuffer cmd) {
        KHRDynamicRendering.vkCmdEndRenderingKHR(cmd);
        VkCmd.publish(cmd, VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT);
        VkContext.submitCommands(cmd);
        return hits.gpuBuffer();
    }

    @Override
    FarGpu.Scope scope(FarStore store) {
        return store.gpu().hostScope();
    }

    @Override
    public void close() {
        hits.delete();
        uniforms.delete();
    }
}
