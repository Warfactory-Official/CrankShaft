package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.renderpearl.api.commands.CommandEncoder;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.util.ARGB;

/**
 * Vanilla prepares clouds and weather before classic transparency but draws them after translucent terrain.
 * Capture them against the original opaque depth before the composite writes its nearest translucent depth.
 * The level renderer scopes the captures to its classic pass on the render thread.
 */
public final class ClassicSky {
    private static boolean vanillaClouds;
    private static boolean vanillaWeather;
    private static boolean clouds;
    private static boolean weather;

    private ClassicSky() {
    }

    public static void begin(boolean ownsClouds, boolean ownsWeather) {
        vanillaClouds = ownsClouds;
        vanillaWeather = ownsWeather;
    }

    public static boolean active() {
        return vanillaClouds || vanillaWeather;
    }

    public static void prepare(CommandEncoder encoder, OitFramebuffer framebuffer) {
        var minecraft = Minecraft.getInstance();
        var game = minecraft.gameRenderer;
        var state = game.gameRenderState();
        var level = state.levelRenderState;
        var status = state.optionsRenderState.cloudStatus;
        var depth = game.mainRenderTarget().getDepthTexture();
        if (vanillaClouds && status != CloudStatus.OFF && ARGB.alpha(level.cloudColor) > 0) {
            framebuffer.prepareCloudsLayer();
            framebuffer.seedCloudsDepth(encoder, depth);
            try (var pass = encoder.createRenderPass(framebuffer.cloudsLayerDescriptor())) {
                minecraft.levelRenderer.cloudRenderer().render(status, pass);
            }
            clouds = true;
        }
        var precipitation = level.weatherRenderState;
        if (vanillaWeather && (!precipitation.rainColumns.isEmpty() || !precipitation.snowColumns.isEmpty())) {
            framebuffer.prepareWeatherLayer();
            framebuffer.seedWeatherDepth(encoder, depth);
            try (var pass = encoder.createRenderPass(framebuffer.weatherLayerDescriptor())) {
                #if MC >= 26.4
                minecraft.levelRenderer.weatherEffectRenderer().render(precipitation, pass, null);
                #else
                minecraft.levelRenderer.weatherEffectRenderer().render(precipitation, pass);
                #endif
                WeatherLayer.writeDepth(pass, precipitation.rainColumns.size(), precipitation.snowColumns.size());
            }
            weather = true;
        }
    }

    public static boolean clouds() {
        return clouds;
    }

    public static boolean hasLayers() {
        return clouds || weather;
    }

    public static boolean weather() {
        return weather;
    }

    public static void end() {
        vanillaClouds = false;
        vanillaWeather = false;
        clouds = false;
        weather = false;
    }
}
