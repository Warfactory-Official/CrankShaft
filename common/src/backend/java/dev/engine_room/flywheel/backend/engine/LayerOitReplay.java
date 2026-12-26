package dev.engine_room.flywheel.backend.engine;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
#if MC < 26.3
import com.mojang.renderpearl.api.commands.CommandEncoder;
import dev.engine_room.flywheel.backend.OitConfig;
#else
import dev.engine_room.flywheel.backend.engine.indirect.ClassicSky;
#endif
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.engine.indirect.FabulousOitPipelines;
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;

/**
 * Replays one depth-resolved translucent surface per pixel in each wavelet pass. The sampled depth orders
 * clouds and weather against other producers, including sorted billboards. Improved Transparency on 26.2
 * also supplies the redirected item and particle layers.
 */
public final class LayerOitReplay {
    private LayerOitReplay() {
    }

    #if MC < 26.3
    /**
     * Resolved-layer prepasses (clouds, layered weather). MUST run before any producer pass opens.
     */
    public static void prepass(CommandEncoder encoder, FabulousCaptures capture, OitFramebuffer framebuffer) {
        CloudsOitReplay.prepass(encoder, capture, framebuffer);
        if (!OitConfig.exactFabulous()) {
            WeatherOitReplay.prepass(encoder, capture, framebuffer);
        }
    }

    /**
     * Every captured layer into one wavelet producer pass; exact weather replays as geometry.
     */
    public static void replayCaptures(RenderPass pass, FabulousCaptures capture, OitMode mode,
                                      OitFramebuffer framebuffer, OitFrame f) {
        if (capture.hasClouds()) {
            replay(pass, framebuffer.cloudsColorView(), framebuffer.cloudsDepthView(), capture.cloudsTransform, mode,
                    framebuffer, f.blueNoiseView(), f.oitSampler(), f.noiseSampler());
        }
        if (capture.hasItemLayer()) {
            replay(pass, capture.itemLayerColor, capture.itemLayerDepth, f.dynamicTransforms(), mode, framebuffer,
                    f.blueNoiseView(), f.oitSampler(), f.noiseSampler());
        }
        if (capture.hasParticleLayer()) {
            replay(pass, capture.particleLayerColor, capture.particleLayerDepth, f.dynamicTransforms(), mode,
                    framebuffer, f.blueNoiseView(), f.oitSampler(), f.noiseSampler());
        }
        if (!capture.hasWeather()) {
            return;
        }
        if (OitConfig.exactFabulous()) {
            WeatherOitReplay.replay(pass, capture, mode, framebuffer, f.lightmapView(), f.blueNoiseView(),
                    f.loSampler(), f.oitSampler(), f.noiseSampler(), f.textureManager());
        } else {
            replay(pass, framebuffer.weatherColorView(), framebuffer.weatherDepthView(), f.dynamicTransforms(), mode,
                    framebuffer, f.blueNoiseView(), f.oitSampler(), f.noiseSampler());
        }
    }

    #else
    public static void replaySky(RenderPass pass, OitMode mode, OitFramebuffer framebuffer, GpuBufferSlice transforms,
                                 GpuTextureView blueNoiseView, GpuSampler oitSampler, GpuSampler noiseSampler) {
        if (ClassicSky.clouds()) {
            replay(pass, framebuffer.cloudsColorView(), framebuffer.cloudsDepthView(), transforms, mode, framebuffer,
                    blueNoiseView, oitSampler, noiseSampler);
        }
        if (ClassicSky.weather()) {
            replay(pass, framebuffer.weatherColorView(), framebuffer.weatherDepthView(), transforms, mode, framebuffer,
                    blueNoiseView, oitSampler, noiseSampler);
        }
    }
    #endif

    public static void replay(RenderPass pass, GpuTextureView colorView, GpuTextureView depthView,
                              GpuBufferSlice transforms, OitMode mode, OitFramebuffer framebuffer,
                              GpuTextureView blueNoiseView, GpuSampler oitSampler, GpuSampler noiseSampler) {
        pass.setRenderPipeline(FabulousOitPipelines.layerProducer(mode));
        // The fullscreen pipeline declares NO vertex bindings, but this shared producer pass usually has a
        // vertex buffer at slot 0 (the instance meshes, or a prior replay's last draw). The GL RHI walks the
        // PASS's non-null vertex buffers and dereferences the PIPELINE's binding for each
        // (VertexArrayCache$Separate), so a stale slot 0 under a bindingless pipeline NPEs.
        pass.setVertexBuffer(0, null);
        // The MATRICES snippet's bind group declares DynamicTransforms and the RHI requires every
        // bind-group UBO to be set; the fullscreen vertex doesn't read it.
        pass.setUniform("DynamicTransforms", transforms);
        pass.setUniform("_flw_layerColor", colorView, oitSampler);
        pass.setUniform("_flw_layerDepth", depthView, oitSampler);
        framebuffer.bindOitReads(pass, mode, blueNoiseView, oitSampler, noiseSampler);

        pass.draw(3, 1, 0, 0);
    }
}
