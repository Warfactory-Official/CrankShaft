package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.core.Vec3i;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;

/**
 * Explicit producer view. The matrix maps render-origin-relative world coordinates to the target's raw clip
 * coordinates. Camera is absolute world position; the origin is shared with the view matrix. Callers own the
 * target, depth snapshots, OIT state and complementary host/main coverage predicate. Render thread, borrowed for
 * one submission.
 */
public record FarLayerView(Matrix4fc viewProjection, Vec3 camera, Vec3i renderOrigin,
                           int width, int height, boolean zeroToOne, boolean reverseZ,
                           boolean hardwareZeroToOne) {
    /**
     * Takes the device's clip depth convention.
     */
    public FarLayerView(Matrix4fc viewProjection, Vec3 camera, Vec3i renderOrigin,
                        int width, int height, boolean zeroToOne, boolean reverseZ) {
        this(viewProjection, camera, renderOrigin, width, height, zeroToOne, reverseZ,
                RenderSystem.getDevice().getDeviceInfo().isZZeroToOne());
    }
}
