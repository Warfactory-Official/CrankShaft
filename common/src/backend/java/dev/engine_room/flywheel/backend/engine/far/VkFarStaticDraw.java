package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.backend.compile.VkFarPipelines;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.engine.MaterialSamplers;
import dev.engine_room.flywheel.backend.engine.uniform.LevelUniforms;
import dev.engine_room.flywheel.backend.vk.VkCmd;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.buffer.VkUniformRing;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkRenderingAttachmentInfo;
import org.lwjgl.vulkan.VkRenderingInfo;

/**
 * {@link FarStaticDraw}'s native shading on Vulkan: engine-owned dynamic rendering into a host's targets after the
 * far device's work, published to the host's later passes on {@link #end}. Render thread, outside any render pass.
 */
public final class VkFarStaticDraw implements AutoCloseable {
    private static final int COMMAND_BYTES = FarStaticDraw.COMMAND_BYTES;
    private static final int STAGES = VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
            | VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
    private static final int WRITES = VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
            | VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
    private static final int SSBO_INSTANCES = FarStaticDraw.INSTANCE_BINDING + VkShaderTransform.FAR_SSBO_OFFSET;
    private static final int SSBO_MAPPING = FarStaticDraw.MAPPING_BINDING + VkShaderTransform.FAR_SSBO_OFFSET;
    private static final int SSBO_CLIPS = FarStaticDraw.CLIP_BINDING + VkShaderTransform.FAR_SSBO_OFFSET;
    private static final int SAMPLER_ALBEDO = 10 + VkShaderTransform.FAR_SAMPLER_BASE;
    private static final int SAMPLER_OVERLAY = 11 + VkShaderTransform.FAR_SAMPLER_BASE;
    private static final int SAMPLER_LIGHTMAP = 12 + VkShaderTransform.FAR_SAMPLER_BASE;
    private static final int SAMPLER_TERRAIN_DEPTH = 13 + VkShaderTransform.FAR_SAMPLER_BASE;
    private static final int SAMPLER_HOST_COVERAGE = 14 + VkShaderTransform.FAR_SAMPLER_BASE;

    private final VkDescriptorWriter writer = new VkDescriptorWriter();
    private final VkUniformRing uniforms = new VkUniformRing();
    private final GpuTexture none;
    private final GpuTextureView noneView;
    private VkFarPipelines.@Nullable Built pipeline;
    private @Nullable VkCommandBuffer cmd;
    private @Nullable TerrainDepth terrain;
    private boolean reverseZ;
    private long boundVertices;
    private long boundHandle;
    // Per-target parameters, rewritten into each batch's blocks.
    private final float[] cameraFraction = new float[3];
    private final int[] cameraBlock = new int[3];
    private @Nullable Matrix4fc viewProjection;
    private float depthScale;
    private float depthOffset;
    private boolean nether;
    private float mainRadius;

    public VkFarStaticDraw() {
        var device = RenderSystem.getDevice();
        none = device.createTexture("flywheel:far_static_none", GpuTexture.USAGE_TEXTURE_BINDING
                | GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_DST, GpuFormat.D32_FLOAT, 1, 1, 1, 1);
        noneView = device.createTextureView(none);
        device.createCommandEncoder().clearDepthTexture(none, 0.0);
    }

    /**
     * Begins drawing into {@code color} and {@code depth}; false while the pipeline for their formats builds.
     * {@code terrain}: opaque host depth that occludes, or null for the hardware depth alone.
     */
    public boolean begin(GpuTextureView color, GpuTextureView depth, Matrix4fc viewProjection, Vec3 camera,
                         boolean zeroToOne, boolean reverseZ, boolean nether, float mainRadius,
                         @Nullable TerrainDepth terrain) {
        pipeline = VkPrograms.get().farPipelines().staticNative(VkContext.colorFormat(color),
                VkContext.colorFormat(depth));
        if (pipeline == null) return false;
        this.viewProjection = viewProjection;
        this.reverseZ = reverseZ;
        this.nether = nether;
        this.mainRadius = mainRadius;
        this.terrain = terrain;
        int x = (int) Math.floor(camera.x);
        int y = (int) Math.floor(camera.y);
        int z = (int) Math.floor(camera.z);
        cameraBlock[0] = x;
        cameraBlock[1] = y;
        cameraBlock[2] = z;
        cameraFraction[0] = (float) (camera.x - x);
        cameraFraction[1] = (float) (camera.y - y);
        cameraFraction[2] = (float) (camera.z - z);
        boolean hardwareZeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
        depthScale = zeroToOne == hardwareZeroToOne ? 1.0f : hardwareZeroToOne ? 0.5f : 2.0f;
        depthOffset = zeroToOne == hardwareZeroToOne ? 0.0f : hardwareZeroToOne ? 0.5f : -1.0f;
        int width = color.getWidth(0);
        int height = color.getHeight(0);
        cmd = VkContext.beginCommands();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var colors = VkRenderingAttachmentInfo.calloc(1, stack);
            colors.get(0).sType$Default().imageView(VkContext.imageView(color))
                  .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL).loadOp(VK10.VK_ATTACHMENT_LOAD_OP_LOAD)
                  .storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE);
            var rendering = VkRenderingInfo.calloc(stack).sType$Default().layerCount(1).pColorAttachments(colors);
            rendering.renderArea().extent().set(width, height);
            VkContext.attachDepth(stack, rendering, depth);
            KHRDynamicRendering.vkCmdBeginRenderingKHR(cmd, rendering);
        }
        VkCmd.setViewportScissor(cmd, width, height);
        boundVertices = 0L;
        boundHandle = 0L;
        return true;
    }

    /**
     * One host-selected batch over the indexed section mapping {@code mapping} and its clip boxes {@code clip}.
     */
    public void batch(FarStaticMeshes meshes, GpuBuffer mapping, GpuBuffer clip, FarStaticDraw.DrawBatch batch) {
        var template = meshes.template(batch.templateId());
        Material material = template.material();
        int compare = reverseZ ? VK10.VK_COMPARE_OP_GREATER_OR_EQUAL : VK10.VK_COMPARE_OP_LESS_OR_EQUAL;
        long handle = pipeline.pipeline().variant(null, new VkGraphicsPipeline.DepthState(
                material.backfaceCulling() ? VK10.VK_CULL_MODE_BACK_BIT : VK10.VK_CULL_MODE_NONE, true, compare));
        if (handle != boundHandle) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
            boundHandle = handle;
        }
        long vertices = VkContext.buffer(meshes.vertexBuffer());
        if (vertices != boundVertices) {
            VkCmd.bindVertexBuffer(cmd, vertices);
            VK10.vkCmdBindIndexBuffer(cmd, VkContext.buffer(meshes.indexBuffer()), 0L, VK10.VK_INDEX_TYPE_UINT32);
            boundVertices = vertices;
        }
        var vertex = pipeline.vertex();
        var vertexSlice = uniforms.allocate(vertex.size());
        vertex.putMat4(vertexSlice.address(), "_flw_staticViewProjection", viewProjection);
        vertex.putFloats(vertexSlice.address(), "_flw_staticDepthTransform", depthScale, depthOffset);
        vertex.putInts(vertexSlice.address(), "_flw_staticCamera", cameraBlock);
        vertex.putFloats(vertexSlice.address(), "_flw_staticCameraFraction", cameraFraction);
        vertex.putInt(vertexSlice.address(), "_flw_staticTextureSlot", template.textureSlot());
        var fragment = pipeline.fragment();
        var fragmentSlice = uniforms.allocate(fragment.size());
        long address = fragmentSlice.address();
        fragment.putInt(address, "_flw_staticFlags", FarStaticMeshes.flags(material));
        fragment.putFloat(address, "_flw_staticMainRadius", mainRadius);
        fragment.putInt(address, "_flw_staticTerrainDepthEnabled", terrain == null ? 0 : 1);
        if (terrain != null) {
            fragment.putMat4(address, "_flw_staticTerrainProjection", terrain.worldToClip());
            fragment.putInt(address, "_flw_staticTerrainZeroToOne", terrain.zeroToOne() ? 1 : 0);
            fragment.putInt(address, "_flw_staticTerrainReverseZ", terrain.reverseZ() ? 1 : 0);
        }
        var light0 = LevelUniforms.LIGHT0_DIRECTION;
        var light1 = LevelUniforms.LIGHT1_DIRECTION;
        fragment.putFloats(address, "_flw_staticLight0", light0.x, light0.y, light0.z);
        fragment.putFloats(address, "_flw_staticLight1", light1.x, light1.y, light1.z);
        fragment.putInt(address, "_flw_staticNether", nether ? 1 : 0);
        fragment.putInt(address, "_flw_staticHostCoverageEnabled", 0);

        var mc = Minecraft.getInstance();
        long linear = VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
        long nearest = VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
        for (int binding : pipeline.bindings().keySet()) {
            switch (binding) {
                case VkFarPipelines.VERTEX_PARAMETERS -> writer.uniform(binding, vertexSlice.buffer(),
                        vertexSlice.offset(), vertexSlice.size());
                case VkFarPipelines.FRAGMENT_PARAMETERS -> writer.uniform(binding, fragmentSlice.buffer(),
                        fragmentSlice.offset(), fragmentSlice.size());
                case SSBO_INSTANCES -> writer.storage(binding, VkContext.buffer(meshes.instanceBuffer()), 0,
                        meshes.instanceBuffer().size());
                case SSBO_MAPPING -> writer.storage(binding, VkContext.buffer(mapping), 0, mapping.size());
                case SSBO_CLIPS -> writer.storage(binding, VkContext.buffer(clip), 0, clip.size());
                case SAMPLER_ALBEDO -> writer.sampler(binding, VkContext.imageView(mc.getTextureManager()
                                                                                     .getTexture(material.texture())
                                                                                     .getTextureView()),
                        VkContext.sampler(MaterialSamplers.get(material)));
                case SAMPLER_OVERLAY -> writer.sampler(binding,
                        VkContext.imageView(mc.gameRenderer.overlayTexture().getTextureView()), linear);
                case SAMPLER_LIGHTMAP -> writer.sampler(binding, VkContext.imageView(mc.gameRenderer.lightmap()),
                        linear);
                case SAMPLER_TERRAIN_DEPTH -> writer.sampler(binding,
                        VkContext.imageView(terrain == null ? noneView : terrain.view()), nearest);
                case SAMPLER_HOST_COVERAGE -> writer.sampler(binding, VkContext.imageView(noneView), nearest);
            }
        }
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.pipeline().layout());
        VK10.vkCmdDrawIndexedIndirect(cmd, VkContext.buffer(batch.commandBuffer()), batch.commandOffset(),
                batch.maxDrawCount(), COMMAND_BYTES);
    }

    /**
     * Ends the drawing begun by {@link #begin} and publishes it to the host's later work.
     */
    public void end() {
        KHRDynamicRendering.vkCmdEndRenderingKHR(cmd);
        VkCmd.publish(cmd, STAGES, WRITES);
        VkContext.submitCommands(cmd);
        cmd = null;
    }

    @Override
    public void close() {
        uniforms.delete();
        noneView.close();
        none.close();
    }

    /**
     * Opaque host depth sampled in the same frame; {@code worldToClip} takes camera-relative world positions.
     */
    public record TerrainDepth(GpuTextureView view, Matrix4fc worldToClip, boolean zeroToOne, boolean reverseZ) {
    }
}
