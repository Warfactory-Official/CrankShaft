package dev.engine_room.flywheel.backend.engine;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;

import dev.engine_room.flywheel.backend.compile.OitInsertMode;
#if MC >= 26.4
import net.minecraft.client.renderer.oit.OitStage;
#else
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;
#endif

/**
 * Replays Sodium's live TRANSLUCENT terrain geometry into the flywheel OIT producer passes -- the live-arena
 * analogue of {@link ChunkTranslucentReplay}. Rather than a CPU repack of Sodium's translucent geometry to vanilla
 * BLOCK + a synthesized {@code ChunkSectionsToRender}, T4 reads Sodium's live {@code CompactChunkVertex}
 * arena (the same arena the opaque T2 path reads) and decodes it GPU-side, with no repack.
 *
 * <p>OIT is order-independent, so Sodium's per-section translucent sort (an INDEX-only permutation) is bypassed:
 * a sequential quad index over the unsorted vertex range yields identical geometry. The implementation lives in
 * {@code TerrainDrawDispatcher} (which owns the Sodium-arena handles + the per-region/per-section batch captured at
 * the opaque seam); this interface is the thread-down handle the OIT seam invokes once per producer mode.
 */
public interface SodiumTerrainOitReplay {
    /**
     * Build the translucent command streams on the GPU (cull against the current OIT-target depth), ONCE per frame,
     * BEFORE any OIT producer pass opens -- compute cannot run inside a RenderPass. The GPU-driven (INDIRECT) path runs
     * the cull/build compute tail here; the CPU per-section (instancing) path no-ops. {@code depthView} is the
     * OIT target's depth (= the depth the producers test against), with its dimensions. {@code insert}: this frame's
     * chain is the single-pass insert chain ({@link #replayInsert}), known before the call.
     */
    void prepareCull(GpuTextureView depthView, int width, int height, boolean insert);

    #if MC >= 26.4
    /**
     * Replay the captured translucent sections as {@code stage}'s producer inside vanilla's Improved Transparency
     * pass, at {@code stage.subpass()}; the pass keeps its depth-bounds and bin inputs bound. Invoked once per stage
     * on the render thread, after {@link #prepareCull}.
     */
    void replayStage(RenderPass pass, OitStage stage, GpuTextureView lightmapView, GpuSampler clampLinear);
    #else
    /**
     * Replay the captured translucent sections into an open OIT producer pass (depthRange / coefficients /
     * accumulate). Invoked once per mode; only the bound pipeline + sampler set differ. Mirrors
     * {@link ChunkTranslucentReplay#replay}'s signature so the seam threads it identically. On the GPU-driven path
     * this issues glMultiDrawElementsIndirectCount over the streams {@link #prepareCull} built.
     */
    void replay(RenderPass pass, OitMode mode, OitFramebuffer framebuffer,
                GpuTextureView lightmapView, GpuTextureView blueNoiseView,
                GpuSampler clampLinear, GpuSampler oitSampler, GpuSampler noiseSampler);
    #endif

    /**
     * Replay into one of a shaderpack guest's OIT producer passes. The guest owns the framebuffer (its program
     * binds it) and the pack's own translucent shading. {@code pass} is 0 depth range, 1 coefficients, 2 evaluate,
     * or 3 deferred material capture;
     * {@code producer} is the claimed terrain pipeline for that pass. Called on the render thread.
     */
    default void replayGuest(RenderPipeline _, int _, GpuTextureView _, GpuSampler _) {
    }

    /**
     * Whether this replay supports the insert (single-geometry-pass) OIT path: true for the Sodium arena (the MDI
     * stream, the mesh-shader strategy and the CPU per-section batch all have insert twins). A {@code false} keeps the
     * whole frame on the wavelet chain. Default {@code false} (the VK / no-op impls).
     */
    default boolean supportsInsert() {
        return false;
    }

    /**
     * Replay the captured translucent sections into an open INSERT producer pass (one call, no OIT-read samplers):
     * the MDI streams or the per-section batch draw with a {@code chunkSodiumMlab} insert pipeline (a registered mesh
     * strategy draws via its {@code drawInsert} instead), writing the per-pixel sample SSBOs the chain raw-bound. Only invoked when
     * {@link #supportsInsert()} is {@code true}.
     */
    default void replayInsert(RenderPass _, OitInsertMode _, GpuTextureView _,
                              GpuSampler _) {
    }
}
