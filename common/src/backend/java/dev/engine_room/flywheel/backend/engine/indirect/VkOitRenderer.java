package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.NoiseTextures;
import dev.engine_room.flywheel.backend.OitConfig;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.ProgramAvailability;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.engine.*;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainAtlasFilter;
import dev.engine_room.flywheel.backend.engine.uniform.FrameUniforms;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.descriptor.VkBindlessTable;
import dev.engine_room.flywheel.compat.backend.RenderPassOps;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.texture.TextureManager;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;

import java.util.OptionalDouble;
import java.util.function.Consumer;

final class VkOitRenderer {
    private final VkIndirectDrawManager m;
    private final OitFramebuffer oitFramebuffer = new OitFramebuffer();
    private final VkWaveletOitChain waveletChain;
    private final VkOitProducers mainProducers = new VkOitProducers();
    private final VkOitProducers hostProducers = new VkOitProducers();
    private final ProjectionMatrixBuffer hostProjection = new ProjectionMatrixBuffer("flywheel:vk/oit/host");
    @Nullable
    private VkInsertOitChain insertChain;

    VkOitRenderer(VkIndirectDrawManager manager) {
        this.m = manager;
        VkHostOit.register(this);
        this.waveletChain = new VkWaveletOitChain(manager, oitFramebuffer);
    }

    boolean render(@Nullable ChunkSectionsToRender chunks, @Nullable BerTranslucentCapture ber,
                   #if MC < 26.3 @Nullable FabulousCaptures fabulous, #endif
                   @Nullable SodiumTerrainOitReplay terrain) {
        return render(#if MC < 26.3 fabulous, #endif chunks, ber, terrain, null);
    }

    boolean renderNative(NativeOitReplay replay) {
        return render(#if MC < 26.3 null, #endif null, null, null, replay, null);
    }

    /**
     * A LoD host's own resolve of {@code producer}'s windows over {@code target}, by these chains, outside any pass.
     */
    boolean renderHost(RawOitTarget target, @Nullable OitInsertMode mode, boolean emission,
                       Consumer<VkRawOitPass> producer) {
        return render(#if MC < 26.3 null, #endif null, null, null, null, new Host(target, mode, emission, producer));
    }

    private boolean render(#if MC < 26.3 @Nullable FabulousCaptures fabulous, #endif
                           @Nullable ChunkSectionsToRender chunks, @Nullable BerTranslucentCapture ber,
                           @Nullable SodiumTerrainOitReplay terrain, @Nullable NativeOitReplay nativeReplay) {
        return render(#if MC < 26.3 fabulous, #endif chunks, ber, terrain, nativeReplay, null);
    }

    private boolean render(#if MC < 26.3 @Nullable FabulousCaptures fabulous, #endif
                           @Nullable ChunkSectionsToRender chunks, @Nullable BerTranslucentCapture ber,
                           @Nullable SodiumTerrainOitReplay terrain, @Nullable NativeOitReplay nativeReplay,
                           @Nullable Host host) {
        boolean instanceAdditive = host == null && !m.uberOitAdditiveMultiDraws.isEmpty();
        boolean useOit = host == null && !m.uberOitMultiDraws.isEmpty() || instanceAdditive;
        boolean hasBer = ber != null && !ber.isEmpty();
        boolean canInsert = terrain == null || terrain instanceof VkFoldedOitReplay;
        OitInsertMode requestedInsertMode = OitConfig.resolveInsertMode();
        if (nativeReplay != null && requestedInsertMode != null && !nativeReplay.supportsInsert()) {
            throw new UnsupportedOperationException("The native Vulkan terrain producer cannot use "
                    + requestedInsertMode);
        }
        OitInsertMode insertMode = host != null ? host.mode() : nativeReplay != null || canInsert ? requestedInsertMode
                : null;
        VkOitProducers producers = host != null ? hostProducers : mainProducers;
        if (host != null) hostProducers.host(host.target(), host.emission(), host.producer());
        boolean hasMain = host != null || mainProducers.select(insertMode);
        boolean idle = !useOit && chunks == null && !hasBer && terrain == null && nativeReplay == null && !hasMain;
        #if MC < 26.3
        boolean hasFabulous = fabulous != null && fabulous.hasAny();
        idle &= !hasFabulous;
        #endif
        if (idle) {
            return false;
        }

        GpuBuffer vertexBuffer = m.meshPool.vertexBuffer();
        GpuBuffer indexBuffer = m.meshPool.indexBuffer();
        if (useOit && (vertexBuffer == null || indexBuffer == null)) {
            return false;
        }
        GpuTextureView blueNoiseTexView = NoiseTextures.BLUE_NOISE == null ? null : NoiseTextures.BLUE_NOISE.getTextureView();
        if (blueNoiseTexView == null) {
            return false;
        }

        Minecraft mc = Minecraft.getInstance();
        #if MC >= 26.3
        RenderTarget target = mc.gameRenderer.mainRenderTarget();
        #else
        RenderTarget translucentTarget = mc.levelRenderer.translucentTarget();
        RenderTarget target = translucentTarget != null ? translucentTarget : mc.gameRenderer.mainRenderTarget();
        #endif
        GpuTextureView colorView = host != null ? host.target().color() : target.getColorTextureView();
        GpuTextureView depthView = host != null ? host.target().depth() : target.getDepthTextureView();
        if (colorView == null || depthView == null) {
            return false;
        }
        int width = host != null ? host.target().width() : target.width;
        int height = host != null ? host.target().height() : target.height;
        // A host's composite reconstructs depth through the host projection.
        GpuBufferSlice projection = host != null ? hostProjection.getBuffer(new Matrix4f(host.target().projection()))
                : RenderSystem.getProjectionMatrixBuffer();
        GpuBufferSlice fog = RenderSystem.getShaderFog();
        GpuBufferSlice lights = RenderSystem.getShaderLights();
        GpuBuffer globals = RenderSystem.getGlobalSettingsUniform();
        if (projection == null || fog == null || lights == null || globals == null) {
            return false;
        }

        if (terrain != null) {
            terrain.prepareCull(depthView, width, height, false);
        }
        // Before the native prepare culls main depth.
        producers.begin(colorView, depthView, width, height);
        boolean hasAdditive = instanceAdditive || producers.hasEmission();

        boolean insert = insertMode != null;
        if (!insert) {
            oitFramebuffer.prepare();
            if (hasAdditive) {
                oitFramebuffer.prepareEmission();
            }
            if (insertChain != null) {
                insertChain.delete();
                insertChain = null;
            }
        } else {
            oitFramebuffer.releaseChainTargets();
            if (insertChain != null && insertChain.mode != insertMode) {
                insertChain.delete();
                insertChain = null;
            }
            if (insertChain == null) {
                insertChain = switch (insertMode) {
                    case KBUFFER -> new VkKbufferOitChain(m, oitFramebuffer);
                    case MLAB -> new VkMlabOitChain(m, oitFramebuffer);
                    case ABUFFER -> new VkAbufferOitChain(m, oitFramebuffer);
                };
            }
            #if MC < 26.3
            if (hasFabulous) {
                oitFramebuffer.prepareSize();
            }
            #endif
        }
        GpuBufferSlice dynamicTransforms = RenderSystem.getDynamicUniforms()
                                                       .writeTransform(new Matrix4f(m.renderModelView));

        GpuSampler atlasSampler = TerrainAtlasFilter.sampler();
        GpuSampler loSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        GpuSampler oitSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        GpuSampler noiseSampler = RenderSystem.getSamplerCache().getRepeat(FilterMode.LINEAR);
        GpuTextureView overlayView = mc.gameRenderer.overlayTexture().getTextureView();
        GpuTextureView lightmapView = mc.gameRenderer.lightmap();

        long[] coefficientViews = new long[4];
        long depthBoundsVk = 0L;
        long accumulateVk = 0L;
        if (!insert) {
            for (int i = 0; i < 4; i++) {
                coefficientViews[i] = VkContext.imageView(oitFramebuffer.coefficientsView(i));
            }
            depthBoundsVk = VkContext.imageView(oitFramebuffer.depthBoundsView());
            accumulateVk = VkContext.imageView(oitFramebuffer.accumulateView());
        }
        OitFrame frame = new OitFrame(projection, dynamicTransforms, fog, lights, globals,
                m.renderPassUniforms.renderOriginSlice(), mc.getTextureManager(),
                VkContext.imageView(overlayView),
                VkContext.sampler(loSampler),
                VkContext.imageView(lightmapView),
                VkContext.sampler(atlasSampler),
                depthBoundsVk,
                VkContext.imageView(blueNoiseTexView),
                VkContext.sampler(noiseSampler),
                VkContext.sampler(oitSampler),
                coefficientViews,
                accumulateVk);
        OitReplay replay = new OitReplay(#if MC < 26.3 fabulous, #endif dynamicTransforms, lightmapView, overlayView,
                blueNoiseTexView,
                loSampler, oitSampler, noiseSampler, chunks, ber, terrain);

        long vertexVk = useOit ? VkContext.buffer(vertexBuffer) : 0L;
        long indexVk = useOit ? VkContext.buffer(indexBuffer) : 0L;
        // A host's depth range starts below every view depth its far plane allows.
        float far = host != null ? Float.MAX_VALUE : FrameUniforms.getDepthFar();

        m.warmTextures(mc.getTextureManager());
        if (VkPrograms.bindlessTexturesEnabled()) {
            VkBindlessTable.refresh(mc.getTextureManager());
            VkBindlessTable.setReserved(VkBindlessTable.SLOT_OVERLAY, frame.overlayView(), frame.overlaySampler());
            VkBindlessTable.setReserved(VkBindlessTable.SLOT_LIGHTMAP, frame.lightmapView(), frame.overlaySampler());
            VkBindlessTable.setReserved(VkBindlessTable.SLOT_BLUE_NOISE, frame.blueNoiseView(),
                    frame.blueNoiseSampler());
            // The main chain's reads; a host's raw windows bind their own.
            if (!insert && host == null) {
                VkBindlessTable.setReserved(VkBindlessTable.SLOT_DEPTH_RANGE, frame.depthRangeView(),
                        frame.oitSampler());
                for (int i = 0; i < 4; i++) {
                    VkBindlessTable.setReserved(VkBindlessTable.SLOT_COEFFICIENTS_BASE + i, frame.coefficientViews()[i],
                            frame.oitSampler());
                }
            }
        }

        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        dev.engine_room.flywheel.backend.engine.OitFrame nativeFrame = nativeReplay == null ? null
                : new dev.engine_room.flywheel.backend.engine.OitFrame(encoder, useOit ? vertexBuffer : null,
                        useOit ? indexBuffer : null, dynamicTransforms, overlayView, lightmapView,
                        loSampler, oitSampler, noiseSampler, blueNoiseTexView, mc.getTextureManager());
        #if MC >= 26.3
        boolean fused = nativeReplay != null && VkNativeOitPass.fused(m.programs);
        #else
        boolean fused = false;
        #endif
        if (nativeReplay != null) {
            if (insert) nativeReplay.prepareInsert(oitFramebuffer, nativeFrame, fused);
            else nativeReplay.prepareWavelet(nativeFrame);
        }
        #if MC < 26.3
        if (hasFabulous) {
            LayerOitReplay.prepass(encoder, fabulous, oitFramebuffer);
        }
        #endif

        RenderPassDescriptor compositeDescriptor = RenderPassOps.builder(() -> "flywheel:vk/oit/composite")
                                                                .withColorAttachment(colorView)
                                                                .withDepthAttachment(depthView, OptionalDouble.empty())
                                                                .withRenderArea(new RenderPass.RenderArea(0, 0,
                                                                        width, height))
                                                                .build();

        ChainInputs inputs = new ChainInputs(encoder, frame, replay, vertexVk, indexVk, width, height, useOit,
                colorView, depthView, far, compositeDescriptor, nativeReplay, nativeFrame, producers);
        if (insert) {
            try {
                insertChain.render(inputs, instanceAdditive, fused);
            } catch (ProgramAvailability.Failure failure) {
                throw failure;
            } catch (BackendUnavailableException failure) {
                throw new ProgramAvailability.Failure(ProgramAvailability.insert(insertMode), failure);
            }
        } else {
            boolean folded = nativeReplay != null ? fused
                    : m.programs.localRead() && (terrain == null || terrain instanceof VkFoldedOitReplay);
            waveletChain.render(inputs, hasAdditive, folded);
        }

        return true;
    }

    void delete() {
        VkHostOit.unregister(this);
        #if MC >= 26.3
        VkNativeOitPass.releaseFramebuffers();
        #endif
        oitFramebuffer.delete();
        mainProducers.delete();
        hostProducers.delete();
        hostProjection.close();
        if (insertChain != null) {
            insertChain.delete();
            insertChain = null;
        }
    }

    record OitFrame(GpuBufferSlice projection, GpuBufferSlice dynamicTransforms, GpuBufferSlice fog,
                    GpuBufferSlice lights, GpuBuffer globals, GpuBufferSlice renderOriginSlice,
                    TextureManager textureManager, long overlayView, long overlaySampler, long lightmapView,
                    long atlasSampler, long depthRangeView, long blueNoiseView, long blueNoiseSampler,
                    long oitSampler, long[] coefficientViews, long accumulateView) {
        OitFrame withDepthBounds(long view) {
            return new OitFrame(projection, dynamicTransforms, fog, lights, globals, renderOriginSlice, textureManager,
                    overlayView, overlaySampler, lightmapView, atlasSampler, view, blueNoiseView, blueNoiseSampler,
                    oitSampler, coefficientViews, accumulateView);
        }
    }

    record OitReplay(#if MC < 26.3 @Nullable FabulousCaptures fabulous, #endif
                     GpuBufferSlice dynamicTransforms, GpuTextureView lightmapView, GpuTextureView overlayView,
                     GpuTextureView blueNoiseView, GpuSampler loSampler, GpuSampler oitSampler,
                     GpuSampler noiseSampler, @Nullable ChunkSectionsToRender chunks,
                     @Nullable BerTranslucentCapture ber, @Nullable SodiumTerrainOitReplay terrain) {
    }

    private record Host(RawOitTarget target, @Nullable OitInsertMode mode, boolean emission,
                        Consumer<VkRawOitPass> producer) {
    }

    /**
     * One frame's chain inputs; {@code hasInstanceOit}: engine instances draw into the producer stages; {@code producers}:
     * the extra producers, the main view's hooks or a host's, drawn in every window.
     */
    record ChainInputs(CommandEncoder encoder, OitFrame frame, OitReplay replay, long vertexVk, long indexVk,
                       int width, int height, boolean hasInstanceOit, GpuTextureView colorView,
                       GpuTextureView depthView, float far, RenderPassDescriptor compositeDescriptor,
                       @Nullable NativeOitReplay nativeReplay,
                       dev.engine_room.flywheel.backend.engine.@Nullable OitFrame nativeFrame,
                       VkOitProducers producers) {
    }
}
