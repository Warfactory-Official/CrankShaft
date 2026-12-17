package dev.engine_room.flywheel.backend.engine.terrain;

import com.mojang.renderpearl.api.textures.GpuSampler;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.OitMode;
#if MC < 26.4
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;
#endif
import dev.engine_room.flywheel.backend.engine.indirect.VkMlabBuffers;
import org.lwjgl.vulkan.VkCommandBuffer;

public interface VkTerrainTranslucentMeshDrawStrategy {
    void prepareCull(VkTerrainDrawManager manager, GpuTexture oitDepth, int width, int height);

    #if MC >= 26.4
    /**
     * {@code mode}'s depth-bin producer inside vanilla's Improved Transparency pass; inputs come from
     * {@code VkNativeOitPass.writeInputs}.
     */
    void draw(VkTerrainDrawManager manager, OitMode mode, VkCommandBuffer cmd, boolean fading,
              GpuTextureView lightmapView, GpuSampler clampLinear);
    #else
    void draw(VkTerrainDrawManager manager, OitMode mode, VkCommandBuffer cmd, OitFramebuffer framebuffer,
              boolean fading,
              GpuTextureView lightmapView, GpuTextureView blueNoiseView, GpuSampler clampLinear, GpuSampler oitSampler,
              GpuSampler noiseSampler, boolean localRead);
    #endif

    void drawMlab(VkTerrainDrawManager manager, OitInsertMode oitMode,
                  VkCommandBuffer cmd, boolean fading, VkMlabBuffers mlab, GpuTextureView lightmapView,
                  GpuSampler clampLinear);

    void delete();
}
