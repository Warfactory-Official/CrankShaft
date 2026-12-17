package dev.engine_room.flywheel.compat.backend;

#if MC >= 26.4
import com.mojang.blaze3d.pipeline.RenderPipeline;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
#endif

/** Restores snippets 26.4 removed from {@code RenderPipelines}. */
public macro class RenderPipelinesOps {
    #if MC >= 26.4
    static RenderPipeline.Snippet RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET =
            RenderPipeline.builder(RenderPipelines.MATRICES_FOG_SNIPPET).withBindGroupLayout(BindGroupLayouts.LIGHTING)
                          .buildSnippet();
    #endif
}
