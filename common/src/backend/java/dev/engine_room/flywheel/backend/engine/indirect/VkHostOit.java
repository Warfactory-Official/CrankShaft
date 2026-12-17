package dev.engine_room.flywheel.backend.engine.indirect;

import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import org.jspecify.annotations.Nullable;

import java.util.function.Consumer;

/**
 * A LoD host's own Vulkan transparency resolve over its targets, run by the active Vulkan backend's chains, as
 * {@link RawOitChain} runs on GL. Render thread, outside any render pass.
 */
public final class VkHostOit {
    private static @Nullable VkOitRenderer renderer;

    private VkHostOit() {
    }

    static void register(VkOitRenderer current) {
        renderer = current;
    }

    static void unregister(VkOitRenderer current) {
        if (renderer == current) renderer = null;
    }

    /**
     * Whether a resolve can run: a Vulkan backend is active and its opaque snapshot is built.
     */
    public static boolean ready() {
        return renderer != null && VkOitProducers.snapshotReady();
    }

    /**
     * Resolves {@code producer}'s windows over {@code target} in {@code mode}'s chain (wavelet or depth bins when
     * null); {@code emission}: the producers include emissive ones.
     */
    public static void render(RawOitTarget target, @Nullable OitInsertMode mode, boolean emission,
                              Consumer<VkRawOitPass> producer) {
        renderer.renderHost(target, mode, emission, producer);
    }
}
