package dev.engine_room.flywheel.backend.engine.indirect;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
#if MC >= 26.4
import net.minecraft.client.renderer.pipeline.variant.ParticleRenderPipelineVariant;
#else
import dev.engine_room.flywheel.lib.util.ResourceUtil;
#endif
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;

/** Rain and snow blend all their columns in vanilla order. Only then can the layer take its nearest depth. */
public final class WeatherLayer {
    static final Identifier RAIN = Identifier.withDefaultNamespace("textures/environment/rain.png");
    static final Identifier SNOW = Identifier.withDefaultNamespace("textures/environment/snow.png");

    #if MC >= 26.4
    private static final RenderPipeline DEPTH = RenderPipelines.particle(new RenderPipelines.ParticleParameters(
            new ParticleRenderPipelineVariant("flywheel_weather_depth", OitPipelines.MLAB_NO_COLOR,
                    DepthStencilState.DEFAULT, false, false), null));
    #else
    private static final RenderPipeline DEPTH = RenderPipeline.builder(RenderPipelines.WEATHER_SNIPPET)
            .withLocation(ResourceUtil.rl("pipeline/oit/weather_layer_depth"))
            .withDepthStencilState(DepthStencilState.DEFAULT)
            .withColorTargetState(0, OitPipelines.MLAB_NO_COLOR)
            .build();
    #endif

    private WeatherLayer() {
    }

    /** Reuse the colour draw's vertex and index buffers, transforms and lightmap in the same pass. */
    public static void writeDepth(RenderPass pass, int rain, int snow) {
        pass.setRenderPipeline(DEPTH);
        draw(pass, Minecraft.getInstance().getTextureManager(), rain, snow);
    }

    public static void draw(RenderPass pass, TextureManager textures, int rain, int snow) {
        if (rain != 0) drawColumns(pass, textures, RAIN, 0, rain);
        if (snow != 0) drawColumns(pass, textures, SNOW, rain, snow);
    }

    private static void drawColumns(RenderPass pass, TextureManager textures, Identifier id, int start, int count) {
        var texture = textures.getTexture(id);
        pass.setUniform("Sampler0", texture.getTextureView(), texture.getSampler());
        pass.drawIndexed(count * 6, 1, start * 6, 0, 0);
    }
}
