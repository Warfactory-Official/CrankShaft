package dev.engine_room.flywheel.backend.engine;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * The 26.3 render pass builder over 26.4 layouts: one subpass, color attachments in order, then depth. Equal format
 * lists share one layout, so their pipelines share one compiled variant.
 */
public final class PassBuilder {
    private static final Map<List<GpuFormat>, RenderPassLayout> LAYOUTS = new ConcurrentHashMap<>();

    private final Supplier<String> label;
    private final List<GpuTextureView> colors = new ArrayList<>(4);
    private final List<@Nullable Vector4fc> colorClears = new ArrayList<>(4);
    private @Nullable GpuTextureView depth;
    private OptionalDouble depthClear = OptionalDouble.empty();
    private RenderPass.@Nullable RenderArea area;

    public PassBuilder(Supplier<String> label) {
        this.label = label;
    }

    public static RenderPassLayout layout(List<GpuFormat> formats) {
        return LAYOUTS.computeIfAbsent(List.copyOf(formats), key -> RenderPassLayout.simple("flywheel:" + key,
                key.getFirst(), key.subList(1, key.size()).toArray(GpuFormat[]::new)));
    }

    /**
     * The 26.3 {@code CommandEncoder.createRenderPass} overloads: one color attachment, then an optional depth
     * attachment; a null {@code area} covers the color attachment.
     */
    public static RenderPass open(CommandEncoder encoder, Supplier<String> label, GpuTextureView color,
                                  Optional<Vector4fc> clearColor, @Nullable GpuTextureView depth,
                                  OptionalDouble clearDepth, RenderPass.@Nullable RenderArea area) {
        var builder = new PassBuilder(label).withColorAttachment(color, clearColor).withDepthAttachment(depth,
                clearDepth);
        if (area != null) builder.withRenderArea(area);
        return encoder.createRenderPass(builder.build());
    }

    public PassBuilder withColorAttachment(GpuTextureView view) {
        return withColorAttachment(view, Optional.empty());
    }

    public PassBuilder withColorAttachment(GpuTextureView view, Optional<Vector4fc> clear) {
        colors.add(view);
        colorClears.add(clear.orElse(null));
        return this;
    }

    public PassBuilder withDepthAttachment(GpuTextureView view) {
        return withDepthAttachment(view, OptionalDouble.empty());
    }

    /** {@code view}: null leaves the pass without depth. */
    public PassBuilder withDepthAttachment(@Nullable GpuTextureView view, OptionalDouble clear) {
        depth = view;
        depthClear = clear;
        return this;
    }

    public PassBuilder withRenderArea(RenderPass.RenderArea area) {
        this.area = area;
        return this;
    }

    public RenderPassDescriptor build() {
        var formats = new ArrayList<GpuFormat>(colors.size() + 1);
        for (var color : colors) formats.add(color.texture().getFormat());
        if (depth != null) formats.add(depth.texture().getFormat());
        var builder = RenderPassDescriptor.builder(label, layout(formats));
        for (int i = 0; i < colors.size(); i++) {
            var clear = colorClears.get(i);
            if (clear == null) builder.withAttachment(colors.get(i));
            else builder.withAttachment(colors.get(i), clear);
        }
        if (depth != null) {
            if (depthClear.isPresent()) builder.withAttachment(depth, (float) depthClear.getAsDouble());
            else builder.withAttachment(depth);
        }
        return area == null ? builder.build() : builder.build(area);
    }
}
