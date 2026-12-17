package dev.engine_room.flywheel.backend.engine.indirect;

import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorWriter;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import org.jspecify.annotations.Nullable;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.function.Consumer;

/**
 * The Vulkan {@link RawOitPass}: a borrowed producer window recording into {@code cmd}, inside the chain's open
 * rendering. Exactly one mode is non-null. Producers draw with pipelines built for {@code route}, as
 * {@code subpass}'s variant when the window is a render-pass subpass, and write {@code reads} (the chain's
 * transparency reads) and, for inserts, {@code storage} into their descriptors. {@code opaqueView}: the target's
 * opaque depth before production, sampled with {@code opaqueSampler}. Render thread.
 */
public record VkRawOitPass(RawOitTarget target, @Nullable OitMode wavelet, @Nullable OitInsertMode insert,
                           boolean emission, VkCommandBuffer cmd, Route route,
                           VkGraphicsPipeline.@Nullable Subpass subpass, Consumer<VkDescriptorWriter> reads,
                           @Nullable VkMlabBuffers storage, long opaqueView, long opaqueSampler, int depthFormat) {
    /**
     * How a window's attachments are laid out, which fixes the producer pipelines that draw into it.
     */
    public enum Route {
        /**
         * One wavelet stage's own targets.
         */
        SEPARATE,
        /**
         * The folded wavelet targets read locally, or the native graph's subpass of the stage.
         */
        FOLDED,
        /**
         * Depth only: inserts write storage.
         */
        INSERT,
        /**
         * The emission target after the occluding windows.
         */
        EMISSION
    }
}
