package dev.engine_room.flywheel.impl;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.BackendDebugFlags;
import dev.engine_room.flywheel.backend.NoiseTextures;
import dev.engine_room.flywheel.backend.engine.FabulousCaptures;
import dev.engine_room.flywheel.backend.engine.FabulousLayerTargets;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainDispatchers;
import dev.engine_room.flywheel.compat.main.LoaderLevelEffects;
import dev.engine_room.flywheel.impl.compat.SodiumCompat;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.util.ARGB;
import org.jspecify.annotations.Nullable;

/**
 * Captures clouds and weather before OIT writes translucent depth. Improved Transparency also redirects the
 * item and particle targets and defers the composite until those layers are ready.
 */
public final class FabulousReroute {
    private static final FabulousCaptures CAPTURES = new FabulousCaptures();
    private static boolean active;
    private static boolean capturing;
    private static boolean suppressClouds;
    private static boolean suppressWeather;

    private FabulousReroute() {
    }

    public static void beginLayerWindow() {
        if (active()) {
            FabulousLayerTargets.prepare();
        } else {
            FabulousLayerTargets.delete();
        }
    }

    public static void closeLayerWindow() {
        FabulousLayerTargets.closeWindow();
    }

    /**
     * Fixes the reroute for one level frame, at its transparency-chain query: Sodium's translucent target is the
     * chain's, so a mid-frame flip (terrain dispatcher init failure) must wait for the next frame graph.
     */
    public static boolean latchFrame() {
        active = BackendManagerImpl.isBackendOn()
                && BackendConfig.INSTANCE.terrainMode().compositesTranslucent()
                && (!SodiumCompat.ACTIVE || TerrainDispatchers.isSupported())
                && Minecraft.getInstance().gameRenderer.gameRenderState().useShaderTransparency()
                && !BackendDebugFlags.SKIP_OIT
                && NoiseTextures.BLUE_NOISE != null;
        return active;
    }

    public static boolean active() {
        return active;
    }

    /**
     * At the level's translucent pass, ordinary rendering needs the sky layers only when translucent visuals
     * share the terrain composite. Drawing clouds and weather later would depth-test them against those visuals.
     */
    @Nullable
    public static FabulousCaptures capture(RenderContext context, boolean captureSky) {
        suppressClouds = false;
        suppressWeather = false;
        CAPTURES.clear();
        if (!active() && !captureSky) {
            return null;
        }

        Minecraft mc = Minecraft.getInstance();
        GameRenderState gameState = mc.gameRenderer.gameRenderState();
        if (!active() && gameState.useShaderTransparency()) {
            return null;
        }
        CAPTURES.classic = !active();
        LevelRenderState levelState = gameState.levelRenderState;
        OptionsRenderState optionsState = gameState.optionsRenderState;

        CloudStatus cloudStatus = optionsState.cloudStatus;
        if (LoaderLevelEffects.vanillaOwnsClouds() && cloudStatus != CloudStatus.OFF
                && ARGB.alpha(levelState.cloudColor) > 0) {
            capturing = true;
            try {
                mc.levelRenderer.cloudRenderer()
                                .render(levelState.cloudColor, cloudStatus, levelState.cloudHeight,
                                        optionsState.cloudRange,
                                        levelState.cameraRenderState.pos, levelState.gameTime, context.partialTick());
            } finally {
                capturing = false;
            }
        }

        if (LoaderLevelEffects.vanillaOwnsWeather()) {
            capturing = true;
            try {
                mc.levelRenderer.weatherEffectRenderer()
                                .render(levelState.cameraRenderState.pos, levelState.weatherRenderState);
            } finally {
                capturing = false;
            }
        }

        if (active()) {
            CAPTURES.itemLayerColor = FabulousLayerTargets.itemColorView();
            CAPTURES.itemLayerDepth = FabulousLayerTargets.itemDepthView();
            CAPTURES.particleLayerColor = FabulousLayerTargets.particleColorView();
            CAPTURES.particleLayerDepth = FabulousLayerTargets.particleDepthView();
        }

        if (!CAPTURES.hasAny()) {
            return null;
        }

        int maxQuads = Math.max(CAPTURES.cloudQuads, CAPTURES.rainColumns + CAPTURES.snowColumns);
        RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)
                    .getBuffer(6 * maxQuads);
        return CAPTURES;
    }

    public static void onComposited(boolean composited) {
        suppressClouds = composited && CAPTURES.hasClouds();
        suppressWeather = composited && CAPTURES.hasWeather();
    }

    public static boolean consumeSuppressClouds() {
        if (capturing) {
            return false;
        }
        boolean suppress = suppressClouds;
        suppressClouds = false;
        return suppress;
    }

    public static boolean consumeSuppressWeather() {
        if (capturing) {
            return false;
        }
        boolean suppress = suppressWeather;
        suppressWeather = false;
        return suppress;
    }

    /**
     * Pre-draw seam of {@code CloudRenderer.render}.
     */
    public static boolean captureClouds(GpuBuffer cloudInfo, GpuBuffer cloudFaces, int quadCount, boolean fancy) {
        if (!capturing) {
            return false;
        }
        CAPTURES.cloudInfo = cloudInfo;
        CAPTURES.cloudFaces = cloudFaces;
        CAPTURES.cloudQuads = quadCount;
        CAPTURES.cloudsFancy = fancy;
        CAPTURES.cloudsTransform = RenderSystem.getDynamicUniforms()
                                               .writeTransform(RenderSystem.getModelViewMatrixCopy());
        return true;
    }

    public static boolean captureWeather(GpuBuffer vertices, int rainColumns, int snowColumns) {
        if (!capturing) {
            return false;
        }
        CAPTURES.weatherVertices = vertices;
        CAPTURES.rainColumns = rainColumns;
        CAPTURES.snowColumns = snowColumns;
        CAPTURES.weatherTransform = RenderSystem.getDynamicUniforms()
                                                .writeTransform(RenderSystem.getModelViewMatrixCopy());
        return true;
    }
}
