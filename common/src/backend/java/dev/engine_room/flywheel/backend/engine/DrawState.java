package dev.engine_room.flywheel.backend.engine;

import dev.engine_room.flywheel.api.material.DepthTest;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.material.Transparency;
import dev.engine_room.flywheel.api.material.WriteMask;

import java.util.Locale;

/**
 * The fixed-function state a material's draw pipeline bakes besides its programs.
 */
public record DrawState(Transparency transparency, DepthTest depthTest, boolean depthWrite, boolean colorWrite,
                        boolean cull, boolean polygonOffset) {
    private static final int DEPTH_TESTS = DepthTest.values().length;
    private static final int WRITE_MASKS = WriteMask.values().length;
    private static final DrawState[] STATES = new DrawState[Transparency.values().length * DEPTH_TESTS * WRITE_MASKS * 4];

    public static DrawState of(Material material) {
        var transparency = material.transparency();
        var depthTest = material.depthTest();
        var writeMask = material.writeMask();
        boolean cull = material.backfaceCulling();
        boolean polygonOffset = material.polygonOffset();
        int index = transparency.ordinal() * DEPTH_TESTS + depthTest.ordinal();
        index = index * WRITE_MASKS + writeMask.ordinal();
        index = index * 4 + (cull ? 2 : 0) + (polygonOffset ? 1 : 0);
        var state = STATES[index];
        if (state == null) {
            state = new DrawState(transparency, depthTest, writeMask.depth(), writeMask.color(), cull, polygonOffset);
            STATES[index] = state;
        }
        return state;
    }

    public String cacheName() {
        return "_" + transparency.name().toLowerCase(Locale.ROOT) + "_" + depthTest.name().toLowerCase(Locale.ROOT)
                + (depthWrite ? "_dw" : "") + (colorWrite ? "" : "_nc") + (cull ? "_cull" : "")
                + (polygonOffset ? "_po" : "");
    }
}
