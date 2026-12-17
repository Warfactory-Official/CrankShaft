package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import dev.engine_room.flywheel.backend.compile.VkFarPrograms;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.engine.indirect.VkDepthPyramid;
import dev.engine_room.flywheel.backend.vk.VkCmd;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.buffer.VkUniformRing;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import net.minecraft.util.Mth;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.vulkan.VK10;

/**
 * The Vulkan {@link FarOcclusion}: internal/far/opaque_depth into a {@link VkDepthPyramid}'s level 0, then the engine's
 * HiZ reduction. Without a HiZ route the device has no far occlusion.
 */
final class VkFarOcclusion implements FarOcclusion {
    private static final int TERRAIN_DEPTH = 11;
    private static final int VANILLA_DEPTH = 12;

    private final VkDepthPyramid pyramid = new VkDepthPyramid();
    private final VkDescriptorWriter writer = new VkDescriptorWriter();
    private final VkUniformRing uniforms = new VkUniformRing();

    @Override
    public boolean capture(FarDepth source, Matrix4fc projection) {
        var programs = VkPrograms.get();
        var kernel = programs.far().kernel(VkFarPrograms.Source.OPAQUE_DEPTH);
        if (kernel == null || programs.hiZRoute() == VkPrograms.HiZRoute.NONE) return false;
        int width = source.width();
        int height = source.height();
        pyramid.resize(width, height);
        var block = kernel.parameters();
        var slice = uniforms.allocate(block.size());
        long address = slice.address();
        block.putMat4(address, "terrainToFar",
                new Matrix4f(projection).mul(new Matrix4f(source.terrainProjection()).invert()));
        block.putMat4(address, "vanillaToFar",
                new Matrix4f(projection).mul(new Matrix4f(source.vanillaProjection()).invert()));
        block.putFloats(address, "vanillaScale", source.vanillaUScale(), source.vanillaVScale());
        block.putFloats(address, "sourceSize", width, height);
        block.putInt(address, "terrainZeroToOne", source.terrainZeroToOne() ? 1 : 0);
        block.putInt(address, "vanillaZeroToOne", source.vanillaZeroToOne() ? 1 : 0);
        block.putInt(address, "hasVanilla", source.vanillaDepth() != null ? 1 : 0);
        block.putFloat(address, "terrainClear", source.terrainReverseZ() ? 0 : 1);
        block.putFloat(address, "vanillaClear", source.vanillaReverseZ() ? 0 : 1);
        long sampler = VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
        long terrain = VkContext.imageView(source.terrainDepth());
        var cmd = VkContext.beginCommands();
        // The host's passes publish depth to fragment and transfer readers only.
        VkCmd.memoryBarrier(cmd, VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                        | VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
                        | VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
                        | VK10.VK_ACCESS_SHADER_WRITE_BIT | VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, kernel.pipeline().handle());
        writer.uniform(VkFarPrograms.PARAMETERS, slice.buffer(), slice.offset(), slice.size())
              .image(VkShaderTransform.FAR_IMAGE_BASE, pyramid.mipView(0))
              .sampler(TERRAIN_DEPTH, terrain, sampler)
              .sampler(VANILLA_DEPTH, source.vanillaDepth() == null ? terrain
                      : VkContext.imageView(source.vanillaDepth()), sampler);
        writer.flush(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, kernel.pipeline().layout());
        VK10.vkCmdDispatch(cmd, Mth.positiveCeilDiv(pyramid.width(), 8), Mth.positiveCeilDiv(pyramid.height(), 8), 1);
        pyramid.reduce(cmd, programs.downsampleSecondPipeline(), writer,
                programs.hiZRoute() == VkPrograms.HiZRoute.SINGLE_MIP);
        VkCmd.publish(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0);
        VkContext.submitCommands(cmd);
        return true;
    }

    @Override
    public int levels() {
        return pyramid.mipLevels() - 1;
    }

    @Override
    public int texture() {
        return 0;
    }

    @Override
    public void bind(FarGpu gpu) {
        gpu.sampled(10, VkFarGpu.sampled(pyramid.sampledView(),
                VkContext.sampler(RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST))));
    }

    @Override
    public void delete() {
        pyramid.delete();
        uniforms.delete();
    }
}
