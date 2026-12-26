package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.OitConfig;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.ProgramAvailability;
import dev.engine_room.flywheel.backend.compile.VkPrograms;
import dev.engine_room.flywheel.backend.engine.BerTranslucentCapture;
import dev.engine_room.flywheel.backend.engine.NativeOitReplay;
import dev.engine_room.flywheel.backend.engine.RenderTargetPass;
import dev.engine_room.flywheel.backend.engine.SodiumTerrainOitReplay;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainAtlasFilter;
import dev.engine_room.flywheel.backend.engine.uniform.FrameUniforms;
import dev.engine_room.flywheel.backend.vk.VkContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.texture.TextureManager;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;

import java.util.function.Consumer;

/**
 * 26.4: depth bins ({@link VkDepthBinOitChain}) or an insert chain drawn into separate engine passes.
 */
final class VkOitRenderer {
    private final VkIndirectDrawManager m;
    private final OitFramebuffer oitFramebuffer = new OitFramebuffer();
    private final RenderTargetPass compositePass = new RenderTargetPass(() -> "flywheel:vk/oit/composite");
    private final VkDepthBinOitChain depthBinChain;
    private final VkOitProducers mainProducers = new VkOitProducers();
    private final VkOitProducers hostProducers = new VkOitProducers();
    final VkSortedLayer sortedLayer;
    private final Runnable release = this::release;
    @Nullable
    private VkInsertOitChain insertChain;

    VkOitRenderer(VkIndirectDrawManager manager) {
        this.m = manager;
        sortedLayer = new VkSortedLayer(manager);
        VkHostOit.register(this);
        OitConfig.registerStorage(release);
        this.depthBinChain = new VkDepthBinOitChain(manager, oitFramebuffer);
    }

    boolean render(@Nullable ChunkSectionsToRender chunks, @Nullable BerTranslucentCapture ber,
                   @Nullable SodiumTerrainOitReplay terrain) {
        return render(chunks, ber, terrain, null);
    }

    boolean renderNative(NativeOitReplay replay) {
        return render(null, null, null, replay, null);
    }

    /**
     * A LoD host's own resolve of {@code producer}'s windows over {@code target}, by these chains, outside any pass.
     */
    boolean renderHost(RawOitTarget target, @Nullable OitInsertMode mode, boolean emission,
                       Consumer<VkRawOitPass> producer) {
        return render(null, null, null, null, new Host(target, mode, emission, producer));
    }

    private boolean render(@Nullable ChunkSectionsToRender chunks, @Nullable BerTranslucentCapture ber,
                           @Nullable SodiumTerrainOitReplay terrain, @Nullable NativeOitReplay nativeReplay) {
        return render(chunks, ber, terrain, nativeReplay, null);
    }

    private boolean render(@Nullable ChunkSectionsToRender chunks, @Nullable BerTranslucentCapture ber,
                           @Nullable SodiumTerrainOitReplay terrain, @Nullable NativeOitReplay nativeReplay,
                           @Nullable Host host) {
        boolean instanceAdditive = host == null && !m.uberOitAdditiveMultiDraws.isEmpty();
        boolean useOit = host == null && m.hasTranslucentInstances();
        boolean hasBer = ber != null && !ber.isEmpty();
        SodiumTerrainOitReplay engineTerrain = nativeReplay != null ? nativeReplay.terrain() : terrain;
        OitInsertMode requestedInsertMode = OitConfig.resolveInsertMode();
        if (nativeReplay != null && requestedInsertMode != null && !nativeReplay.supportsInsert()) {
            throw new UnsupportedOperationException("The native Vulkan terrain producer cannot use "
                    + requestedInsertMode);
        }
        boolean canInsert = engineTerrain == null || engineTerrain instanceof VkFoldedOitReplay;
        OitInsertMode insertMode = host != null ? host.mode() : nativeReplay != null || canInsert ? requestedInsertMode
                : null;
        VkOitProducers producers = host != null ? hostProducers : mainProducers;
        if (host != null) hostProducers.host(host.target(), host.emission(), host.producer());
        boolean hasMain = host != null || mainProducers.select(insertMode);
        sortedLayer.reset();
        if (host == null) {
            // TODO: depth bins insert the blocks.
            if (m.sortedBlocks.largest() == null) sortedLayer.release();
            else if (insertMode != null) {
                sortedLayer.begin(insertMode, false, instanceAdditive,
                        nativeReplay != null || mainProducers.hasEmission());
            }
        }
        if (!useOit && chunks == null && !hasBer && nativeReplay == null && !hasMain) {
            if (terrain == null) {
                return false;
            }
            // A mesh capture can own an empty frame. Keep Sodium suppressed without opening OIT passes.
            if (terrain instanceof VkFoldedOitReplay captured && !captured.hasGeometry()) {
                return true;
            }
        }

        GpuBuffer vertexBuffer = m.meshPool.vertexBuffer();
        GpuBuffer indexBuffer = m.meshPool.indexBuffer();
        if (useOit && (vertexBuffer == null || indexBuffer == null)) {
            return false;
        }

        Minecraft mc = Minecraft.getInstance();
        RenderTarget target = mc.gameRenderer.mainRenderTarget();
        GpuTextureView colorView = host != null ? host.target().color() : target.getColorTextureView();
        GpuTextureView depthView = host != null ? host.target().depth() : target.getDepthTextureView();
        int width = host != null ? host.target().width() : target.width;
        int height = host != null ? host.target().height() : target.height;
        GpuBufferSlice projection = RenderSystem.getProjectionMatrixBuffer();
        GpuBufferSlice fog = RenderSystem.getShaderFog();
        GpuBufferSlice lights = RenderSystem.getShaderLights();
        GpuBuffer globals = RenderSystem.getGlobalSettingsUniform();
        if (projection == null || fog == null || lights == null || globals == null) {
            return false;
        }

        boolean insert = insertMode != null;
        // The terrain cull dispatches before any OIT pass opens.
        if (engineTerrain != null) {
            engineTerrain.prepareCull(depthView, width, height, insert && nativeReplay != null);
        }
        // Before the native prepare culls main depth.
        producers.begin(colorView, depthView, width, height);
        boolean hasAdditive = instanceAdditive || producers.hasEmission();
        if (!insert) {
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
                    case ABUFFER -> new VkAbufferOitChain(m, oitFramebuffer, GlInsertOitChain.ABUF_DEPTH);
                };
            }
        }
        GpuBufferSlice dynamicTransforms = host == null
                ? m.renderPassUniforms.dynamicTransforms(m.renderModelView)
                : RenderSystem.getDynamicUniforms().writeTransform(new Matrix4f(m.renderModelView));

        GpuSampler atlasSampler = TerrainAtlasFilter.sampler();
        GpuSampler loSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        GpuSampler oitSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        GpuTextureView overlayView = mc.gameRenderer.overlayTexture().getTextureView();
        GpuTextureView lightmapView = mc.gameRenderer.lightmap();

        OitFrame frame = new OitFrame(projection, dynamicTransforms, fog, lights, globals,
                m.renderPassUniforms.renderOriginSlice(), mc.getTextureManager(),
                VkContext.imageView(overlayView),
                VkContext.sampler(loSampler),
                VkContext.imageView(lightmapView),
                VkContext.sampler(atlasSampler),
                VkContext.sampler(oitSampler));
        OitReplay replay = new OitReplay(dynamicTransforms, lightmapView, overlayView, loSampler, oitSampler,
                chunks, hasBer ? ber : null, engineTerrain);

        long vertexVk = useOit ? VkContext.buffer(vertexBuffer) : 0L;
        long indexVk = useOit ? VkContext.buffer(indexBuffer) : 0L;

        m.prepareTextures(mc.getTextureManager(), overlayView, lightmapView, loSampler);

        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        if (useOit && ClassicSky.active()) {
            oitFramebuffer.prepareSize(width, height);
            ClassicSky.prepare(encoder, oitFramebuffer);
        }
        dev.engine_room.flywheel.backend.engine.OitFrame nativeFrame = nativeReplay == null ? null
                : dev.engine_room.flywheel.backend.engine.OitFrame.capture(dynamicTransforms,
                        useOit ? vertexBuffer : null, useOit ? indexBuffer : null, null);
        if (nativeReplay != null && insert) {
            nativeReplay.prepareInsert(oitFramebuffer, nativeFrame);
        }

        var compositeDescriptor = compositePass.descriptor(colorView, depthView, width, height);

        // A host's depth range starts below every view depth its far plane allows.
        float far = host != null ? Float.MAX_VALUE : FrameUniforms.getDepthFar();
        ChainInputs inputs = new ChainInputs(encoder, frame, replay, vertexVk, indexVk, width, height, useOit,
                colorView, depthView, far, compositeDescriptor, nativeReplay, nativeFrame, producers);
        if (insert) {
            try {
                insertChain.render(inputs, instanceAdditive);
            } catch (ProgramAvailability.Failure failure) {
                throw failure;
            } catch (BackendUnavailableException failure) {
                throw new ProgramAvailability.Failure(ProgramAvailability.insert(insertMode), failure);
            }
        } else {
            depthBinChain.render(inputs, hasAdditive);
        }
        return true;
    }

    void delete() {
        OitConfig.unregisterStorage(release);
        VkHostOit.unregister(this);
        release();
        mainProducers.delete();
        hostProducers.delete();
    }

    // The device destroys what frames in flight still use after them.
    private void release() {
        oitFramebuffer.delete();
        sortedLayer.release();
        if (insertChain != null) {
            insertChain.delete();
            insertChain = null;
        }
    }

    record OitFrame(GpuBufferSlice projection, GpuBufferSlice dynamicTransforms, GpuBufferSlice fog,
                    GpuBufferSlice lights, GpuBuffer globals, GpuBufferSlice renderOriginSlice,
                    TextureManager textureManager, long overlayView, long overlaySampler, long lightmapView,
                    long atlasSampler, long oitSampler) {
    }

    record OitReplay(GpuBufferSlice dynamicTransforms, GpuTextureView lightmapView, GpuTextureView overlayView,
                     GpuSampler loSampler, GpuSampler oitSampler, @Nullable ChunkSectionsToRender chunks,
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
