package dev.engine_room.flywheel.backend.engine.terrain;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;

import dev.engine_room.flywheel.backend.compile.OitMode;
#if MC < 26.4
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;
#endif

/**
 * Pluggable translucent-terrain draw strategy invoked at the OIT producer seam INSTEAD of CrankShaft's own MDI,
 * when a GPU-driven mesh backend is active and a strategy has been registered. The mesh tier is a PEER PRODUCER
 * into the existing OIT chain (not back-to-front sorted); insert OIT frames draw terrain through the MDI producers.
 * Created for the main level's engine and deleted with it. Render thread.
 */
public interface TerrainTranslucentMeshDrawStrategy {
    void prepareCommands(TerrainDrawDispatcher dispatcher);

    #if MC >= 26.4
    /**
     * {@code mode}'s depth-bin producer inside vanilla's Improved Transparency pass, which binds the stage's inputs.
     */
    void draw(TerrainDrawDispatcher dispatcher, RenderPass pass, OitMode mode, boolean fading,
              GpuTextureView lightmapView, GpuSampler clampLinear);
    #else
    void draw(TerrainDrawDispatcher dispatcher, RenderPass pass, OitMode mode, OitFramebuffer framebuffer,
              boolean fading, GpuTextureView lightmapView, GpuTextureView blueNoiseView,
              GpuSampler clampLinear, GpuSampler oitSampler, GpuSampler noiseSampler);
    #endif

    void delete();
}
