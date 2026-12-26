package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import dev.engine_room.flywheel.backend.compile.FarLayerProducerShaders;
import dev.engine_room.flywheel.backend.compile.NativeLayerSource;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.VkFarPipelines;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.engine.indirect.RawOitTarget;
import dev.engine_room.flywheel.backend.engine.indirect.VkRawOitPass;
import dev.engine_room.flywheel.backend.vk.VkCmd;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.buffer.VkUniformRing;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import dev.engine_room.flywheel.backend.vk.shader.VkUniformBlock;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkRenderingAttachmentInfo;
import org.lwjgl.vulkan.VkRenderingInfo;

import java.util.Objects;

/**
 * A LoD host's water on Vulkan: its captured translucent draws ({@link NativeLayerDraws}) into the
 * {@link NativeWaterLayer} once per frame with its own pipeline as {@link NativeLayerSource} rebuilds it, then the
 * layer into each occluding {@link VkRawOitPass} window as one producer. Render thread.
 */
public final class VkNativeWater {
    private static final int WATER_COLOR = 30 + VkShaderTransform.FAR_SAMPLER_BASE;
    private static final int WATER_DEPTH = 31 + VkShaderTransform.FAR_SAMPLER_BASE;
    private static final int LAYER_STAGES = VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
            | VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
    private static final int LAYER_WRITES = VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
            | VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
    private final VkDescriptorWriter writer = new VkDescriptorWriter();
    private final VkUniformRing uniforms = new VkUniformRing();

    /**
     * Requests {@code source}'s layer pipeline over a {@code depthFormat} depth; whether it is built.
     */
    public static boolean layerReady(NativeLayerSource source, int depthFormat) {
        return VkPrograms.get().farPipelines().nativeLayer(source, depthFormat) != null;
    }

    /**
     * Requests the layer's producers for a LoD host's windows of {@code mode} over a {@code depthFormat} depth;
     * whether all are built.
     */
    public static boolean ready(@Nullable OitInsertMode mode, int depthFormat) {
        return VkPrograms.get().farPipelines().waterProducers(new FarLayerProducerShaders.Output(mode, false),
                route(mode), depthFormat) != null;
    }

    // The windows of a LoD host's chain, which never has a native replay to fold.
    private static VkRawOitPass.Route route(@Nullable OitInsertMode mode) {
        if (mode != null) return VkRawOitPass.Route.INSERT;
        #if MC >= 26.4
        return VkRawOitPass.Route.FOLDED;
        #else
        return VkPrograms.get().localRead() ? VkRawOitPass.Route.FOLDED : VkRawOitPass.Route.SEPARATE;
        #endif
    }

    /**
     * Starts {@code layer} over {@code target} and draws {@code draws} into it.
     */
    public void drawLayer(NativeLayerDraws draws, NativeWaterLayer layer, RawOitTarget target) {
        layer.begin(target);
        var source = draws.source();
        var depth = layer.depth();
        var built = Objects.requireNonNull(VkPrograms.get().farPipelines().nativeLayer(source,
                VkContext.colorFormat(depth)), "Native water layer drawn before its pipeline was ready");
        int width = depth.getWidth(0), height = depth.getHeight(0);
        var cmd = VkContext.beginCommands();
        try (var stack = MemoryStack.stackPush()) {
            var colors = VkRenderingAttachmentInfo.calloc(1, stack);
            colors.get(0).sType$Default().imageView(VkContext.imageView(layer.color()))
                  .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL).loadOp(VK10.VK_ATTACHMENT_LOAD_OP_LOAD)
                  .storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE);
            var rendering = VkRenderingInfo.calloc(stack).sType$Default().layerCount(1).pColorAttachments(colors);
            rendering.renderArea().extent().set(width, height);
            VkContext.attachDepth(stack, rendering, depth);
            KHRDynamicRendering.vkCmdBeginRenderingKHR(cmd, rendering);
        }
        VkCmd.setViewportScissor(cmd, width, height);
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, built.pipeline().variant(null, null));
        for (var draw : draws.draws()) {
            for (var resource : source.bindings().entrySet()) {
                Integer type = built.bindings().get(resource.getValue());
                if (type == null) continue;
                if (type == VkDescriptorLayout.TYPE_UNIFORM_BUFFER) {
                    var buffer = Objects.requireNonNull(draw.uniforms().get(resource.getKey()), resource.getKey());
                    writer.uniform(resource.getValue(), VkContext.buffer(buffer), 0L, buffer.size());
                } else {
                    var texture = Objects.requireNonNull(draw.textures().get(resource.getKey()), resource.getKey());
                    writer.sampler(resource.getValue(), VkContext.imageView(texture.view()),
                            VkContext.sampler(texture.sampler()));
                }
            }
            writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, built.pipeline().layout());
            VkCmd.bindVertexBuffer(cmd, VkContext.buffer(draw.vertices()));
            VK10.vkCmdBindIndexBuffer(cmd, VkContext.buffer(draw.indices()), 0L, VK10.VK_INDEX_TYPE_UINT32);
            VK10.vkCmdDrawIndexed(cmd, draw.indexCount(), 1, 0, 0, 0);
        }
        KHRDynamicRendering.vkCmdEndRenderingKHR(cmd);
        VkCmd.publish(cmd, LAYER_STAGES, LAYER_WRITES);
        VkContext.submitCommands(cmd);
    }

    /**
     * Draws {@code layer} into {@code pass}, an occluding window.
     */
    public void draw(NativeWaterLayer layer, VkRawOitPass pass) {
        var output = new FarLayerProducerShaders.Output(pass.insert(), false);
        var producers = Objects.requireNonNull(VkPrograms.get().farPipelines().waterProducers(output, pass.route(),
                pass.depthFormat()), "Native water producers drawn before they were ready");
        var built = producers.stage(output.stage(pass.wavelet()));
        var cmd = pass.cmd();
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                built.pipeline().variant(pass.subpass(), null));
        var fragment = uniforms.allocate(Math.max(built.fragment().size(), 16));
        fill(built.fragment(), fragment.address(), pass);
        long nearest = VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
        var storage = pass.storage();
        for (var declared : built.bindings().entrySet()) {
            int binding = declared.getKey();
            switch (binding) {
                case WATER_COLOR -> writer.sampler(binding, VkContext.imageView(layer.color()), nearest);
                case WATER_DEPTH -> writer.sampler(binding, VkContext.imageView(layer.depth()), nearest);
                case 26 -> {
                    if (declared.getValue() == VkDescriptorLayout.TYPE_UNIFORM_BUFFER) {
                        writer.uniform(binding, storage.ubo().vkBuffer(), 0L, storage.ubo().sizeBytes());
                    }
                }
                case 24 + VkShaderTransform.FAR_SSBO_OFFSET -> writer.storage(binding, storage.buf24());
                case 25 + VkShaderTransform.FAR_SSBO_OFFSET -> writer.storage(binding, storage.buf25());
                case 27 + VkShaderTransform.FAR_SSBO_OFFSET -> writer.storage(binding, storage.counter());
                case VkFarPipelines.FRAGMENT_PARAMETERS -> writer.uniform(binding, fragment.buffer(),
                        fragment.offset(), fragment.size());
                default -> {
                }
            }
        }
        pass.reads().accept(writer);
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, built.pipeline().layout());
        VK10.vkCmdDraw(cmd, 3, 1, 0, 0);
    }

    // The window's view, as GL sets it by name.
    private static void fill(VkUniformBlock block, long address, VkRawOitPass pass) {
        var target = pass.target();
        block.putMat4(address, "_flw_rawInverseProjection", new Matrix4f(target.projection()).invert());
        block.putFloats(address, "_flw_rawSize", target.width(), target.height());
        block.putInt(address, "_flw_rawZeroToOne", target.zeroToOne() ? 1 : 0);
        block.putInt(address, "_flw_rawReverseZ", target.reverseZ() ? 1 : 0);
    }

    public void delete() {
        uniforms.delete();
    }
}
