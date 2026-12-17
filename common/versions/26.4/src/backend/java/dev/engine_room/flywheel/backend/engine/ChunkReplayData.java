package dev.engine_room.flywheel.backend.engine;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.backend.compile.NativeOitPipelines;
import dev.engine_room.flywheel.backend.compile.NativeOitWarmup;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.VkNativeOitPipelines;
import dev.engine_room.flywheel.backend.vk.VkContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Vanilla translucent chunks replayed into an engine-owned OIT pass through vanilla's own OIT terrain pipelines
 * (insert passes adapt them in {@code NativeOitScope}). The engine draws them only while vanilla Improved
 * Transparency is off, from inside the classic translucent-terrain seam, whose vanilla arguments {@link #begin}
 * supplies. Render thread only.
 */
public final class ChunkReplayData {
    private static @Nullable Context context;

    private ChunkReplayData() {
    }

    /**
     * The seam's vanilla terrain arguments, valid until {@link #end}; {@code waterMask}: vanilla's water mask target,
     * read when {@code hasWaterMask}.
     */
    public static void begin(Context seam) {
        if (context != null) throw new IllegalStateException("Chunk replay seams cannot nest");
        context = seam;
    }

    public static void end() {
        context = null;
    }

    public static GpuTextureView textureView() {
        return Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS).textureView();
    }

    public static void replay(RenderPass pass, ChunkSectionsToRender sections, OitStage stage) {
        Context seam = Objects.requireNonNull(context, "Vanilla chunk replay outside the translucent-terrain seam");
        if (seam.hasWaterMask()) {
            pass.setUniform("WaterMaskSampler", seam.waterMask(),
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
        }
        // Vanilla's OIT variants ignore wireframe.
        sections.renderLayers(ChunkSectionLayerGroup.TRANSLUCENT.layers(), seam.sampler(), pass, textureView(),
                Minecraft.getInstance().gameRenderer.lightmap(), seam.improvedFog(), false, stage,
                seam.hasWaterMask());
    }

    /**
     * Warm-up inside the owning compile batch: the producers depth bins draw in their OIT subpasses.
     */
    public static void warmDepthBins() {
        for (OitStage stage : OitStage.values()) {
            for (RenderPipeline pipeline : translucentProducers(stage)) {
                RenderSystem.getCompiledPipeline(pipeline, DepthBinOit.subpass(stage));
            }
        }
    }

    /**
     * Warm-up inside the owning compile batch and insert feature: the accumulate producers adapted for the insert
     * chain's producer pass.
     */
    public static void warmInsert(OitInsertMode mode) {
        boolean vulkan = VkContext.isVulkanHost();
        var subpass = NativeOitWarmup.insertSubpass(!vulkan);
        for (RenderPipeline pipeline : translucentProducers(OitStage.ACCUMULATE)) {
            if (vulkan) VkNativeOitPipelines.precompileInsert(pipeline, mode, false, subpass);
            else NativeOitPipelines.precompileInsert(pipeline, mode, false, subpass);
        }
    }

    // Every fog and water-mask state the seam can pass; multi-draw follows vanilla's terrain path selection.
    private static List<RenderPipeline> translucentProducers(OitStage stage) {
        boolean improvedFog = Minecraft.getInstance().gameRenderer.gameRenderState().optionsRenderState.improvedFog;
        boolean multiDraw = RenderSystem.isMultidrawIndirectAvailable();
        List<RenderPipeline> result = new ArrayList<>();
        for (boolean cloudsInFog : improvedFog ? new boolean[]{false, true} : new boolean[]{false}) {
            for (boolean waterMask : new boolean[]{false, true}) {
                result.add(ChunkSectionLayer.TRANSLUCENT.pipeline(multiDraw, improvedFog, cloudsInFog, false, stage,
                        waterMask));
            }
        }
        return result;
    }

    public record Context(GpuSampler sampler, ChunkSectionsToRender.@Nullable ImprovedFogTextures improvedFog,
                          boolean hasWaterMask, GpuTextureView waterMask) {
    }
}
