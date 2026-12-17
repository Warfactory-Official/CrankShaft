package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.backend.engine.indirect.RawOitTarget;
import org.joml.Vector4f;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * A LoD host's translucent water, drawn once per frame with the host's own pipeline state over its opaque depth, for
 * every transparency window to emit as one layer: premultiplied colour with coverage, and the nearest water depth.
 * Render thread, outside any render pass.
 */
public final class NativeWaterLayer implements AutoCloseable {
    public static final GpuFormat COLOR_FORMAT = GpuFormat.RGBA16_FLOAT;
    private @Nullable GpuTexture color;
    private @Nullable GpuTexture depth;
    private @Nullable GpuTextureView colorView;
    private @Nullable GpuTextureView depthView;

    /**
     * Starts this frame's layer over {@code target}: no colour, over a copy of its opaque depth.
     */
    public void begin(RawOitTarget target) {
        var opaque = target.depth().texture();
        int width = target.width(), height = target.height();
        var device = RenderSystem.getDevice();
        if (depth == null || depth.getWidth(0) != width || depth.getHeight(0) != height
                || depth.getFormat() != opaque.getFormat()) {
            close();
            int usage = GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST;
            color = device.createTexture("flywheel:native_water_color", usage, COLOR_FORMAT, width, height, 1, 1);
            depth = device.createTexture("flywheel:native_water_depth", usage, opaque.getFormat(), width, height, 1, 1);
            colorView = device.createTextureView(color);
            depthView = device.createTextureView(depth);
        }
        var encoder = device.createCommandEncoder();
        encoder.copyTextureToTexture(opaque, depth, 0, 0, 0, 0, 0, width, height);
        encoder.clearColorTexture(color, new Vector4f(0));
    }

    public GpuTextureView color() {
        return Objects.requireNonNull(colorView);
    }

    public GpuTextureView depth() {
        return Objects.requireNonNull(depthView);
    }

    @Override
    public void close() {
        if (colorView != null) {
            colorView.close();
            depthView.close();
            color.close();
            depth.close();
        }
        color = depth = null;
        colorView = depthView = null;
    }
}
