package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.engine.BerTranslucentCapture;
import dev.engine_room.flywheel.backend.engine.BerTranslucentReplay;
import dev.engine_room.flywheel.backend.engine.ChunkReplayData;
import dev.engine_room.flywheel.backend.engine.DepthBinOit;
import dev.engine_room.flywheel.backend.engine.NativeOitReplay;
import dev.engine_room.flywheel.backend.engine.OitFrame;
import dev.engine_room.flywheel.backend.engine.RenderPassUniforms;
import dev.engine_room.flywheel.backend.engine.SodiumTerrainOitReplay;
import dev.engine_room.flywheel.backend.engine.far.FarGlState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.oit.OitStage;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL42C;

/**
 * 26.4: the GL depth-bin chain, which replaces the wavelet chain. Engine producers join vanilla's {@code executeOit}
 * pass through {@link NativeOitReplay#executeDepthBin}, or run in {@link DepthBinOit#run} over engine targets while
 * vanilla Improved Transparency is off. Vanilla composites both. {@link MainOitHooks} producers draw raw into the same
 * subpasses.
 */
public final class WaveletOitChain {
    private final OitFramebuffer framebuffer = new OitFramebuffer();
    private final RawOitChain mainProducers = RawOitChain.borrowed(framebuffer, null);

    public OitFramebuffer framebuffer() {
        return framebuffer;
    }

    public boolean render(RenderPassUniforms uniforms, Matrix4fc renderModelView,
                          @Nullable GpuBuffer vertexBuffer, @Nullable GpuBuffer indexBuffer,
                          boolean hasInstanceOit, boolean hasAdditive, @Nullable Runnable prePass,
                          @Nullable ChunkSectionsToRender chunks, @Nullable BerTranslucentCapture ber,
                          @Nullable SodiumTerrainOitReplay terrain, @Nullable NativeOitReplay nativeReplay,
                          ProducerGeometry producer) {
        var selected = MainOitHooks.select(null);
        MainOitHooks.Provider mainProducer = selected != null && mainProducers.borrowedReady() ? selected : null;
        boolean hasBer = ber != null && !ber.isEmpty();
        if (!hasInstanceOit && chunks == null && !hasBer && terrain == null && nativeReplay == null
                && mainProducer == null) {
            return false;
        }
        if (hasInstanceOit && (vertexBuffer == null || indexBuffer == null)) {
            return false;
        }
        RenderTarget target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        GpuTextureView colorView = target.getColorTextureView();
        GpuTextureView depthView = target.getDepthTextureView();
        SodiumTerrainOitReplay engineTerrain = nativeReplay != null ? nativeReplay.terrain() : terrain;
        // The terrain cull dispatches before the OIT pass opens.
        if (engineTerrain != null) {
            engineTerrain.prepareCull(depthView, target.width, target.height, false);
        }
        if (prePass != null) {
            prePass.run();
        }
        OitFrame frame = OitFrame.capture(uniforms.dynamicTransforms(renderModelView),
                hasInstanceOit ? vertexBuffer : null,
                hasInstanceOit ? indexBuffer : null, null);
        RawOitTarget mainTarget = mainProducer == null ? null
                : mainProducer.begin(colorView, depthView, target.width, target.height);
        // The host's opaque depth snapshot dispatches before the OIT pass opens.
        if (mainProducer != null) mainProducers.beginBorrowed(mainTarget);
        DepthBinOit.StageDraw draw = (stage, pass, inputs) -> DepthBinOit.draw(pass, inputs, () -> {
            drawStage(stage, pass, frame, hasAdditive, chunks, hasBer ? ber : null, engineTerrain, producer);
            if (mainProducer != null) drawMain(stage, mainProducer, mainTarget);
        });
        if (nativeReplay != null) {
            nativeReplay.executeDepthBin(framebuffer, draw);
        } else {
            framebuffer.prepare(target.width, target.height);
            if (hasInstanceOit && ClassicSky.active()) {
                ClassicSky.prepare(frame.encoder(), framebuffer);
            }
            DepthBinOit.run(frame.encoder(), framebuffer, colorView, depthView, draw);
        }
        return true;
    }

    private static void drawStage(OitStage stage, RenderPass pass, OitFrame f, boolean hasAdditive,
                                  @Nullable ChunkSectionsToRender chunks, @Nullable BerTranslucentCapture ber,
                                  @Nullable SodiumTerrainOitReplay terrain, ProducerGeometry producer) {
        OitMode mode = DepthBinOit.mode(stage);
        pass.pushDebugGroup(() -> "flywheel:gl/oit/" + mode.name);
        if (chunks != null) {
            ChunkReplayData.replay(pass, chunks, stage);
        }
        pass.setUniform("DynamicTransforms", f.dynamicTransforms());
        if (mode != OitMode.DEPTH_RANGE) {
            pass.setUniform("Sampler1", f.overlayView(), f.loSampler());
            pass.setUniform("Sampler2", f.lightmapView(), f.loSampler());
        }
        if (f.vertexBuffer() != null) {
            pass.setVertexBuffer(0, f.vertexBuffer().slice());
            pass.setIndexBuffer(f.indexBuffer(), IndexType.INT);
            producer.submit(pass, mode, f, false);
            if (hasAdditive && mode == OitMode.EVALUATE) {
                producer.submit(pass, mode, f, true);
            }
        }
        if (terrain != null) {
            terrain.replayStage(pass, stage, f.lightmapView(), f.loSampler());
        }
        if (ber != null) {
            BerTranslucentReplay.replay(pass, ber, mode, f.lightmapView(), f.overlayView(), f.loSampler());
        }
        pass.popDebugGroup();
    }

    private void drawMain(OitStage stage, MainOitHooks.Provider provider, RawOitTarget target) {
        OitMode mode = DepthBinOit.mode(stage);
        try (var _ = FarGlState.capture()) {
            RawOitPass window = mainProducers.depthBinPass(target, mode, false);
            window.bind();
            provider.draw(window);
            if (mode == OitMode.EVALUATE && provider.hasEmission()) {
                window = mainProducers.depthBinPass(target, mode, true);
                window.bind();
                provider.draw(window);
            }
        }
        GL42C.glMemoryBarrier(GL42C.GL_FRAMEBUFFER_BARRIER_BIT | GL42C.GL_TEXTURE_FETCH_BARRIER_BIT);
    }

    public void delete() {
        mainProducers.close();
        framebuffer.delete();
    }

    /**
     * Frees the targets and keeps the programs; the next frame allocates them again.
     */
    public void release() {
        mainProducers.release();
        framebuffer.delete();
    }

    public interface ProducerGeometry {
        /**
         * {@code additive}: submit only {@code ORDER_INDEPENDENT_ADDITIVE} draws (vanilla's {@code OIT_ADDITIVE}
         * accumulation); otherwise only the occluding ones.
         */
        void submit(RenderPass pass, OitMode mode, OitFrame f, boolean additive);
    }
}
