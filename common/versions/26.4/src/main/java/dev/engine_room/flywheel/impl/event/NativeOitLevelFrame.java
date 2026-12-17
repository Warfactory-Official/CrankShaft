package dev.engine_room.flywheel.impl.event;

import com.mojang.renderpearl.api.commands.RenderPass;
import dev.engine_room.flywheel.backend.engine.DepthBinOit;
import dev.engine_room.flywheel.backend.engine.SodiumTerrainOitReplay;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.oit.OitStage;
import org.jspecify.annotations.Nullable;

/**
 * One engine-handled {@code executeOit}, until the engine chain returns. Depth bins run vanilla's body once with the
 * engine's producers in every stage; insert runs only the callbacks injected ahead of the body and replays its
 * producers instead. Render thread only.
 */
public final class NativeOitLevelFrame {
    public final ChunkSectionsToRender chunks;
    public final FeatureRenderDispatcher.PreparedFrame prepared;
    public final boolean hasWaterMask;
    private final Runnable vanilla;
    public @Nullable SodiumTerrainOitReplay terrain;
    private DepthBinOit.@Nullable StageDraw stageDraw;
    private boolean vanillaRan;
    private boolean bodySkipped;

    /** {@code vanilla}: vanilla's {@code executeOit} body, run by {@link #runVanilla}. */
    public NativeOitLevelFrame(ChunkSectionsToRender chunks, FeatureRenderDispatcher.PreparedFrame prepared,
                               boolean hasWaterMask, Runnable vanilla) {
        this.chunks = chunks;
        this.prepared = prepared;
        this.hasWaterMask = hasWaterMask;
        this.vanilla = vanilla;
    }

    /** Vanilla's body with {@code draw} after its producers of each stage; {@code null} adds none. */
    public void runVanilla(DepthBinOit.@Nullable StageDraw draw) {
        enter();
        stageDraw = draw;
        vanilla.run();
        stageDraw = null;
    }

    /** Only the callbacks injected ahead of vanilla's body (Distant Horizons composites its LoDs there). */
    public void runEntry() {
        enter();
        bodySkipped = true;
        vanilla.run();
    }

    private void enter() {
        if (vanillaRan) throw new IllegalStateException("Vanilla executeOit already ran this frame");
        vanillaRan = true;
    }

    public boolean vanillaRan() {
        return vanillaRan;
    }

    public boolean bodySkipped() {
        return bodySkipped;
    }

    /** Inside vanilla's body, after its producers of {@code stage}. */
    public void drawStage(OitStage stage, RenderPass pass, DepthBinOit.Inputs inputs) {
        if (stageDraw != null) stageDraw.draw(stage, pass, inputs);
    }
}
