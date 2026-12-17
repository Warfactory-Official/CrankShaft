package dev.engine_room.flywheel.compat.backend;

#if MC >= 26.4
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.backend.engine.PassBuilder;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;

import java.util.Optional;
import java.util.OptionalDouble;
#elif MC >= 26.3
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
#else
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassDescriptor;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
#endif
import dev.engine_room.flywheel.backend.compile.RenderPipelineCompiler;

import java.util.function.Supplier;

/** Expands to the native render-pass calls for the selected Minecraft version; shared code calls the 26.3 shape. */
public macro class RenderPassOps {
    #if MC >= 26.4
    PassBuilder builder(Supplier<String> label) {
        return new PassBuilder(label);
    }

    // One static call over by-name parameters, each read once in order: the expansion stays an expression at any site.
    RenderPass CommandEncoder.createRenderPass(byname Supplier<String> label, byname GpuTextureView colorTexture,
                                               byname Optional<Vector4fc> clearColor) {
        return PassBuilder.open(this, label, colorTexture, clearColor, null, OptionalDouble.empty(), null);
    }

    RenderPass CommandEncoder.createRenderPass(byname Supplier<String> label, byname GpuTextureView colorTexture,
                                               byname Optional<Vector4fc> clearColor,
                                               byname @Nullable GpuTextureView depthTexture,
                                               byname OptionalDouble clearDepth) {
        return PassBuilder.open(this, label, colorTexture, clearColor, depthTexture, clearDepth, null);
    }

    RenderPass CommandEncoder.createRenderPass(byname Supplier<String> label, byname GpuTextureView colorTexture,
                                               byname Optional<Vector4fc> clearColor,
                                               byname @Nullable GpuTextureView depthTexture,
                                               byname OptionalDouble clearDepth,
                                               byname RenderPass.RenderArea renderArea) {
        return PassBuilder.open(this, label, colorTexture, clearColor, depthTexture, clearDepth, renderArea);
    }

    void RenderPass.setRenderPipeline(RenderPipeline pipeline) {
        this.setPipeline(RenderPipelineCompiler.getForPass(pipeline, this));
    }
    #elif MC >= 26.3
    RenderPassDescriptor.Builder builder(Supplier<String> label) {
        return RenderPassDescriptor.builder(label);
    }

    void RenderPass.setRenderPipeline(RenderPipeline pipeline) {
        this.setPipeline(RenderPipelineCompiler.getForPass(pipeline, this));
    }
    #else
    RenderPassDescriptor builder(Supplier<String> label) {
        return RenderPassDescriptor.create(label);
    }

    RenderPassDescriptor RenderPassDescriptor.build() {
        if (this.renderArea == null) {
            GpuTextureView extent = this.colorAttachments.isEmpty() ? this.depthAttachment.textureView()
                    : this.colorAttachments.getFirst().textureView();
            this.renderArea = new RenderPass.RenderArea(0, 0, extent.getWidth(0), extent.getHeight(0));
        }
        return this;
    }

    void RenderPass.setRenderPipeline(RenderPipeline pipeline) {
        this.setPipeline(RenderPipelineCompiler.getForPass(pipeline, this));
    }

    void RenderPass.setUniform(String name, GpuTextureView texture, GpuSampler sampler) {
        this.bindTexture(name, texture, sampler);
    }
    #endif
}
