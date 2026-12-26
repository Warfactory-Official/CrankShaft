package dev.engine_room.flywheel.backend.engine;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor.Attachment;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Supplier;

/**
 * The 26.3 render pass builder over 26.4 layouts: one subpass, color attachments in order, then depth. Equal format
 * lists share one layout, so their pipelines share one compiled variant.
 */
public final class PassBuilder {
    // One row per first format. Column zero denotes an absent second attachment.
    private static final int STRIDE = GpuFormat.values().length + 1;
    private static final AtomicReferenceArray<RenderPassLayout> SIMPLE_LAYOUTS =
            new AtomicReferenceArray<>((STRIDE - 1) * STRIDE);
    private static final Map<List<GpuFormat>, RenderPassLayout> LAYOUTS = new ConcurrentHashMap<>();
    private static final Vector4fc NO_COLOR = new Vector4f();

    private final Supplier<String> label;
    private @Nullable GpuTextureView color;
    private @Nullable Vector4fc colorClear;
    private @Nullable List<GpuTextureView> colors;
    private @Nullable List<@Nullable Vector4fc> colorClears;
    private @Nullable GpuTextureView depth;
    private OptionalDouble depthClear = OptionalDouble.empty();
    private RenderPass.@Nullable RenderArea area;

    public PassBuilder(Supplier<String> label) {
        this.label = label;
    }

    public static RenderPassLayout layout(List<GpuFormat> formats) {
        if (formats.size() == 1) return layout(formats.getFirst(), null);
        if (formats.size() == 2) return layout(formats.getFirst(), formats.get(1));
        return LAYOUTS.computeIfAbsent(List.copyOf(formats), PassBuilder::createLayout);
    }

    private static RenderPassLayout layout(GpuFormat first, @Nullable GpuFormat second) {
        int slot = first.ordinal() * STRIDE + (second == null ? 0 : second.ordinal() + 1);
        var cached = SIMPLE_LAYOUTS.get(slot);
        if (cached != null) return cached;
        var created = createLayout(second == null ? List.of(first) : List.of(first, second));
        var existing = SIMPLE_LAYOUTS.compareAndExchange(slot, null, created);
        return existing == null ? created : existing;
    }

    private static RenderPassLayout createLayout(List<GpuFormat> formats) {
        return RenderPassLayout.simple("flywheel:" + formats, formats.getFirst(),
                formats.subList(1, formats.size()).toArray(GpuFormat[]::new));
    }

    /**
     * The 26.3 {@code CommandEncoder.createRenderPass} overloads: one color attachment, then an optional depth
     * attachment; a null {@code area} covers the color attachment.
     */
    public static RenderPass open(CommandEncoder encoder, Supplier<String> label, GpuTextureView color,
                                  Optional<Vector4fc> clearColor, @Nullable GpuTextureView depth,
                                  OptionalDouble clearDepth, RenderPass.@Nullable RenderArea area) {
        return encoder.createRenderPass(singleColor(label, color, clearColor.orElse(null), depth, clearDepth, area));
    }

    public PassBuilder withColorAttachment(GpuTextureView view) {
        return withColorAttachment(view, Optional.empty());
    }

    public PassBuilder withColorAttachment(GpuTextureView view, Optional<Vector4fc> clear) {
        if (color == null) {
            color = view;
            colorClear = clear.orElse(null);
            return this;
        }
        if (colors == null) {
            colors = new ArrayList<>(RenderPassLayout.MAX_COLOR_ATTACHMENTS);
            colorClears = new ArrayList<>(RenderPassLayout.MAX_COLOR_ATTACHMENTS);
            colors.add(color);
            colorClears.add(colorClear);
        }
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
        if (colors == null) return singleColor(label, color, colorClear, depth, depthClear, area);
        var formats = new ArrayList<GpuFormat>(colors.size() + 1);
        for (int i = 0; i < colors.size(); i++) formats.add(colors.get(i).texture().getFormat());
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

    // The common color-only, depth-only and color/depth passes need no intermediate attachment lists.
    // ClearValue snapshots the supplied vector at build time just like RenderPassDescriptor.Builder.
    private static RenderPassDescriptor singleColor(Supplier<String> label, @Nullable GpuTextureView color,
                                                      @Nullable Vector4fc colorClear, @Nullable GpuTextureView depth,
                                                      OptionalDouble depthClear, RenderPass.@Nullable RenderArea area) {
        var first = color != null ? color : depth;
        var firstFormat = first.texture().getFormat();
        var secondFormat = color != null && depth != null ? depth.texture().getFormat() : null;
        if (area == null) area = new RenderPass.RenderArea(first);
        List<Attachment> attachments;
        if (color == null) {
            attachments = List.of(depthAttachment(depth, depthClear));
        } else {
            var clear = colorClear == null ? null : new Attachment.ClearValue(colorClear, 0, (byte) 0);
            var attachment = new Attachment(color, true, true, clear);
            attachments = depth == null ? List.of(attachment) : List.of(attachment, depthAttachment(depth, depthClear));
        }
        return new RenderPassDescriptor(label, layout(firstFormat, secondFormat), attachments, area);
    }

    private static Attachment depthAttachment(GpuTextureView depth, OptionalDouble depthClear) {
        var clear = depthClear.isPresent()
                ? new Attachment.ClearValue(NO_COLOR, (float) depthClear.getAsDouble(), (byte) 0) : null;
        return new Attachment(depth, true, true, clear);
    }
}
