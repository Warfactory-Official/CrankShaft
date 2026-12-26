package dev.engine_room.flywheel.compat.main;

#if MC >= 26.3
import com.mojang.renderpearl.api.commands.RenderPass;
#endif
#if MC >= 26.3 && MC < 26.4
import com.mojang.renderpearl.api.textures.GpuTextureView;
#endif
#if FABRIC
import dev.engine_room.flywheel.api.event.ReloadLevelRendererCallback;
#else
import dev.engine_room.flywheel.api.event.ReloadLevelRendererEvent;
#endif
#if MC >= 26.3 && FABRIC
import dev.engine_room.flywheel.impl.mixin.fabric.LevelRendererRenderContextAccessor;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
#endif
#if MC >= 26.3 && MC < 26.4
import net.minecraft.client.CloudStatus;
#endif
#if NEOFORGE
import net.minecraft.client.Minecraft;
#endif
import net.minecraft.client.multiplayer.ClientLevel;
#if MC >= 26.3
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
#endif
#if MC >= 26.3 && MC < 26.4
import net.minecraft.client.renderer.oit.OitRenderPassProvider;
#endif
#if MC >= 26.3
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.state.level.LevelRenderState;
#endif
#if MC >= 26.3 && NEOFORGE
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
#endif
#if NEOFORGE
import net.neoforged.neoforge.common.NeoForge;
#endif

#if MC >= 26.3
import java.util.List;
#endif

/**
 * NeoForge's replaceable clouds and weather, and both loaders' callbacks around the level passes the engine replays or
 * reloads. Render thread.
 */
public macro class LoaderLevelEffects {
    void dispatchReloadLevelRendererEvent(byname ClientLevel level) {
        #if FABRIC
        ReloadLevelRendererCallback.EVENT.invoker().onReloadLevelRenderer(level);
        #else
        NeoForge.EVENT_BUS.post(new ReloadLevelRendererEvent(level));
        #endif
    }

    boolean vanillaOwnsClouds() =
            #if NEOFORGE
            Minecraft.getInstance().gameRenderer.gameRenderState().levelRenderState.customCloudsRenderer == null;
            #else
            true;
            #endif

    boolean vanillaOwnsWeather() =
            #if NEOFORGE
            Minecraft.getInstance().gameRenderer.gameRenderState().levelRenderState.customWeatherEffectRenderer == null;
            #else
            true;
            #endif

    #if MC >= 26.3
    boolean renderCustomWeatherOit(byname LevelRenderState level, byname OitStage stage, byname RenderPass pass) =
            #if FABRIC
            false;
            #elif MC >= 26.4
            level.customWeatherEffectRenderer != null
                    && level.customWeatherEffectRenderer.renderSnowAndRain(level, level.weatherRenderState,
                            level.cameraRenderState.pos, stage, pass);
            #else
            level.customWeatherEffectRenderer != null
                    && level.customWeatherEffectRenderer.renderSnowAndRainOit(level, level.weatherRenderState,
                            level.cameraRenderState.pos, stage, pass);
            #endif

    #if MC < 26.4
    boolean renderCustomCloudsOit(byname LevelRenderState level, byname CloudStatus status, byname OitStage stage,
                                  byname GpuTextureView mainDepth,
                                  byname OitRenderPassProvider.Parameters parameters) =
            #if FABRIC
            false;
            #else
            level.customCloudsRenderer != null
                    && level.customCloudsRenderer.renderCloudsOit(level, status,
                            level.cameraRenderState.viewRotationMatrix, stage, mainDepth, parameters);
            #endif
    #endif

    void dispatchNativeOitStage(byname LevelRenderer renderer, byname LevelRenderState level,
                                byname List<SectionRenderDispatcher.RenderSection> visibleSections,
                                byname OitStage stage, byname RenderPass pass) {
        #if NEOFORGE
        NeoForge.EVENT_BUS.post(new RenderLevelStageEvent.OitTranslucent(renderer, level, stage, null,
                level.cameraRenderState.viewRotationMatrix, visibleSections, pass));
        #elif MC >= 26.4
        // 26.4: Fabric wraps each stage's terrain and feature calls inside executeOit, which insert replaces. Draws
        // within one OIT stage are order-independent, so the terrain callbacks follow the replayed terrain.
        var context = ((LevelRendererRenderContextAccessor) renderer).flywheel$renderContext();
        context.setRenderPass(pass);
        context.setOitStage(stage);
        LevelRenderEvents.BEFORE_TRANSLUCENT_TERRAIN.invoker().beforeTranslucentTerrain(context);
        LevelRenderEvents.AFTER_TRANSLUCENT_TERRAIN.invoker().afterTranslucentTerrain(context);
        LevelRenderEvents.AFTER_TRANSLUCENT_FEATURES.invoker().afterTranslucentFeatures(context);
        #endif
    }

    /**
     * After an owned native frame.
     */
    void dispatchNativeOitComplete(byname LevelRenderer renderer) {
        #if FABRIC && MC < 26.4
        LevelRenderEvents.AFTER_TRANSLUCENT_FEATURES.invoker().afterTranslucentFeatures(
                ((LevelRendererRenderContextAccessor) renderer).flywheel$renderContext());
        #endif
    }
    #endif
}
