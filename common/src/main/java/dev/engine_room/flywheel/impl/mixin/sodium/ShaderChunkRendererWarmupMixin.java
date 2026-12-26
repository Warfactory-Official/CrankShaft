package dev.engine_room.flywheel.impl.mixin.sodium;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
#if MC >= 26.3
import dev.engine_room.flywheel.backend.compile.NativeOitPipelines;
import dev.engine_room.flywheel.backend.compile.NativeOitWarmup;
import dev.engine_room.flywheel.backend.compile.OitMode;
#endif
import dev.engine_room.flywheel.backend.compile.TerrainOverlayPipelines;
import dev.engine_room.flywheel.impl.extension.ShaderChunkRendererExtension;
import net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
#if MC >= 26.3
import net.minecraft.client.renderer.oit.OitPipelineSet;
import net.minecraft.client.renderer.oit.OitStage;
import org.jspecify.annotations.Nullable;
#endif
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Mixin(ShaderChunkRenderer.class)
abstract class ShaderChunkRendererWarmupMixin implements ShaderChunkRendererExtension {
    @Shadow @Final private static Map<TerrainRenderPass, RenderPipeline> programs;
    #if MC >= 26.3
    @Shadow @Final private static Map<TerrainRenderPass, OitPipelineSet> oitPrograms;
    @Shadow protected abstract void begin(TerrainRenderPass pass, @Nullable OitStage stage);
    #else
    @Shadow protected abstract void begin(TerrainRenderPass pass);
    #endif
    @Shadow protected abstract void end();

    #if MC >= 26.3
    @Inject(method = "<clinit>", at = @At("TAIL"))
    private static void flywheel$registerNativeDeclarations(CallbackInfo _) {
        NativeOitWarmup.registerDeclarations(() -> oitPrograms.values().forEach(NativeOitPipelines::register));
    }
    #endif

    @Inject(method = "<init>", at = @At("RETURN"))
    private void flywheel$warmNativeTerrain(ChunkVertexType _, CallbackInfo _) {
        #if MC >= 26.3
        // 26.3: create declarations with the owning renderer's actual vertex format before its first pass.
        flywheel$prime();
        #endif
        TerrainOverlayPipelines.registerSodiumBases(this::flywheel$overlayBases);
        #if MC >= 26.3
        NativeOitWarmup.configurationChanged();
        #endif
    }

    @Override
    public void flywheel$prime() {
        // begin compiles with the current compilation parameters, so the programs survive Sodium's next pass.
        for (TerrainRenderPass pass : DefaultTerrainRenderPasses.ALL) {
            #if MC >= 26.3
            begin(pass, null);
            #else
            begin(pass);
            #endif
            end();
        }
        #if MC >= 26.3
        begin(DefaultTerrainRenderPasses.TRANSLUCENT, OitStage.DEPTH_BOUNDS);
        end();
        #endif
    }

    private List<TerrainOverlayPipelines.NativeBase> flywheel$overlayBases() {
        flywheel$prime();
        var bases = new ArrayList<TerrainOverlayPipelines.NativeBase>();
        for (TerrainRenderPass pass : DefaultTerrainRenderPasses.ALL) {
            bases.add(new TerrainOverlayPipelines.NativeBase(programs.get(pass), pass.isTranslucent()));
        }
        #if MC >= 26.3
        OitPipelineSet translucent = oitPrograms.get(DefaultTerrainRenderPasses.TRANSLUCENT);
        for (OitStage stage : OitMode.NATIVE_STAGES) {
            bases.add(new TerrainOverlayPipelines.NativeBase(translucent.getPipeline(stage), true));
        }
        #endif
        return bases;
    }
}
