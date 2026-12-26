package dev.engine_room.flywheel.impl.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.engine_room.flywheel.backend.compile.NativeOitScope;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.compile.ShaderWarmup;
import dev.engine_room.flywheel.backend.engine.DepthBinOit;
import dev.engine_room.flywheel.backend.engine.NativeOitReplay;
import dev.engine_room.flywheel.backend.engine.OitFrame;
import dev.engine_room.flywheel.backend.engine.SodiumTerrainOitReplay;
import dev.engine_room.flywheel.backend.engine.indirect.OitFramebuffer;
import dev.engine_room.flywheel.backend.engine.indirect.VkFoldedOitReplay;
import dev.engine_room.flywheel.backend.engine.indirect.VkMlabBuffers;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.compat.main.LoaderLevelEffects;
import dev.engine_room.flywheel.impl.compat.LodCompat;
import dev.engine_room.flywheel.impl.compat.SodiumCompat;
import dev.engine_room.flywheel.impl.event.NativeOitLevelFrame;
import dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.WorldBorderRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureManager;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Objects;

/**
 * 26.4: depth bins run vanilla's {@code executeOit} with the engine's producers drawn after vanilla's in every stage,
 * or, without {@link DepthBinOit#VANILLA_PASS}, replay its producers into the engine-owned pass; insert replaces its
 * body, replaying vanilla's accumulate producers (adapted) into the engine's insert passes after vanilla's depth bounds
 * have culled main depth.
 */
@Mixin(LevelRenderer.class)
abstract class LevelRendererNativeOitMixin implements NativeOitReplay {
    @Shadow @Final private GameRenderer gameRenderer;
    @Shadow @Final private TextureManager textureManager;
    @Shadow @Final private OptionsRenderState optionsRenderState;
    @Shadow @Final private LevelRenderState levelRenderState;
    @Shadow @Final private WorldBorderRenderer worldBorderRenderer;
    @Shadow @Final private WeatherEffectRenderer weatherEffectRenderer;
    @Shadow @Final private LevelTargetBundle targets;
    @Shadow @Final private ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections;
    @Shadow public @Nullable GpuSampler chunkLayerSampler;

    @Shadow
    protected abstract boolean shouldRenderClouds();

    @Shadow
    protected abstract void blitClouds(OitStage stage, RenderPass renderPass);

    @Shadow
    protected abstract ChunkSectionsToRender.@Nullable ImprovedFogTextures getImprovedFogTextures();

    @Unique private @Nullable NativeOitLevelFrame flywheel$level;

    @WrapMethod(method = "executeOit(Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;Z)V")
    private void flywheel$ownNativeOit(ChunkSectionsToRender chunks, FeatureRenderDispatcher.PreparedFrame frame,
                                      boolean hasWaterMask, Operation<Void> original) {
        LodCompat.captureTerrainDepth(1);
        VisualizationManagerImpl manager = VisualizationManagerImpl.get(Minecraft.getInstance().level);
        // While ShaderWarmup.pending, frames composite natively until the warm-up returns the engine's programs.
        if (manager == null || ShaderWarmup.pending()) {
            original.call(chunks, frame, hasWaterMask);
        } else {
            if (flywheel$level != null) {
                throw new IllegalStateException("Native OIT frames cannot nest");
            }
            NativeOitLevelFrame level = new NativeOitLevelFrame(chunks, frame, hasWaterMask,
                    () -> original.call(chunks, frame, hasWaterMask));
            flywheel$level = level;
            try {
                manager.renderNativeTranslucentOit(this);
                if (level.bodySkipped()) {
                    // Compat with Fabric rendering: insert skips vanilla's body and its callbacks.
                    LoaderLevelEffects.dispatchNativeOitComplete((LevelRenderer) (Object) this);
                } else if (!level.vanillaRan()) {
                    level.runVanilla(null);
                }
            } finally {
                flywheel$level = null;
            }
        }
        LodCompat.captureTerrainDepth(2);
    }

    // Vanilla's first statement, after every callback injected at its head.
    @Inject(method = "executeOit", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;shouldRenderClouds()Z", ordinal = 0),
            cancellable = true, require = 1)
    private void flywheel$skipInsertBody(CallbackInfo ci) {
        if (flywheel$level != null && flywheel$level.bodySkipped()) ci.cancel();
    }

    @WrapOperation(method = "executeOit", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;executeOit(Lnet/minecraft/client/renderer/oit/OitStage;Lcom/mojang/renderpearl/api/commands/RenderPass;)V"),
            require = 1)
    private void flywheel$drawEngineProducers(FeatureRenderDispatcher.PreparedFrame frame, OitStage stage,
                                              RenderPass pass, Operation<Void> original) {
        original.call(frame, stage, pass);
        if (flywheel$level != null) {
            flywheel$level.drawStage(stage, pass, flywheel$inputs(stage));
        }
    }

    // Engine producers may skip the depth test, so the frame composites through DepthBinOit.composite.
    @WrapOperation(method = "executeOit", at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/commands/RenderPass;draw(IIII)V"),
            slice = @Slice(from = @At(value = "FIELD",
                    target = "Lnet/minecraft/client/renderer/pipeline/RenderPipelines;OIT_COMPOSITE:Lcom/mojang/blaze3d/pipeline/RenderPipeline;")),
            require = 1, allow = 1)
    private void flywheel$composite(RenderPass pass, int vertexCount, int instanceCount, int firstVertex,
                                    int firstInstance, Operation<Void> original) {
        if (flywheel$level == null) original.call(pass, vertexCount, instanceCount, firstVertex, firstInstance);
        else DepthBinOit.composite(pass);
    }

    @Unique
    private DepthBinOit.Inputs flywheel$inputs(OitStage stage) {
        RenderTarget bounds = (stage == OitStage.DEPTH_BOUNDS ? targets.depthBounds : targets.depthBoundsCulled).get();
        return new DepthBinOit.Inputs(bounds.getColorTextureView(),
                targets.transmittance.get(0).get().getColorTextureView(),
                targets.transmittance.get(1).get().getColorTextureView());
    }

    @Override
    public void setTerrain(@Nullable SodiumTerrainOitReplay terrain) {
        NativeOitLevelFrame level = flywheel$level();
        level.terrain = terrain;
        // The engine owns Sodium's translucent terrain this frame; vanilla's body must not draw it again.
        if (terrain != null) SodiumCompat.claimTranslucentTerrain(level.chunks);
    }

    @Override
    public @Nullable SodiumTerrainOitReplay terrain() {
        return flywheel$level().terrain;
    }

    @Override
    public void executeDepthBin(OitFramebuffer framebuffer, DepthBinOit.StageDraw draw) {
        NativeOitLevelFrame level = flywheel$level();
        if (DepthBinOit.VANILLA_PASS) {
            level.runVanilla(draw);
            return;
        }
        level.runEntry();
        RenderTarget main = gameRenderer.mainRenderTarget();
        framebuffer.prepare(main.width, main.height);
        DepthBinOit.run(RenderSystem.getDevice().createCommandEncoder(), framebuffer, main.getColorTextureView(),
                main.getDepthTextureView(), (stage, pass, inputs) -> {
                    if (level.terrain == null) flywheel$replayChunks(stage, pass);
                    flywheel$replayMainFeatures(stage, pass, true);
                    draw.draw(stage, pass, inputs);
                });
    }

    @Override
    public void prepareInsert(OitFramebuffer framebuffer, OitFrame frame) {
        NativeOitLevelFrame level = flywheel$level();
        level.runEntry();
        NativeOitScope.beginFrame();
        RenderTarget main = gameRenderer.mainRenderTarget();
        GpuTextureView boundsTarget;
        GpuTextureView culledTarget;
        if (DepthBinOit.VANILLA_PASS) {
            boundsTarget = targets.depthBounds.get().getColorTextureView();
            culledTarget = targets.depthBoundsCulled.get().getColorTextureView();
        } else {
            framebuffer.prepareBounds(main.width, main.height);
            boundsTarget = framebuffer.depthBoundsView();
            culledTarget = framebuffer.culledBoundsView();
        }
        var builder = RenderPassDescriptor.builder(() -> "flywheel:native_oit/insert_bounds",
                DepthBinOit.INSERT_BOUNDS);
        builder.withAttachment(main.getDepthTextureView());
        GpuTextureView bounds = builder.withAttachmentDontStore(boundsTarget, LevelRenderer.DEPTH_BOUNDS_CLEAR_COLOR);
        builder.withAttachmentDontLoadDontStore(culledTarget);
        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(builder.build())) {
            RenderSystem.bindDefaultUniforms(pass);
            SodiumTerrainOitReplay terrain = level.terrain;
            if (terrain != null) {
                DepthBinOit.draw(pass, null, () -> terrain.replayStage(pass, OitStage.DEPTH_BOUNDS,
                        frame.lightmapView(), frame.loSampler()));
            } else {
                flywheel$replayChunks(OitStage.DEPTH_BOUNDS, pass);
            }
            flywheel$replayMainFeatures(OitStage.DEPTH_BOUNDS, pass, true);
            pass.nextSubpass();
            pass.setUniform(DepthBinOit.DEPTH_BOUNDS_SAMPLER, bounds);
            pass.setPipeline(RenderSystem.getCompiledPipeline(RenderPipelines.BLIT_DEPTH_BOUNDS, pass.activeSubpass()));
            pass.draw(3, 1, 0, 0);
            pass.setPipeline(RenderSystem.getCompiledPipeline(RenderPipelines.OIT_DEPTH_BOUNDS_CULL,
                    pass.activeSubpass()));
            pass.draw(3, 1, 0, 0);
        }
    }

    @Override
    public void replayInsert(RenderPassDescriptor descriptor, OitInsertMode mode, boolean emission,
                             @Nullable VkMlabBuffers storage, OitFrame frame) {
        NativeOitScope.runInsert(mode, emission, storage, () -> {
            // The engine pass's attachments without its creation clears.
            var builder = RenderPassDescriptor.builder(() -> "flywheel:native_oit/insert", descriptor.layout());
            for (var attachment : descriptor.attachments()) builder.withAttachment(attachment.textureView());
            try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder()
                                               .createRenderPass(builder.build(descriptor.renderArea()))) {
                RenderSystem.bindDefaultUniforms(pass);
                // Emission replays main features only: no vanilla terrain or cloud producer is additive. The insert
                // chain draws engine terrain itself.
                if (!emission && flywheel$level().terrain == null) flywheel$replayChunks(OitStage.ACCUMULATE, pass);
                flywheel$replayMainFeatures(OitStage.ACCUMULATE, pass, !emission);
            }
        });
    }

    @Override
    public boolean hasAdditive() {
        return NativeOitScope.hasAdditive();
    }

    @Override
    public boolean supportsInsert() {
        SodiumTerrainOitReplay terrain = flywheel$level().terrain;
        return terrain == null || (VkContext.isVulkanHost()
                ? terrain instanceof VkFoldedOitReplay : terrain.supportsInsert());
    }

    @Unique
    private NativeOitLevelFrame flywheel$level() {
        return Objects.requireNonNull(flywheel$level, "Native OIT replay outside an engine-handled executeOit");
    }

    @Unique
    private void flywheel$replayChunks(OitStage stage, RenderPass pass) {
        NativeOitLevelFrame level = flywheel$level();
        pass.setUniform("WaterMaskSampler", targets.waterMask.get().getColorTextureView(),
                RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
        level.chunks.renderLayers(ChunkSectionLayerGroup.TRANSLUCENT.layers(), chunkLayerSampler, pass,
                textureManager.getTexture(TextureAtlas.LOCATION_BLOCKS).textureView(), gameRenderer.lightmap(),
                getImprovedFogTextures(), levelRenderState.renderWireframeTerrain, stage, level.hasWaterMask);
    }

    @Unique
    private void flywheel$replayMainFeatures(OitStage stage, RenderPass pass, boolean clouds) {
        flywheel$level().prepared.executeOit(stage, pass);
        worldBorderRenderer.render(levelRenderState.worldBorderRenderState, pass, levelRenderState.cameraRenderState.pos,
                optionsRenderState.renderDistance * 16, stage);
        if (!LoaderLevelEffects.renderCustomWeatherOit(levelRenderState, stage, pass)) {
            weatherEffectRenderer.render(levelRenderState.weatherRenderState, pass, stage);
        }
        if (clouds && shouldRenderClouds()) {
            blitClouds(stage, pass);
        }
        LoaderLevelEffects.dispatchNativeOitStage((LevelRenderer) (Object) this, levelRenderState,
                visibleSections, stage, pass);
    }
}
