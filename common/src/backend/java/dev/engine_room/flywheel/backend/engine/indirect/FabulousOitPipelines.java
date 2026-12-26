package dev.engine_room.flywheel.backend.engine.indirect;

#if MC < 26.3
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import dev.engine_room.flywheel.backend.compile.OitInsertMode;

import java.util.EnumMap;
import java.util.Locale;
#endif
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import dev.engine_room.flywheel.backend.compile.OitMode;
import dev.engine_room.flywheel.backend.compile.ProgramAvailability;
import dev.engine_room.flywheel.backend.compile.RenderPassShaders;
import dev.engine_room.flywheel.backend.compile.RenderPipelineCompiler;
import dev.engine_room.flywheel.compat.backend.PipelineShaderSource;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;

import java.util.HashMap;
import java.util.Map;

/**
 * Wavelet producers for resolved layers and, on 26.2, captured weather geometry.
 */
public final class FabulousOitPipelines {
    private static final Map<Identifier, ProducerKey> LAYER_FRAGMENT = new HashMap<>();
    private static final Map<ProducerKey, RenderPipeline> LAYER_CACHE = new HashMap<>();
    #if MC < 26.3
    private static final Identifier WEATHER_VERTEX = ResourceUtil.rl("codegen/oit/weather");
    private static final Map<Identifier, ProducerKey> WEATHER_FRAGMENT = new HashMap<>();
    private static final Map<Identifier, OitInsertMode> WEATHER_MLAB_MODE = new HashMap<>();
    private static final Map<ProducerKey, RenderPipeline> WEATHER_CACHE = new HashMap<>();
    private static final Map<OitInsertMode, RenderPipeline> WEATHER_MLAB_CACHE = new EnumMap<>(OitInsertMode.class);
    #endif
    private static final PipelineShaderSource SHADER_SOURCE = (id, type) -> switch (type) {
        case VERTEX -> {
            #if MC < 26.3
            if (id.equals(WEATHER_VERTEX)) yield RenderPassShaders.assembleWeatherOitVertex();
            #endif
            yield RenderPassShaders.fullscreenVertex();
        }
        case FRAGMENT -> {
            #if MC < 26.3
            ProducerKey weather = WEATHER_FRAGMENT.get(id);
            if (weather != null) {
                yield RenderPassShaders.assembleWeatherOitFragment(weather.mode(),
                        OitPipelines.behindExtra(weather.behind()));
            }
            OitInsertMode insert = WEATHER_MLAB_MODE.get(id);
            if (insert != null) yield RenderPassShaders.assembleWeatherMlabFragment(insert);
            #endif
            ProducerKey layer = LAYER_FRAGMENT.get(id);
            yield RenderPassShaders.assembleLayerOitFragment(layer.mode(), OitPipelines.behindExtra(layer.behind()));
        }
    };

    private FabulousOitPipelines() {
    }

    // OitPipelines.behindBlock's producers.
    private record ProducerKey(OitMode mode, boolean behind) {
        static ProducerKey of(OitMode mode) {
            return new ProducerKey(mode, OitPipelines.behind(mode));
        }

        String suffix() {
            return OitPipelines.modeName(mode, behind);
        }

        Identifier fragment(String path, Map<Identifier, ProducerKey> keys) {
            Identifier id = ResourceUtil.rl(path + suffix());
            keys.put(id, this);
            return id;
        }
    }

    // Under OitPipelines.behindBlock.
    static boolean behindReady() {
        boolean ready = ready(layerPipeline(OitMode.EVALUATE));
        #if MC < 26.3
        ready &= ready(weatherPipeline(OitMode.EVALUATE));
        #endif
        return ready;
    }

    private static boolean ready(RenderPipeline pipeline) {
        RenderPipelineCompiler.request(pipeline, SHADER_SOURCE, ProgramAvailability.Feature.SORTED_BLOCKS);
        return RenderPipelineCompiler.ready(pipeline);
    }

    public static RenderPipeline layerProducer(OitMode mode) {
        RenderPipeline pipeline = layerPipeline(mode);
        RenderPipelineCompiler.precompile(pipeline, SHADER_SOURCE);
        return pipeline;
    }

    private static RenderPipeline layerPipeline(OitMode mode) {
        return LAYER_CACHE.computeIfAbsent(ProducerKey.of(mode), FabulousOitPipelines::buildLayerProducer);
    }

    private static RenderPipeline buildLayerProducer(ProducerKey key) {
        OitMode mode = key.mode();
        RenderPipeline.Builder builder = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET)
                                                       .withLocation(ResourceUtil.rl("pipeline/oit/layer" + key.suffix()))
                                                       .withVertexShader(OitPipelines.FULLSCREEN_VERTEX)
                                                       .withFragmentShader(key.fragment("codegen/oit/layer_frag",
                                                               LAYER_FRAGMENT))
                                                       .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                                                       .withDepthStencilState(OitPipelines.OIT_PRODUCER_DEPTH_STATE)
                                                       .withCull(false)
                                                       .withBindGroupLayout(OitPipelines.withOitReadSamplers(
                                                               BindGroupLayout.builder()
                                                                              .withImageSampler("_flw_layerColor")
                                                                              .withImageSampler("_flw_layerDepth"),
                                                               mode).build());
        return OitPipelines.withOitColorTargets(builder, mode, "Layer-OIT").build();
    }

    #if MC < 26.3
    public static RenderPipeline weatherProducer(OitMode mode) {
        RenderPipeline pipeline = weatherPipeline(mode);
        RenderPipelineCompiler.precompile(pipeline, SHADER_SOURCE);
        return pipeline;
    }

    private static RenderPipeline weatherPipeline(OitMode mode) {
        return WEATHER_CACHE.computeIfAbsent(ProducerKey.of(mode), FabulousOitPipelines::buildWeatherProducer);
    }

    private static RenderPipeline buildWeatherProducer(ProducerKey key) {
        OitMode mode = key.mode();
        RenderPipeline.Builder builder = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET)
                                                       .withLocation(
                                                               ResourceUtil.rl("pipeline/oit/weather" + key.suffix()))
                                                       .withVertexShader(WEATHER_VERTEX)
                                                       .withFragmentShader(key.fragment("codegen/oit/weather_frag",
                                                               WEATHER_FRAGMENT))
                                                       .withVertexBinding(0, DefaultVertexFormat.PARTICLE)
                                                       .withPrimitiveTopology(PrimitiveTopology.QUADS)
                                                       .withDepthStencilState(OitPipelines.OIT_PRODUCER_DEPTH_STATE)
                                                       .withCull(false)
                                                       .withBindGroupLayout(OitPipelines.withOitReadSamplers(
                                                               BindGroupLayout.builder()
                                                                              .withImageSampler("Sampler0")
                                                                              .withImageSampler("Sampler2"),
                                                               mode).build());
        return OitPipelines.withOitColorTargets(builder, mode, "Weather-OIT").build();
    }

    public static RenderPipeline weatherMlab(OitInsertMode mode) {
        RenderPipeline pipeline = WEATHER_MLAB_CACHE.computeIfAbsent(mode, FabulousOitPipelines::buildWeatherMlab);
        RenderPipelineCompiler.precompile(pipeline, SHADER_SOURCE);
        return pipeline;
    }

    private static RenderPipeline buildWeatherMlab(OitInsertMode mode) {
        String name = mode.name().toLowerCase(Locale.ROOT);
        Identifier fragment = ResourceUtil.rl("codegen/oit/mlab/weather_frag_" + name);
        WEATHER_MLAB_MODE.put(fragment, mode);
        return RenderPipeline.builder(RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET)
                             .withLocation(ResourceUtil.rl("pipeline/oit/mlab/weather_" + name))
                             .withVertexShader(WEATHER_VERTEX)
                             .withFragmentShader(fragment)
                             .withVertexBinding(0, DefaultVertexFormat.PARTICLE)
                             .withPrimitiveTopology(PrimitiveTopology.QUADS)
                             .withDepthStencilState(OitPipelines.OIT_PRODUCER_DEPTH_STATE)
                             .withCull(false)
                             .withBindGroupLayout(BindGroupLayout.builder()
                                                                 .withImageSampler("Sampler0")
                                                                 .withImageSampler("Sampler2")
                                                                 .build())
                             .withColorTargetState(0, OitPipelines.MLAB_NO_COLOR)
                             .build();
    }
    #endif
}
