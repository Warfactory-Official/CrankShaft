package dev.engine_room.flywheel.backend.compile;

import com.mojang.renderpearl.api.GpuFormat;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;
#if MC >= 26.3
import net.minecraft.client.renderer.oit.OitStage;
#endif

public enum OitMode {
    OFF("", ""),
    DEPTH_RANGE("_FLW_DEPTH_RANGE", "_depth_range"),
    GENERATE_COEFFICIENTS("_FLW_COLLECT_COEFFS", "_generate_coefficients"),
    EVALUATE("_FLW_EVALUATE", "_resolve"),
    ;

    public static final int COUNT = values().length;
    // Shared iteration order. Producer slots start at ordinal 1 because OFF has no draw.
    public static final OitMode[] PRODUCERS = {DEPTH_RANGE, GENERATE_COEFFICIENTS, EVALUATE};
    #if MC >= 26.3
    public static final OitStage[] NATIVE_STAGES = OitStage.values();
    #if MC >= 26.4
    private static final OitStage[] NON_OIT = {null};

    /** The non-OIT terrain pipeline uses a single null stage. Treat the returned array as read-only. */
    public static OitStage[] nativeStages(boolean oit) {
        return oit ? NATIVE_STAGES : NON_OIT;
    }
    #endif
    #endif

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
