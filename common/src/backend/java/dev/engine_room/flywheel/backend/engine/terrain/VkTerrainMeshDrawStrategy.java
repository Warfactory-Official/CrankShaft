package dev.engine_room.flywheel.backend.engine.terrain;

import org.lwjgl.vulkan.VkCommandBuffer;
#if MC >= 26.4
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
#endif

/**
 * Draws the opaque passes in place of the MDI stream. The draws cull in their own task stage against the manager's
 * pyramid and section visibility; the manager dispatches no cull pass for them.
 */
public interface VkTerrainMeshDrawStrategy {
    /** Writes the bound batch's host-side draw tables; once per frame and pass, before the pass's first draw. */
    void prepare(VkTerrainDrawManager manager, int passIndex);

    /** Both phases use the same frame bindings, each with its own open pass. Render thread only. */
    void drawOpaque(VkTerrainDrawManager manager, VkTerrainDrawManager.Frame frame, int passIndex,
                    #if MC >= 26.4 VkGraphicsPipeline.Subpass subpass, #endif VkCommandBuffer cmd);

    void delete();
}
