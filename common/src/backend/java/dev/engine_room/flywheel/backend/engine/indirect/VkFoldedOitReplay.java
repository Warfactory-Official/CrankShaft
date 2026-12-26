package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.renderpearl.api.textures.GpuSampler;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.OitMode;
import org.lwjgl.vulkan.VkCommandBuffer;

public interface VkFoldedOitReplay {
    /** Whether the captured terrain has any candidates for this frame's cull. */
    boolean hasGeometry();

    #if MC < 26.4
    void replayFolded(VkCommandBuffer cmd, OitMode mode, OitFramebuffer framebuffer, GpuTextureView lightmapView,
                      GpuTextureView blueNoiseView, GpuSampler clampLinear, GpuSampler oitSampler,
                      GpuSampler noiseSampler);
    #endif

    #if MC < 26.4
    /**
     * Whether {@link #replayMlab} needs no compile where no warm-up built its pipeline; builds it in the background.
     */
    boolean requestMlab(OitInsertMode mode);
    #endif

    void replayMlab(VkCommandBuffer cmd, OitInsertMode oitMode,
                    VkMlabBuffers mlab, GpuTextureView lightmapView, GpuSampler clampLinear);
}
