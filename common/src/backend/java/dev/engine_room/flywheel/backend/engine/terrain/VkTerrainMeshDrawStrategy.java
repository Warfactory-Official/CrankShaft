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

    #if MC >= 26.4
    /** {@code subpass}: the open pass's subpass, which the draws' pipelines bind as a variant of. */
    void drawOpaque(VkTerrainDrawManager manager, int passIndex, VkGraphicsPipeline.Subpass subpass,
                    VkCommandBuffer cmd);
    #else
    void drawOpaque(VkTerrainDrawManager manager, int passIndex, int colorFormat, VkCommandBuffer cmd);
    #endif

    void delete();
}
