package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.backend.engine.terrain.VkTerrainMeshDrawStrategy;
import dev.engine_room.flywheel.backend.engine.terrain.VkTerrainTranslucentMeshDrawStrategy;
#if MC >= 26.3
import dev.engine_room.flywheel.backend.engine.indirect.VkNativeOitPass;
import org.jspecify.annotations.Nullable;
#endif

import java.util.List;

/**
 * The Vulkan mesh terrain tier's pipelines built from one {@link VkPrograms}: installed with
 * {@link VkPrograms#registerMeshTerrain}, created and deleted with each program set.
 */
public interface VkMeshTerrainPrograms {
    /**
     * Loading/configuration warm-up job: every pipeline the selected backend's terrain draws request into
     * {@code colorFormat} under the selected insert modes (none: wavelet), both sampled on the render thread. A warm-up
     * worker while the render thread waits.
     */
    void warm(int colorFormat, List<OitInsertMode> insertModes);

    #if MC >= 26.3
    /**
     * Native render-pass preparation of the selected terrain producers for one pass. Render thread.
     */
    void warmNative(VkNativeOitPass pass, @Nullable OitInsertMode insert);
    #endif

    /**
     * A new opaque draw strategy over these pipelines; its owner deletes it before releasing the program set. Render
     * thread.
     */
    VkTerrainMeshDrawStrategy opaqueStrategy();

    /**
     * A new translucent draw strategy over these pipelines; its owner deletes it before releasing the program set.
     * Render thread.
     */
    VkTerrainTranslucentMeshDrawStrategy translucentStrategy();

    /**
     * With the program set, after its warm-up jobs joined. Render thread.
     */
    void delete();
}
