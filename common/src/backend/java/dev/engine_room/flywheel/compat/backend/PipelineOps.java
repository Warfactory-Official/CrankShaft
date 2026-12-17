package dev.engine_room.flywheel.compat.backend;

#if MC >= 26.3
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
#else
import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
#endif

import java.util.Optional;

/** Pipeline-state construction for the selected Minecraft version; 26.4 takes formats from the pass layout. */
public final class PipelineOps {
    private PipelineOps() {
    }

    public static ColorTargetState colorTarget(Optional<BlendFunction> blend, GpuFormat format, int writeMask) {
        #if MC >= 26.4
        return new ColorTargetState(blend, writeMask);
        #else
        return new ColorTargetState(blend, format, writeMask);
        #endif
    }
}
