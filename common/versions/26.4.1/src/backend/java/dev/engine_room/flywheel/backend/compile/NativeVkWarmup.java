package dev.engine_room.flywheel.backend.compile;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import dev.engine_room.flywheel.backend.engine.DepthBinOit;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Prepares the selected native Vulkan variants: depth bins -> the engine producers of the depth-bin subpasses, and
 * vanilla's producers there without {@link DepthBinOit#VANILLA_PASS}; insert -> vanilla's depth-bounds preparation and
 * the adapted accumulate producers of the insert passes.
 */
final class NativeVkWarmup {
    private NativeVkWarmup() {
    }

    static void precompileSelected(@Nullable OitInsertMode insert) {
        VkAsyncBuilds.warm(() -> precompile(insert));
    }

    private static void precompile(@Nullable OitInsertMode insert) {
        NativeVkEngineWarmup.Snapshot engine = NativeVkEngineWarmup.snapshot();
        List<RenderPipeline> declarations = NativeOitPipelines.registeredPipelines();
        if (insert == null) {
            engine.warmDepthBins();
            if (!DepthBinOit.VANILLA_PASS) precompileDepthBinReplay(declarations);
            return;
        }
        NativeOitWarmup.precompileInsertBounds(declarations);
        var producer = NativeOitWarmup.insertSubpass(false);
        var emission = NativeOitWarmup.emissionSubpass();
        for (RenderPipeline base : declarations) {
            if (NativeOitProducers.stage(base.getShaderDefines()) != OitMode.EVALUATE) continue;
            VkNativeOitPipelines.precompileInsert(base, insert, false, producer);
            VkNativeOitPipelines.precompileInsert(base, insert, true, emission);
        }
        engine.warmInsert(insert, emission);
    }

    /** Vanilla compiles its producers only for its own pass, not for the engine-owned one they replay into. */
    private static void precompileDepthBinReplay(List<RenderPipeline> declarations) {
        for (RenderPipeline pipeline : declarations) {
            OitMode mode = NativeOitProducers.stage(pipeline.getShaderDefines());
            if (mode != null) RenderSystem.getCompiledPipeline(pipeline, DepthBinOit.subpass(DepthBinOit.stage(mode)));
        }
    }
}
