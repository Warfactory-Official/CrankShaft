package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import org.joml.Matrix4fc;

/**
 * Borrowed attachments and camera projection for one transparency resolve. The caller keeps them alive until
 * every producer and the resolve finish. Depth contains opaque geometry when production begins.
 * {@code stencil}: the value producers keep to, attaching depth with its stencil; -1 disables masking.
 */
public record RawOitTarget(GpuTextureView color, GpuTextureView depth, int width, int height, Matrix4fc projection,
                           boolean zeroToOne, boolean reverseZ, int stencil) {
}
