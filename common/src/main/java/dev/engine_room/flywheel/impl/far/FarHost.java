package dev.engine_room.flywheel.impl.far;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;

/**
 * A LoD renderer's opaque targets and depth convention, mid-frame.
 *
 * @param color          null where the host's shaderpack writes its own colour targets (a DH API render definition)
 * @param viewToHostClip camera view space (the main model view's) to the host's clip space
 * @param stencil        the stencil value of pixels the host may draw over, or -1 for no stencil test
 */
public record FarHost(@Nullable GpuTextureView color, GpuTextureView depth, int width, int height,
                      Matrix4fc viewToHostClip, boolean zeroToOne, boolean reverseZ, int stencil) {
}
