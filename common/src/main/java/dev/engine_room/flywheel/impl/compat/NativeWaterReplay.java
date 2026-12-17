package dev.engine_room.flywheel.impl.compat;

import dev.engine_room.flywheel.backend.engine.far.NativeLayerDraws;
import dev.engine_room.flywheel.backend.engine.far.NativeWaterLayer;
import dev.engine_room.flywheel.backend.engine.indirect.RawOitPass;

/**
 * Native LoD translucent draws, preflighted before their host relinquishes its ordinary colour pass.
 */
public sealed interface NativeWaterReplay {
    /**
     * Requests every shader needed by the selected OIT graph; called on the render thread before ownership changes.
     */
    boolean ready();

    /**
     * A GL host replayed into every producer window.
     */
    non-sealed interface Windows extends NativeWaterReplay {
        /**
         * Replays the original host draw commands into one producer pass, preserving native material shading.
         */
        void draw(RawOitPass pass);
    }

    /**
     * A host drawn once per frame into the {@link NativeWaterLayer} with its own pipeline state, which every window
     * then emits.
     */
    non-sealed interface Layer extends NativeWaterReplay {
        /**
         * GL: runs the host's translucent draw, which {@link NativeLodWater#drawLayer} retargets.
         */
        void draw();

        /**
         * Vulkan: runs the host's translucent draw outside any pass, capturing it; render thread, before any window
         * opens.
         */
        NativeLayerDraws capture();
    }
}
