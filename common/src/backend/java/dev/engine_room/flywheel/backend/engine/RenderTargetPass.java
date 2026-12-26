package dev.engine_room.flywheel.backend.engine;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.compat.backend.RenderPassOps;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * One render-thread pass over a color and depth target, optionally writing a second color attachment.
 * The descriptor can be submitted again while all its views and the render area stay the same.
 */
public final class RenderTargetPass {
    private final Supplier<String> label;
    private final Optional<Vector4fc> secondClear;
    private GpuTextureView color;
    private GpuTextureView depth;
    private @Nullable GpuTextureView second;
    private int width;
    private int height;
    private RenderPassDescriptor descriptor;

    public RenderTargetPass(Supplier<String> label) {
        this(label, null);
    }

    public RenderTargetPass(Supplier<String> label, @Nullable Vector4fc secondClear) {
        this.label = label;
        this.secondClear = Optional.ofNullable(secondClear);
    }

    public RenderPassDescriptor descriptor(GpuTextureView color, GpuTextureView depth, int width, int height) {
        return descriptor(color, depth, width, height, null);
    }

    public RenderPassDescriptor descriptor(GpuTextureView color, GpuTextureView depth, int width, int height,
                                           @Nullable GpuTextureView second) {
        if (this.color == color && this.depth == depth && this.second == second
                && this.width == width && this.height == height) {
            return descriptor;
        }

        var builder = RenderPassOps.builder(label).withColorAttachment(color);
        if (second != null) builder.withColorAttachment(second, secondClear);
        descriptor = builder.withDepthAttachment(depth)
                            .withRenderArea(new RenderPass.RenderArea(0, 0, width, height))
                            .build();
        this.color = color;
        this.depth = depth;
        this.second = second;
        this.width = width;
        this.height = height;
        return descriptor;
    }
}
