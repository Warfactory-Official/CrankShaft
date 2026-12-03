package dev.engine_room.flywheel.backend.engine.terrain;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;

import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;

/**
 * Pluggable translucent-terrain draw strategy invoked at the wavelet OIT producer seam INSTEAD of CrankShaft's own MDI,
 * when a GPU-driven mesh backend is active and a strategy has been registered. The mesh tier is a PEER PRODUCER
 * into the existing OIT chain (not back-to-front sorted); insert OIT frames draw terrain through the MDI producers.
 * Created for the main level's engine and deleted with it. Render thread.
 */
public interface TerrainTranslucentMeshDrawStrategy {
    void prepareCommands(TerrainDrawDispatcher dispatcher);

    void draw(TerrainDrawDispatcher dispatcher, RenderPass pass, OitMode mode, OitFramebuffer framebuffer,
              boolean fading, GpuTextureView lightmapView, GpuTextureView blueNoiseView,
              GpuSampler clampLinear, GpuSampler oitSampler, GpuSampler noiseSampler);

    void delete();
}
