package dev.engine_room.flywheel.api.visual;

/**
 * A visual that can keep its instances and light registrations when the render origin moves.
 * Visuals without this interface are deleted and created again.
 */
public interface RenderOriginAwareVisual extends Visual {
    /**
     * Called on a visual worker after the context has switched to the new origin, before the
     * normal frame update. Refresh cached relative coordinates, including inactive parts.
     * Instances that are always posed by the frame update may defer their writes to that update.
     *
     * @param partialTick the interpolation fraction for this frame
     */
    void onRenderOriginChanged(float partialTick);
}
