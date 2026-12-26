package dev.engine_room.flywheel.impl.far;

import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.buffers.Std140SizeCalculator;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.backend.compile.RenderPipelineCompiler;
import dev.engine_room.flywheel.compat.backend.PipelineOps;
import dev.engine_room.flywheel.compat.backend.RenderPassOps;
import dev.engine_room.flywheel.compat.backend.UniformData;
import dev.engine_room.flywheel.compat.backend.UniformStorage;
import dev.engine_room.flywheel.compat.backend.UniformStorageOps;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Far visuals composited through render pipelines into targets Blaze3D owns, on either graphics API: into a LoD
 * renderer's Blaze3D colour and depth, each far fragment re-projected into the host's depth and tested against it;
 * and into the main target where vanilla drew nearer than its radius, for far pixels in front of it. Foreign GL
 * targets take {@link FarComposite}. Render thread, outside any render pass.
 */
final class FarPipelineComposite {
    private static final String SCREEN_TRIANGLE = #if MC >= 26.4 "core/screentriangle" #else "core/screenquad" #endif;
    private static final Map<HostKey, RenderPipeline> HOST = new HashMap<>();
    private static final Map<GpuFormat, RenderPipeline> MAIN = new HashMap<>();
    private static @Nullable UniformStorage<HostUniform> hostUniforms;
    private static @Nullable UniformStorage<MainUniform> mainUniforms;
    // The main depth as vanilla left it, sampled while the main depth is attached.
    private static @Nullable GpuTexture mainDepthCopy;
    private static @Nullable GpuTextureView mainDepthCopyView;

    private FarPipelineComposite() {
    }

    #if MC >= 26.3
    // DH's Blaze3D colour, either depth direction; the main colour.
    static void warm() {
        warmHost(false);
        warmHost(true);
        RenderPipelineCompiler.precompileNative(main(GpuFormat.RGBA8_UNORM) #if MC < 26.4 , true #endif);
    }

    private static void warmHost(boolean reverseZ) {
        // 26.4: the depth attachment comes from the pass layout.
        RenderPipelineCompiler.precompileNative(host(new HostKey(GpuFormat.RGBA8_UNORM, reverseZ))
                #if MC < 26.4 , true #endif);
    }
    #endif

    static void draw(FarHost host, GpuTextureView color, GpuTextureView depth, Matrix4fc inverseProjection) {
        if (hostUniforms == null) {
            hostUniforms = UniformStorageOps.create("flywheel:far_composite", HostUniform.SIZE, 1);
        }
        hostUniforms.endFrame();
        var uniform = hostUniforms.writeUniform(new HostUniform(inverseProjection, host.viewToHostClip(),
                host.zeroToOne()));
        var descriptor = RenderPassOps.builder(() -> "flywheel:far_composite")
                                      .withColorAttachment(host.color())
                                      .withDepthAttachment(host.depth())
                                      .withRenderArea(new RenderPass.RenderArea(0, 0, host.width(), host.height()))
                                      .build();
        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(descriptor)) {
            pass.setRenderPipeline(host(new HostKey(host.color().texture().getFormat(), host.reverseZ())));
            var sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            pass.setUniform("FarColorSampler", color, sampler);
            pass.setUniform("FarDepthSampler", depth, sampler);
            pass.setUniform("FarComposite", uniform);
            pass.draw(3, 1, 0, 0);
        }
    }

    /**
     * {@code mainDepth}: zero-to-one reversed-Z, as vanilla leaves it; {@code viewToMainClip} and
     * {@code mainInverseViewProjection} (camera relative): the main projection.
     */
    static void drawMain(GpuTextureView mainColor, GpuTextureView mainDepth, int width, int height,
                         GpuTextureView color, GpuTextureView depth, Matrix4fc inverseProjection,
                         Matrix4fc viewToMainClip, Matrix4fc mainInverseViewProjection, float vanillaRadius) {
        var device = RenderSystem.getDevice();
        var depthTexture = mainDepth.texture();
        if (mainDepthCopy == null || mainDepthCopy.getWidth(0) != width || mainDepthCopy.getHeight(0) != height
                || mainDepthCopy.getFormat() != depthTexture.getFormat()) {
            closeMainDepthCopy();
            mainDepthCopy = device.createTexture("flywheel:far_main_depth",
                    GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING, depthTexture.getFormat(), width,
                    height, 1, 1);
            mainDepthCopyView = device.createTextureView(mainDepthCopy);
        }
        var encoder = device.createCommandEncoder();
        encoder.copyTextureToTexture(depthTexture, mainDepthCopy, 0, 0, 0, 0, 0, width, height);
        if (mainUniforms == null) {
            mainUniforms = UniformStorageOps.create("flywheel:far_composite_main", MainUniform.SIZE, 1);
        }
        mainUniforms.endFrame();
        var uniform = mainUniforms.writeUniform(new MainUniform(inverseProjection, viewToMainClip,
                mainInverseViewProjection, vanillaRadius));
        var descriptor = RenderPassOps.builder(() -> "flywheel:far_composite_main")
                                      .withColorAttachment(mainColor)
                                      .withDepthAttachment(mainDepth)
                                      .withRenderArea(new RenderPass.RenderArea(0, 0, width, height))
                                      .build();
        try (RenderPass pass = encoder.createRenderPass(descriptor)) {
            pass.setRenderPipeline(main(mainColor.texture().getFormat()));
            var sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            pass.setUniform("FarColorSampler", color, sampler);
            pass.setUniform("FarDepthSampler", depth, sampler);
            pass.setUniform("MainDepthSampler", mainDepthCopyView, sampler);
            pass.setUniform("FarCompositeMain", uniform);
            pass.draw(3, 1, 0, 0);
        }
    }

    static void close() {
        closeMainDepthCopy();
        if (hostUniforms != null) {
            hostUniforms.close();
            hostUniforms = null;
        }
        if (mainUniforms != null) {
            mainUniforms.close();
            mainUniforms = null;
        }
    }

    private static void closeMainDepthCopy() {
        if (mainDepthCopy != null) {
            mainDepthCopyView.close();
            mainDepthCopy.close();
            mainDepthCopyView = null;
            mainDepthCopy = null;
        }
    }

    private static RenderPipeline host(HostKey key) {
        return HOST.computeIfAbsent(key, _ -> RenderPipeline.builder()
                .withLocation(ResourceUtil.rl("pipeline/far_composite_" + (key.reverseZ ? "reverse_" : "forward_")
                        + key.color.name().toLowerCase(Locale.ROOT)))
                .withVertexShader(SCREEN_TRIANGLE)
                .withFragmentShader(ResourceUtil.rl("core/far_composite"))
                .withBindGroupLayout(BindGroupLayout.builder()
                                                    .withImageSampler("FarColorSampler")
                                                    .withImageSampler("FarDepthSampler")
                                                    .withUniform("FarComposite", UniformType.UNIFORM_BUFFER)
                                                    .build())
                .withDepthStencilState(new DepthStencilState(key.reverseZ ? CompareOp.GREATER_THAN_OR_EQUAL
                        : CompareOp.LESS_THAN_OR_EQUAL, true, 0.0f, 0.0f))
                .withColorTargetState(PipelineOps.colorTarget(Optional.empty(), key.color,
                        ColorTargetState.WRITE_ALL))
                .withCull(false)
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .build());
    }

    private static RenderPipeline main(GpuFormat color) {
        return MAIN.computeIfAbsent(color, _ -> RenderPipeline.builder()
                .withLocation(ResourceUtil.rl("pipeline/far_composite_main_"
                        + color.name().toLowerCase(Locale.ROOT)))
                .withVertexShader(SCREEN_TRIANGLE)
                .withFragmentShader(ResourceUtil.rl("core/far_composite_main"))
                .withBindGroupLayout(BindGroupLayout.builder()
                                                    .withImageSampler("FarColorSampler")
                                                    .withImageSampler("FarDepthSampler")
                                                    .withImageSampler("MainDepthSampler")
                                                    .withUniform("FarCompositeMain", UniformType.UNIFORM_BUFFER)
                                                    .build())
                .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN, true, 0.0f, 0.0f))
                .withColorTargetState(PipelineOps.colorTarget(Optional.empty(), color, ColorTargetState.WRITE_ALL))
                .withCull(false)
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .build());
    }

    private record HostKey(GpuFormat color, boolean reverseZ) {
    }

    private record HostUniform(Matrix4fc inverseProjection, Matrix4fc viewToHostClip, boolean zeroToOne)
            implements UniformData {
        static final int SIZE = new Std140SizeCalculator().putMat4f().putMat4f().putInt().get();

        @Override
        public void write(ByteBuffer buffer) {
            Std140Builder.intoBuffer(buffer).putMat4f(inverseProjection).putMat4f(viewToHostClip)
                         .putInt(zeroToOne ? 1 : 0);
        }
    }

    private record MainUniform(Matrix4fc inverseProjection, Matrix4fc viewToMainClip,
                               Matrix4fc mainInverseViewProjection, float vanillaRadius) implements UniformData {
        static final int SIZE = new Std140SizeCalculator().putMat4f().putMat4f().putMat4f().putFloat().get();

        @Override
        public void write(ByteBuffer buffer) {
            Std140Builder.intoBuffer(buffer).putMat4f(inverseProjection).putMat4f(viewToMainClip)
                         .putMat4f(mainInverseViewProjection).putFloat(vanillaRadius);
        }
    }
}
