package dev.engine_room.flywheel.backend.compile;

import com.mojang.renderpearl.api.GpuFormat;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;

public enum OitMode {
    OFF("", ""),
    DEPTH_RANGE("_FLW_DEPTH_RANGE", "_depth_range"),
    GENERATE_COEFFICIENTS("_FLW_COLLECT_COEFFS", "_generate_coefficients"),
    EVALUATE("_FLW_EVALUATE", "_resolve"),
    ;

    public final String define;
    public final String name;

    OitMode(String define, String name) {
        this.define = define;
        this.name = name;
    }

    public void define(Compilation ctx) {
        if (!define.isEmpty()) {
            ctx.define(define);
        }
        if (this == DEPTH_RANGE && OitFramebuffer.depthBoundsFormat() == GpuFormat.RGBA16_FLOAT) {
            ctx.define("_FLW_DEPTH_BOUNDS_FP16");
        }
    }
}
