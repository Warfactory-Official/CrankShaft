package dev.engine_room.flywheel.impl.compat;

import dev.engine_room.flywheel.backend.compile.NativeLayerSource;
import org.jspecify.annotations.Nullable;

/**
 * DH renderer-local state of its native water layer draw. Render thread only.
 */
public interface NativeWaterRenderer {
    /**
     * Requests what the layer draw needs; whether it is built.
     */
    boolean flywheel$waterReady();

    /**
     * Vulkan: the native transparent pipeline as the layer rebuilds it; null before its first draw.
     */
    @Nullable NativeLayerSource flywheel$layerSource();
}
