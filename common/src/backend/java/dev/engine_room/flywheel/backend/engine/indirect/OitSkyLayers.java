package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.compat.backend.RenderPassOps;
import dev.engine_room.flywheel.lib.memory.FlwMemoryTracker;
import org.joml.Vector4f;

import java.util.Optional;
import java.util.OptionalDouble;

/**
 * Clouds and precipitation each resolve against the opaque world before translucent geometry writes depth.
 * Both the insert and multipass chains sample these layers, so they live until the framebuffer resizes or closes.
 */
abstract class OitSkyLayers {
    protected int lastWidth = -1;
    protected int lastHeight = -1;

    private Layer clouds;
    private Layer weather;

    protected final RenderPass.RenderArea fullArea() {
        return new RenderPass.RenderArea(0, 0, lastWidth, lastHeight);
    }

    public final void prepareCloudsLayer() {
        if (clouds == null) clouds = new Layer("flywheel:oit/clouds_layer", lastWidth, lastHeight);
    }

    public final GpuTextureView cloudsColorView() {
        return clouds.getColorTextureView();
    }

    public final GpuTextureView cloudsDepthView() {
        return clouds.getDepthTextureView();
    }

    public final void seedCloudsDepth(CommandEncoder encoder, GpuTexture mainDepth) {
        clouds.seedDepth(encoder, mainDepth);
    }

    public final RenderPassDescriptor cloudsLayerDescriptor() {
        return clouds.descriptor;
    }

    public final void prepareWeatherLayer() {
        if (weather == null) weather = new Layer("flywheel:oit/weather_layer", lastWidth, lastHeight);
    }

    public final GpuTextureView weatherColorView() {
        return weather.getColorTextureView();
    }

    public final GpuTextureView weatherDepthView() {
        return weather.getDepthTextureView();
    }

    public final void seedWeatherDepth(CommandEncoder encoder, GpuTexture mainDepth) {
        weather.seedDepth(encoder, mainDepth);
    }

    public final RenderPassDescriptor weatherLayerDescriptor() {
        return weather.descriptor;
    }

    protected final void deleteSkyLayers() {
        if (clouds != null) {
            clouds.delete();
            clouds = null;
        }
        if (weather != null) {
            weather.delete();
            weather = null;
        }
    }

    private static final class Layer extends TextureTarget {
        private static final long BYTES_PER_PIXEL = GpuFormat.RGBA8_UNORM.blockSize() + GpuFormat.D32_FLOAT.blockSize();
        private final RenderPassDescriptor descriptor;

        private Layer(String label, int width, int height) {
            #if MC < 26.3
            super(label, width, height, true, GpuFormat.RGBA8_UNORM);
            #else
            super(label, width, height, GpuFormat.RGBA8_UNORM, GpuFormat.D32_FLOAT);
            #endif
            descriptor = RenderPassOps.builder(() -> label)
                    .withColorAttachment(getColorTextureView(), Optional.of(new Vector4f(0.0f)))
                    .withDepthAttachment(getDepthTextureView(), OptionalDouble.empty())
                    .withRenderArea(new RenderPass.RenderArea(0, 0, width, height))
                    .build();
            FlwMemoryTracker._allocGpuMemory(BYTES_PER_PIXEL * width * height);
        }

        private void seedDepth(CommandEncoder encoder, GpuTexture mainDepth) {
            encoder.copyTextureToTexture(mainDepth, getDepthTexture(), 0, 0, 0, 0, 0, width, height);
        }

        private void delete() {
            FlwMemoryTracker._freeGpuMemory(BYTES_PER_PIXEL * width * height);
            destroyBuffers();
        }
    }
}
