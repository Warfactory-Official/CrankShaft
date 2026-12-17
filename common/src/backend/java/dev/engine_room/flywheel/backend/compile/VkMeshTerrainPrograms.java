package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.backend.engine.terrain.VkTerrainMeshDrawStrategy;
import dev.engine_room.flywheel.backend.engine.terrain.VkTerrainTranslucentMeshDrawStrategy;
#if MC >= 26.4
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
#elif MC >= 26.3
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
    #if MC >= 26.4
    /**
     * 26.4: {@code opaque} names the engine terrain pass the opaque draws bind their variant for, resolved on the
     * render thread; translucent producers are built for their vanilla OIT subpass, insert producers draw under
     * dynamic rendering.
     */
    void warm(int colorFormat, VkGraphicsPipeline.Subpass opaque, List<OitInsertMode> insertModes);
    #else
    void warm(int colorFormat, List<OitInsertMode> insertModes);
    #endif

    #if MC >= 26.4
    /**
     * 26.4: the depth-range producers with their variant for {@code bounds}, the native insert frame's depth-bounds
     * pass. Render thread.
     */
    void warmInsertBounds(VkGraphicsPipeline.Subpass bounds);
    #elif MC >= 26.3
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
