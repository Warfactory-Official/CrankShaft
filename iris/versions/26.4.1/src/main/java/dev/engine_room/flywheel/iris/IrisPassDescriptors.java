package dev.engine_room.flywheel.iris;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

/**
 * Iris builds the same single-subpass layout and immutable attachment list for recurring targets.
 * Retain just those parts on the render thread. Labels and render areas belong to the current call.
 */
public final class IrisPassDescriptors {
    // Bound the cache because mip clears can use temporary views. Probe adjacent slots so a pair of recurring targets
    // with the same hash can coexist.
    private static final Pass[] PASSES = new Pass[256];

    private IrisPassDescriptors() {
    }

    public static RenderPassDescriptor describe(Supplier<String> label, List<GpuTextureView> colors,
                                                @Nullable GpuTextureView depth, RenderPass.RenderArea area,
                                                Operation<RenderPassDescriptor> original) {
        int hash = System.identityHashCode(depth);
        for (int i = 0; i < colors.size(); i++) {
            hash = 31 * hash + System.identityHashCode(colors.get(i));
        }

        int start = (hash ^ (hash >>> 16)) & (PASSES.length - 1);
        int index = start;
        for (int probe = 0; probe < 4; probe++) {
            index = (start + probe) & (PASSES.length - 1);
            var pass = PASSES[index];
            if (pass == null) break;
            if (pass.matches(colors, depth)) {
                return new RenderPassDescriptor(label, pass.layout, pass.attachments, area);
            }
        }

        var descriptor = original.call(label, colors, depth, area);
        PASSES[index] = new Pass(colors.size(), descriptor.layout(), descriptor.attachments());
        return descriptor;
    }

    public static void clear() {
        Arrays.fill(PASSES, null);
    }

    private record Pass(int colorCount, RenderPassLayout layout, List<RenderPassDescriptor.Attachment> attachments) {
        boolean matches(List<GpuTextureView> colors, @Nullable GpuTextureView depth) {
            if (colorCount != colors.size()) return false;
            var storedDepth = attachments.size() == colorCount ? null : attachments.getLast().textureView();
            if (storedDepth != depth) return false;
            for (int i = 0; i < colorCount; i++) {
                if (attachments.get(i).textureView() != colors.get(i)) return false;
            }
            return true;
        }
    }
}
