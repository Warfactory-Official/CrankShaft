package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.textures.FilterMode;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.material.Transparency;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.compile.FarLayerProducerShaders;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.ProgramGeneration;
import dev.engine_room.flywheel.backend.compile.VkFarPipelines;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.engine.MaterialEncoder;
import dev.engine_room.flywheel.backend.engine.MaterialSamplers;
import dev.engine_room.flywheel.backend.engine.indirect.VkRawOitPass;
import dev.engine_room.flywheel.backend.vk.VkCmd;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.buffer.VkUniformRing;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import dev.engine_room.flywheel.backend.vk.shader.VkUniformBlock;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;
import org.lwjgl.vulkan.VK10;

import java.util.EnumMap;

/**
 * Native shading of each retained hit on Vulkan, inside a chain's borrowed {@link VkRawOitPass} window: near-tier
 * translucent meshes and layered boxes, source-over layers in the occluding windows and emissive ones in the emission
 * window. Render thread.
 */
public final class VkFarLayerProducers {
    private static final int DRAW_BYTES = 48;
    private static final int DRAW_ARRAYS_BYTES = 16;
    private static final int SAMPLER_OPAQUE = 16 + VkShaderTransform.FAR_SAMPLER_BASE;
    private static final EnumMap<OitInsertMode, Window[]> INSERT_WINDOWS = new EnumMap<>(OitInsertMode.class);
    private static final Window[] FOLDED_WINDOWS = windows(null, true);
    #if MC < 26.4
    private static final Window[] SEPARATE_WINDOWS = windows(null, false);
    #endif
    private final VkDescriptorWriter writer = new VkDescriptorWriter();
    private final VkUniformRing uniforms = new VkUniformRing();
    private final VkGraphicsPipeline.MaterialState materialState = new VkGraphicsPipeline.MaterialState();
    private VkUniformRing.@Nullable Slice vertexParameters;
    private VkUniformRing.@Nullable Slice fragmentParameters;

    /**
     * Requests every producer the windows of {@code mode} take on this device; whether all are built.
     * {@code complete}: also every near-tier material's producers covering the current generation.
     */
    public boolean ready(FarStore store, @Nullable OitInsertMode mode, boolean complete) {
        var pipelines = VkPrograms.get().farPipelines();
        int depthFormat = VkContext.colorFormat(Minecraft.getInstance().gameRenderer.mainRenderTarget()
                                                         .getDepthTextureView());
        boolean ready = true;
        var windows = windows(mode);
        // The optional emission window is always last.
        int count = store.hasEmissiveLayers() ? windows.length : windows.length - 1;
        for (int i = 0; i < count; i++) {
            var window = windows[i];
            ready &= pipelines.boxProducers(window.output(), window.route(), depthFormat) != null;
        }
        var smoothness = BackendConfig.INSTANCE.lightSmoothness();
        boolean meshesReady = store.prepareTranslucentMaterials(material -> {
            boolean emissive = FarStore.layerClass(material) == FarStore.LayerClass.EMISSIVE;
            boolean covered = true;
            for (int i = 0; i < count; i++) {
                var window = windows[i];
                if (window.output().emission() != emissive) continue;
                var producers = pipelines.meshProducers(material, smoothness, window.output(), window.route(),
                        depthFormat);
                if (complete) covered &= producers != null && producers.generation().covers(ProgramGeneration.current());
            }
            return covered;
        });
        return ready && meshesReady;
    }

    private static Window[] windows(@Nullable OitInsertMode mode) {
        if (mode != null) return INSERT_WINDOWS.computeIfAbsent(mode, insert -> windows(insert, false));
        #if MC < 26.4
        if (!VkPrograms.get().localRead()) return SEPARATE_WINDOWS;
        #endif
        return FOLDED_WINDOWS;
    }

    // The windows a main chain of mode opens on this device.
    private static Window[] windows(@Nullable OitInsertMode mode, boolean folded) {
        var occluding = new FarLayerProducerShaders.Output(mode, false);
        var emissive = new FarLayerProducerShaders.Output(mode, true);
        if (mode != null) {
            return new Window[]{new Window(occluding, VkRawOitPass.Route.INSERT),
                    new Window(emissive, VkRawOitPass.Route.EMISSION)};
        }
        #if MC >= 26.4
        // 26.4: emission accumulates in the stage subpass.
        return new Window[]{new Window(occluding, VkRawOitPass.Route.FOLDED),
                new Window(emissive, VkRawOitPass.Route.FOLDED)};
        #else
        // The classic graph folds only foldable replays.
        var separate = new Window(occluding, VkRawOitPass.Route.SEPARATE);
        var emission = new Window(emissive, VkRawOitPass.Route.EMISSION);
        if (!folded) return new Window[]{separate, emission};
        return new Window[]{new Window(occluding, VkRawOitPass.Route.FOLDED), separate, emission};
        #endif
    }

    public void draw(FarStore store, FarLayerView view, VkRawOitPass pass, float radius, boolean main) {
        var gpu = (VkFarGpu) store.gpu();
        var pipelines = VkPrograms.get().farPipelines();
        var output = new FarLayerProducerShaders.Output(pass.insert(), pass.emission());
        int stage = output.stage(pass.wavelet());
        var cmd = pass.cmd();
        var smoothness = BackendConfig.INSTANCE.lightSmoothness();
        materialState.begin();
        store.forEachTranslucentMesh(batch -> {
            Material material = batch.material();
            if ((FarStore.layerClass(material) == FarStore.LayerClass.EMISSIVE) != pass.emission()) return;
            var producers = pipelines.meshProducers(material, smoothness, output, pass.route(), pass.depthFormat());
            if (producers == null || !producers.generation().covers(batch.required())) return;
            var built = producers.stage(stage);
            long handle = built.pipeline().variant(pass.subpass(), VkGraphicsPipeline.DepthState.undepthed(material));
            if (materialState.rebind(handle)) VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
            materialState.producer(cmd, material);
            writeParameters(built, view, pass, radius, main, material);
            pass.reads().accept(writer);
            var mc = Minecraft.getInstance();
            var uniforms = store.renderPassUniforms();
            long lightSampler = VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            for (var declared : built.bindings().entrySet()) {
                int binding = declared.getKey();
                switch (binding) {
                    case 1 -> storage(binding, batch.objectBuffer());
                    case 2 -> storage(binding, batch.indexBufferTable());
                    case 4 -> storage(binding, batch.drawBuffer());
                    case 15 + VkShaderTransform.FAR_SSBO_OFFSET -> storage(binding, batch.partBuffer());
                    case 5, 6 -> writer.storage(binding, VkFarGpu.vkBuffer(store.noLightBuffer()), 0,
                            store.noLightBuffer().capacity());
                    case 10 -> writer.sampler(binding, VkContext.imageView(mc.getTextureManager()
                                                                              .getTexture(material.texture())
                                                                              .getTextureView()),
                            VkContext.sampler(MaterialSamplers.get(material)));
                    case 11 -> writer.sampler(binding,
                            VkContext.imageView(mc.gameRenderer.overlayTexture().getTextureView()), lightSampler);
                    case 12 -> writer.sampler(binding, VkContext.imageView(mc.gameRenderer.lightmap()), lightSampler);
                    case 16, 17, 18, 19 -> writer.uniform(binding, store.frameBlock(binding - 16));
                    case 20 -> writer.uniform(binding, RenderSystem.getGlobalSettingsUniform());
                    case 21 -> writer.uniform(binding, uniforms.material(MaterialEncoder.packProperties(material)));
                    case 22 -> writer.uniform(binding, uniforms.renderOriginSlice());
                    case 23 -> writer.uniform(binding, uniforms.embedDraw((int) (batch.commandOffset() / DRAW_BYTES)));
                    case VkShaderTransform.FAR_UBO -> {
                        var far = store.farBuffer();
                        writer.uniform(binding, VkFarGpu.vkBuffer(far), 0, far.capacity());
                    }
                    default -> common(binding, declared.getValue(), pass, gpu);
                }
            }
            writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, built.pipeline().layout());
            VK10.vkCmdBindIndexBuffer(cmd, VkContext.buffer(batch.indexBuffer()), 0L, VK10.VK_INDEX_TYPE_UINT32);
            VkCmd.bindVertexBuffer(cmd, VkContext.buffer(batch.vertexBuffer()));
            VK10.vkCmdDrawIndexedIndirect(cmd, VkContext.buffer(batch.commandBuffer()), batch.commandOffset(),
                    batch.drawCount(), DRAW_BYTES);
        });
        var boxes = pipelines.boxProducers(output, pass.route(), pass.depthFormat());
        if (boxes == null || !store.layers().published()) return;
        var built = boxes.stage(stage);
        long handle = built.pipeline().variant(pass.subpass(), null);
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
        materialState.begin();
        store.layers().bind();
        gpu.storage(15, store.partBuffer());
        gpu.storage(12, store.tileBuffer());
        gpu.storage(5, store.levelBuffer());
        gpu.uniform(9, store.farBuffer());
        gpu.storage(11, store.impostorBuffer());
        writeParameters(built, view, pass, radius, main, null);
        pass.reads().accept(writer);
        for (var declared : built.bindings().entrySet()) {
            int binding = declared.getKey();
            switch (binding) {
                case 12 -> writer.sampler(binding,
                        VkContext.imageView(Minecraft.getInstance().gameRenderer.lightmap()),
                        VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR)));
                default -> common(binding, declared.getValue(), pass, gpu);
            }
        }
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, built.pipeline().layout());
        VK10.vkCmdDrawIndirect(cmd, VkFarGpu.vkBuffer(store.impostorCommandBuffer()), 0, 1, DRAW_ARRAYS_BYTES);
    }

    // Bindings every producer shares, the window's reads aside: its insert storage, the opaque snapshot, the parameter
    // blocks and the device's far resources.
    private void common(int binding, int type, VkRawOitPass pass, VkFarGpu gpu) {
        var storage = pass.storage();
        switch (binding) {
            case 14, 15, 24, 25, 27 -> {
            }
            case 26 -> {
                if (type == VkDescriptorLayout.TYPE_UNIFORM_BUFFER) {
                    writer.uniform(binding, storage.ubo().vkBuffer(), 0L, storage.ubo().sizeBytes());
                }
            }
            case 24 + VkShaderTransform.FAR_SSBO_OFFSET -> writer.storage(binding, storage.buf24());
            case 25 + VkShaderTransform.FAR_SSBO_OFFSET -> writer.storage(binding, storage.buf25());
            case 27 + VkShaderTransform.FAR_SSBO_OFFSET -> writer.storage(binding, storage.counter());
            case SAMPLER_OPAQUE -> writer.sampler(binding, pass.opaqueView(), pass.opaqueSampler());
            case VkFarPipelines.VERTEX_PARAMETERS -> writer.uniform(binding, vertexParameters.buffer(),
                    vertexParameters.offset(), vertexParameters.size());
            case VkFarPipelines.FRAGMENT_PARAMETERS -> writer.uniform(binding, fragmentParameters.buffer(),
                    fragmentParameters.offset(), fragmentParameters.size());
            default -> gpu.writeBound(writer, binding, type);
        }
    }

    private void writeParameters(VkFarPipelines.Built built, FarLayerView view, VkRawOitPass pass, float radius,
                                 boolean main, @Nullable Material material) {
        vertexParameters = uniforms.allocate(Math.max(built.vertex().size(), 16));
        fill(built.vertex(), vertexParameters.address(), view, pass, radius, main, material);
        fragmentParameters = uniforms.allocate(Math.max(built.fragment().size(), 16));
        fill(built.fragment(), fragmentParameters.address(), view, pass, radius, main, material);
    }

    // The window's view, the acceptance policy and the layer view, as GL sets them by name.
    private static void fill(VkUniformBlock block, long address, FarLayerView view, VkRawOitPass pass, float radius,
                             boolean main, @Nullable Material material) {
        var target = pass.target();
        block.putMat4(address, "_flw_rawInverseProjection", new Matrix4f(target.projection()).invert());
        block.putFloats(address, "_flw_rawSize", target.width(), target.height());
        block.putInt(address, "_flw_rawZeroToOne", target.zeroToOne() ? 1 : 0);
        block.putInt(address, "_flw_rawReverseZ", target.reverseZ() ? 1 : 0);
        float cameraX = (float) (view.camera().x - view.renderOrigin().getX());
        float cameraY = (float) (view.camera().y - view.renderOrigin().getY());
        float cameraZ = (float) (view.camera().z - view.renderOrigin().getZ());
        block.putFloats(address, "_flw_farRawCamera", cameraX, cameraY, cameraZ);
        block.putFloat(address, "_flw_farRawRadius", radius);
        block.putInt(address, "_flw_farRawMain", main ? 1 : 0);
        if (material != null) {
            block.putInt(address, "_flw_farRawEmissionAlpha", material.transparency() != Transparency.ADDITIVE ? 1 : 0);
        }
        block.putMat4(address, "_flw_farLayerViewProjection", view.viewProjection());
        block.putInts(address, "_flw_farLayerRenderOrigin", view.renderOrigin().getX(), view.renderOrigin().getY(),
                view.renderOrigin().getZ());
        block.putFloats(address, "_flw_farLayerCamera", cameraX, cameraY, cameraZ);
        block.putInt(address, "_flw_farLayerZeroToOne", view.zeroToOne() ? 1 : 0);
        boolean hardwareZeroToOne = view.hardwareZeroToOne();
        block.putFloats(address, "_flw_farLayerDepthTransform", view.zeroToOne() == hardwareZeroToOne ? 1.0f
                        : hardwareZeroToOne ? 0.5f : 2.0f,
                view.zeroToOne() == hardwareZeroToOne ? 0.0f : hardwareZeroToOne ? 0.5f : -1.0f);
        var matrix = view.viewProjection();
        block.putFloat(address, "_flw_farLayerPixelScale", (float) Math.sqrt(matrix.m01() * matrix.m01()
                + matrix.m11() * matrix.m11() + matrix.m21() * matrix.m21()) * view.height() * 0.5f);
        block.putInt(address, "_flw_farLayerSingle", 0);
    }

    private void storage(int binding, GpuBuffer buffer) {
        writer.storage(binding, VkContext.buffer(buffer), 0, buffer.size());
    }

    public void delete() {
        uniforms.delete();
    }

    private record Window(FarLayerProducerShaders.Output output, VkRawOitPass.Route route) {
    }
}
