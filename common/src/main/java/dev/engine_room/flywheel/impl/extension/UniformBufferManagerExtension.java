package dev.engine_room.flywheel.impl.extension;

import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.util.FogParameters;

public interface UniformBufferManagerExtension {
    /**
     * Render thread, at the seam that cancels Sodium's own terrain draw: refreshes Sodium's per-frame terrain
     * uniforms and publishes them with the camera split to {@code GuestTerrainGate}.
     */
    void flywheel$publish(ChunkRenderMatrices matrices, FogParameters fog, CameraTransform camera);
}
