package dev.engine_room.flywheel.impl.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.backend.engine.terrain.GuestTerrainGate;
import dev.engine_room.flywheel.impl.compat.DistantHorizonsCompat;
import dev.engine_room.flywheel.impl.compat.LodCompat;
import dev.engine_room.flywheel.impl.compat.SodiumCompat;
import dev.engine_room.flywheel.impl.event.LevelRenderPassScope;
import dev.engine_room.flywheel.impl.event.RenderContextImpl;
import dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.OptionsRenderState;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Gives Sodium terrain and engine solid features closed-pass intervals, preserving the outer resource local and
 * the solid method's argument. NeoForge's stage events consume that same updated argument. The engine's interval runs
 * once per frame: after solid, or after the improved-fog sky blit when vanilla draws one.
 */
@Mixin(value = LevelRenderer.class, priority = 1001)
abstract class LevelRendererSolidPassMixin {
    @Shadow @Final private OptionsRenderState optionsRenderState;

    @Unique
    private RenderPass flywheel$solidPass;
    @Unique
    private boolean flywheel$afterSkyBlit;

    @Shadow
    protected abstract boolean shouldRenderSky();

    @WrapOperation(method = "*",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/LevelRenderer;executeSolid(Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender$ImprovedFogTextures;Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;Lcom/mojang/renderpearl/api/commands/RenderPass;Z)V"),
            require = 1)
    private void flywheel$scopeSolidPass(LevelRenderer renderer, ChunkSectionsToRender chunks,
                                         ChunkSectionsToRender.@Nullable ImprovedFogTextures fog,
                                         FeatureRenderDispatcher.PreparedFrame frame, RenderPass pass,
                                         boolean waterMask, Operation<Void> original,
                                         @Local LocalRef<RenderPass> callerPass) {
        Minecraft minecraft = Minecraft.getInstance();
        VisualizationManagerImpl manager = VisualizationManagerImpl.get(minecraft.level);
        if (manager == null && !DistantHorizonsCompat.ACTIVE) {
            original.call(renderer, chunks, fog, frame, pass, waterMask);
            return;
        }
        flywheel$solidPass = pass;
        try {
            original.call(renderer, chunks, fog, frame, pass, waterMask);
            if (manager != null) {
                // 26.4: improved fog blits the sky right after solid, over every pixel still at sky depth, which
                // would erase engine draws without depth writes. The engine draws after it, as upstream's draw point
                // follows the sky.
                if (optionsRenderState.improvedFog && shouldRenderSky()) flywheel$afterSkyBlit = true;
                else flywheel$solidPass = flywheel$engineInterval(renderer, flywheel$solidPass, manager);
            }
        } finally {
            callerPass.set(flywheel$solidPass);
            flywheel$solidPass = null;
        }
    }

    @WrapOperation(method = "*",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/LevelRenderer;blitSky(Lcom/mojang/renderpearl/api/commands/RenderPass;Lcom/mojang/renderpearl/api/textures/GpuSampler;)V"),
            require = 1)
    private void flywheel$engineAfterSky(LevelRenderer renderer, RenderPass pass, GpuSampler sampler,
                                         Operation<Void> original, @Local LocalRef<RenderPass> callerPass) {
        original.call(renderer, pass, sampler);
        if (!flywheel$afterSkyBlit) return;
        flywheel$afterSkyBlit = false;
        callerPass.set(flywheel$engineInterval(renderer, pass,
                VisualizationManagerImpl.get(Minecraft.getInstance().level)));
    }

    @Unique
    private static RenderPass flywheel$engineInterval(LevelRenderer renderer, RenderPass pass,
                                                      VisualizationManagerImpl manager) {
        return LevelRenderPassScope.afterSolid(pass, manager, RenderContextImpl.captureCurrent(renderer,
                Minecraft.getInstance().level, RenderSystem.getModelViewStack()));
    }

    @WrapOperation(method = "executeSolid",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;executeSolid(Lcom/mojang/renderpearl/api/commands/RenderPass;)V"),
            require = 1)
    private void flywheel$captureOpaqueDepth(FeatureRenderDispatcher.PreparedFrame frame, RenderPass pass,
                                             Operation<Void> original,
                                             @Local(argsOnly = true) LocalRef<RenderPass> methodPass) {
        if (DistantHorizonsCompat.ACTIVE) {
            // 26.3: texture copies require a closed frontend pass.
            var continuation = LevelRenderPassScope.suspend(pass);
            LodCompat.captureTerrainDepth(0);
            pass = LevelRenderPassScope.resume(continuation);
            methodPass.set(pass);
            flywheel$solidPass = pass;
        }
        original.call(frame, pass);
    }

    @WrapOperation(method = "executeSolid",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;renderGroup(Lnet/minecraft/client/renderer/chunk/ChunkSectionLayerGroup;Lcom/mojang/renderpearl/api/commands/RenderPass;Lcom/mojang/renderpearl/api/textures/GpuSampler;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender$ImprovedFogTextures;ZZ)V"),
            require = 1)
    private void flywheel$prepareSodiumTerrain(ChunkSectionsToRender chunks, ChunkSectionLayerGroup group,
                                               RenderPass pass, GpuSampler sampler, GpuTextureView atlas,
                                               ChunkSectionsToRender.@Nullable ImprovedFogTextures fog,
                                               boolean wireframe, boolean waterMask, Operation<Void> original,
                                               @Local(argsOnly = true) LocalRef<RenderPass> methodPass) {
        VisualizationManagerImpl manager = VisualizationManagerImpl.get(Minecraft.getInstance().level);
        if (!SodiumCompat.ACTIVE || manager == null) {
            original.call(chunks, group, pass, sampler, atlas, fog, wireframe, waterMask);
            return;
        }
        LevelRenderPassScope.requireSupported(manager);
        if (!GuestTerrainGate.enabled()) {
            // 26.3: mode OFF only withdraws the CPU registry; it needs no extra pass boundary.
            SodiumCompat.renderOpaqueTerrain(manager, chunks);
            original.call(chunks, group, pass, sampler, atlas, fog, wireframe, waterMask);
            return;
        }
        var continuation = LevelRenderPassScope.suspend(pass);
        SodiumCompat.renderOpaqueTerrain(manager, chunks);
        RenderPass resumed = LevelRenderPassScope.resume(continuation);
        methodPass.set(resumed);
        flywheel$solidPass = resumed;
        // 26.3: dispatch the carrier and surrounding mod hooks even when its native draw is already owned.
        original.call(chunks, group, resumed, sampler, atlas, fog, wireframe, waterMask);
    }
}
