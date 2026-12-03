package dev.engine_room.flywheel.backend.engine.indirect;

import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.OitMode;
import org.jspecify.annotations.Nullable;

/**
 * A borrowed producer window. Exactly one mode is non-null. {@code emission}: the window after the occluding passes,
 * the wavelet coefficients or the finished inserts, where only emissive producers draw, through
 * {@link RawOitShaders#appendEmission}. Call {@link #bind()} after host setup and before drawing: it restores this
 * pass's targets, depth/blend state, read textures and insert storage. Render thread.
 */
public record RawOitPass(RawOitTarget target, @Nullable OitMode wavelet, @Nullable OitInsertMode insert,
                         boolean emission, int opaqueDepth, Runnable bindings) {
    public void bind() {
        bindings.run();
    }
}
