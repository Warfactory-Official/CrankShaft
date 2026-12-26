package dev.engine_room.flywheel.impl.mixin.sodium;

import dev.engine_room.flywheel.backend.compile.NativeOitPipelines;
import dev.engine_room.flywheel.backend.compile.NativeOitWarmup;
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.compile.TerrainOverlayPipelines;
import dev.engine_room.flywheel.impl.extension.ShaderChunkRendererExtension;
import net.caffeinemc.mods.sodium.client.SodiumClientMod;
import net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.shader.ShaderCompilationParameters;
import net.caffeinemc.mods.sodium.client.render.chunk.shader.SodiumTerrainPipelines;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;

// Sodium 0.9.4+mc26.4 creates programs in SodiumTerrainPipelines, cached per compilation parameter record and never
// cleared, so a program created here is the instance its passes draw with.
@Mixin(ShaderChunkRenderer.class)
abstract class ShaderChunkRendererWarmupMixin implements ShaderChunkRendererExtension {
    // The latest renderer's vertex type: the one Sodium's next passes compile with.
    @Unique
    private static ChunkVertexType flywheel$vertexType;
    @Unique
    private static boolean flywheel$declared;

    @Shadow
    @Final
    protected ChunkVertexType vertexType;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void flywheel$warmNativeTerrain(ChunkVertexType _, CallbackInfo _) {
        flywheel$vertexType = vertexType;
        if (!flywheel$declared) {
            flywheel$declared = true;
            NativeOitWarmup.registerDeclarations(() -> flywheel$programs(flywheel$vertexType)
                    .forEach(program -> NativeOitPipelines.register(program.pipeline())));
        }
        TerrainOverlayPipelines.registerSodiumBases(() -> flywheel$programs(vertexType));
        NativeOitWarmup.configurationChanged();
    }

    @Override
    public void flywheel$prime() {
        flywheel$programs(vertexType);
    }

    /**
     * Every program Sodium's passes can request under the current fog shape and Improved Transparency (Sodium's
     * clouds-in-fog key; switching it recreates the renderer): improved fog and the water mask change between frames.
     */
    @Unique
    private static List<TerrainOverlayPipelines.NativeBase> flywheel$programs(ChunkVertexType vertexType) {
        boolean spherical = SodiumClientMod.options().performance.useSphericalRenderFog;
        boolean transparency = Minecraft.getInstance().gameRenderer.useImprovedTransparency();
        var programs = new ArrayList<TerrainOverlayPipelines.NativeBase>();
        for (TerrainRenderPass pass : DefaultTerrainRenderPasses.ALL) {
            for (var stage : OitMode.nativeStages(pass.isTranslucent() && transparency)) {
                for (int flags = 0; flags < 4; flags++) {
                    boolean waterMask = (flags & 1) != 0;
                    boolean fog = (flags & 2) != 0;
                    var parameters = new ShaderCompilationParameters(pass, stage, fog, transparency, waterMask,
                            spherical, vertexType);
                    var pipeline = SodiumTerrainPipelines.compileProgram(parameters);
                    programs.add(new TerrainOverlayPipelines.NativeBase(pipeline, pass.isTranslucent()));
                }
            }
        }
        return programs;
    }
}
