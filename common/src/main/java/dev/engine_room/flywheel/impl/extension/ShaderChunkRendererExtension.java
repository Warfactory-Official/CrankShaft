package dev.engine_room.flywheel.impl.extension;

/**
 * Implemented on Sodium's {@code ShaderChunkRenderer}.
 */
public interface ShaderChunkRendererExtension {
    /**
     * Creates Sodium's terrain programs for its current compilation parameters, which it otherwise replaces at its
     * next pass: on construction, and on a Sodium option change those parameters follow. Render thread.
     */
    void flywheel$prime();
}
