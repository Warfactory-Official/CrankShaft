package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.api.Flywheel;
import dev.engine_room.flywheel.backend.BackendRecovery;
import dev.engine_room.flywheel.backend.NoiseTextures;
import dev.engine_room.flywheel.backend.engine.indirect.MeshVisualDrawManager;
import dev.engine_room.flywheel.backend.glsl.ShaderSources;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.VkPipelineCaches;
import dev.engine_room.flywheel.lib.model.Models;
import dev.engine_room.flywheel.lib.util.AnimatedSprites;
import dev.engine_room.flywheel.lib.util.RendererReloadCache;
import dev.engine_room.flywheel.lib.util.ResourceReloadHolder;
import net.minecraft.server.packs.resources.ResourceManager;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

public final class FlwPrograms {
    public static final Logger LOGGER = LogManager.getLogger(Flywheel.ID + "/backend/shaders");

    public static ShaderSources SOURCES;

    private FlwPrograms() {
    }

    public static void reload(ResourceManager manager) {
        ShaderWarmup.invalidated();
        RenderPipelineCompiler.reset();
        MeshVisualDrawManager.reset();
        TerrainOverlayPipelines.clear();
        BackendRecovery.beginReload();
        ProgramAvailability.beginReload();
        Models.invalidate();
        RendererReloadCache.onReloadLevelRenderer();
        AnimatedSprites.clear();
        ResourceReloadHolder.onEndClientResourceReload();
        #if MC < 26.3
        MojImportPreprocessor.clearImportContents();
        #endif
        var sources = new ShaderSources(manager);
        SOURCES = sources;

        if (VkContext.isVulkanHost()) {
            VkPipelineCaches.initialize();
            // Vulkan host: publish the VK program set. GlCompat MUST NOT be referenced -- no GL context on a Vulkan host.
            if (VkCaps.DYNAMIC_RENDERING_NEGOTIATED && VkCaps.PUSH_DESCRIPTOR_NEGOTIATED) VkPrograms.reload(sources);
        } else {
            InstancingPrograms.setInstance(null);
            IndirectPrograms.setInstance(null);
            FarPrograms.setInstance(null);
            InstancingPrograms.reload();
            IndirectPrograms.reload(sources);
            FarPrograms.reload(sources);
        }

        NoiseTextures.reload(manager);
    }
}
