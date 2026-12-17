package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.backend.engine.terrain.TerrainMeshDrawStrategy;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainTranslucentMeshDrawStrategy;

/**
 * The GL mesh terrain tiers' programs built from one {@link IndirectPrograms}: installed with
 * {@link IndirectPrograms#registerMeshTerrain}, created and deleted with each program set.
 */
public interface GlMeshTerrainPrograms {
    /**
     * Loading/configuration warm-up: every program the current backend's terrain draws request, nothing when it
     * draws no mesh terrain. Render thread.
     */
    void warm();

    /**
     * A new native opaque draw strategy over these programs; its owner deletes it before releasing the program set.
     * Render thread.
     */
    TerrainMeshDrawStrategy opaqueStrategy();

    /**
     * A new native translucent draw strategy over these programs; its owner deletes it before releasing the program
     * set. Render thread.
     */
    TerrainTranslucentMeshDrawStrategy translucentStrategy();

    #if MC < 26.3
    /**
     * A new shader-pack guest draw strategy over these programs, Iris 1.11 present; its owner deletes it before
     * releasing the program set. Render thread.
     */
    TerrainMeshDrawStrategy guestStrategy();
    #endif

    /**
     * With the program set. Render thread.
     */
    void delete();
}
