package dev.engine_room.flywheel.backend.engine.terrain;

/**
 * Draws terrain passes from the dispatcher's bound batch in place of the MDI stream: the native mesh tier's opaque
 * passes ({@link TerrainDrawDispatcher#installMeshDrawStrategies}), or every pass of the shader-pack mesh guest
 * ({@link TerrainDrawDispatcher#installGuestMeshDrawStrategy}). Render thread.
 */
public interface TerrainMeshDrawStrategy {
    /**
     * {@code passIndex}: 0 solid, 1 cutout; the guest's translucent producer passes follow from 2.
     */
    void draw(TerrainDrawDispatcher dispatcher, int passIndex);

    void delete();
}
