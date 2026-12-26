package dev.engine_room.flywheel.impl.mixin;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.backend.engine.ChunkReplayData;
import dev.engine_room.flywheel.backend.engine.indirect.ClassicSky;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.impl.LevelFrame;
import dev.engine_room.flywheel.impl.compat.DistantHorizonsCompat;
import dev.engine_room.flywheel.impl.compat.LodCompat;
import dev.engine_room.flywheel.impl.compat.SodiumCompat;
import dev.engine_room.flywheel.impl.event.LevelRenderPassScope;
import dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Preserves classic transparency ordering while yielding the caller-owned pass at the translucent terrain seam.
 * The scoped pass propagates the replacement from the inner method's argument to the outer resource local.
 */
@Mixin(LevelRenderer.class)
abstract class LevelRendererFabulousLayersMixin {
    @Shadow
    @Final
    private LevelTargetBundle targets;
    @Unique
    private RenderPass flywheel$classicPass;

    @WrapOperation(method = "render",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher;prepareFrame(Lnet/minecraft/client/renderer/SubmitNodeStorage;)Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;"),
            require = 1)
    private FeatureRenderDispatcher.PreparedFrame flywheel$captureLevelFrame(
            FeatureRenderDispatcher dispatcher, SubmitNodeStorage storage,
            Operation<FeatureRenderDispatcher.PreparedFrame> original) {
        LevelFrame.submits(storage);
        return original.call(dispatcher, storage);
    }

    @WrapOperation(method = LevelFrame.MAIN_PASS_TASK,
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/LevelRenderer;executeClassicTransparency(Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender$ImprovedFogTextures;Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;Lcom/mojang/renderpearl/api/commands/RenderPass;Z)V"),
            require = 1)
    private void flywheel$scopeClassicPass(LevelRenderer renderer, ChunkSectionsToRender chunks,
                                           ChunkSectionsToRender.@Nullable ImprovedFogTextures fog,
                                           FeatureRenderDispatcher.PreparedFrame frame, RenderPass pass,
                                           boolean waterMask, Operation<Void> original,
                                           @Local LocalRef<RenderPass> callerPass) {
        flywheel$classicPass = pass;
        try {
            original.call(renderer, chunks, fog, frame, pass, waterMask);
        } finally {
            ClassicSky.end();
            callerPass.set(flywheel$classicPass);
            flywheel$classicPass = null;
        }
    }

    @WrapWithCondition(method = "executeClassicTransparency", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/CloudRenderer;render(Lnet/minecraft/client/CloudStatus;Lcom/mojang/renderpearl/api/commands/RenderPass;)V"))
    private boolean flywheel$drawClouds(CloudRenderer _, CloudStatus _, RenderPass _) {
        return !ClassicSky.clouds();
    }

    @WrapWithCondition(method = "executeClassicTransparency", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/WeatherEffectRenderer;render(Lnet/minecraft/client/renderer/state/level/WeatherRenderState;Lcom/mojang/renderpearl/api/commands/RenderPass;Lnet/minecraft/client/renderer/oit/OitStage;)V"))
    private boolean flywheel$drawWeather(WeatherEffectRenderer _, WeatherRenderState _, RenderPass _, OitStage _) {
        return !ClassicSky.weather();
    }

    @WrapOperation(method = "executeClassicTransparency",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;renderGroup(Lnet/minecraft/client/renderer/chunk/ChunkSectionLayerGroup;Lcom/mojang/renderpearl/api/commands/RenderPass;Lcom/mojang/renderpearl/api/textures/GpuSampler;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender$ImprovedFogTextures;ZZ)V"),
            require = 1)
    private void flywheel$runOitAtTranslucentTerrain(ChunkSectionsToRender chunks, ChunkSectionLayerGroup group,
                                               RenderPass pass, GpuSampler sampler, GpuTextureView atlas,
                                               ChunkSectionsToRender.@Nullable ImprovedFogTextures fog,
                                               boolean wireframe, boolean waterMask, Operation<Void> original,
                                               @Local(argsOnly = true) LocalRef<RenderPass> methodPass) {
        VisualizationManagerImpl manager = VisualizationManagerImpl.get(Minecraft.getInstance().level);
        if (manager == null && !DistantHorizonsCompat.ACTIVE) {
            original.call(chunks, group, pass, sampler, atlas, fog, wireframe, waterMask);
            return;
        }
        var continuation = LevelRenderPassScope.suspend(pass);
        LodCompat.captureTerrainDepth(1);
        boolean sodium = SodiumCompat.ACTIVE;
        boolean composited = false;
        if (manager != null) {
            if (sodium) {
                SodiumCompat.renderTranslucentTerrain(manager, chunks, sampler);
            } else if (chunks instanceof ChunkSectionsToRender.DrawIndirect indirect
                    && indirect.drawGroupsPerLayer.get(ChunkSectionLayer.TRANSLUCENT).isEmpty()
                    && !VkContext.isVulkanHost()) {
                // An empty terrain group alone must not start a GL composite. Other producers still use this seam.
                composited = manager.renderTranslucentOit(null, sampler);
            } else {
                // 26.4: engine replays draw vanilla's translucent chunks through renderLayers with this seam's state.
                ChunkReplayData.begin(new ChunkReplayData.Context(sampler, atlas, fog, waterMask,
                        targets.waterMask.get().getColorTextureView()));
                composited = manager.renderTranslucentOit(chunks, sampler);
                ChunkReplayData.end();
            }
        }
        RenderPass resumed = LevelRenderPassScope.resume(continuation, DistantHorizonsCompat.ACTIVE);
        methodPass.set(resumed);
        flywheel$classicPass = resumed;
        if (sodium || !composited) {
            original.call(chunks, group, resumed, sampler, atlas, fog, wireframe, waterMask);
        }
        if (DistantHorizonsCompat.ACTIVE) {
            resumed.close();
            LodCompat.captureTerrainDepth(2);
            resumed = LevelRenderPassScope.resume(continuation);
            methodPass.set(resumed);
            flywheel$classicPass = resumed;
        }
    }
}
