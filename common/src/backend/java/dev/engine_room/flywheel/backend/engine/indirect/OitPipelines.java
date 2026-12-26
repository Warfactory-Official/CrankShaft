package dev.engine_room.flywheel.backend.engine.indirect;

import dev.engine_room.flywheel.backend.engine.terrain.TerrainOverlayDraw;
import dev.engine_room.flywheel.compat.backend.PipelineOps;
#if MC >= 26.3
#else
import com.mojang.blaze3d.shaders.ShaderType;
#endif

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.BlendOp;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.material.*;
import dev.engine_room.flywheel.backend.BackendConfig;
import dev.engine_room.flywheel.backend.InternalVertex;
import dev.engine_room.flywheel.backend.OitConfig;
import dev.engine_room.flywheel.backend.compile.*;
import dev.engine_room.flywheel.backend.compile.RenderPipelineCompiler;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.engine.BerFamily;
#if MC >= 26.4
import dev.engine_room.flywheel.backend.engine.DepthBinOit;
#endif
import dev.engine_room.flywheel.backend.engine.OitTransparency;
import dev.engine_room.flywheel.backend.engine.instancing.InstancingDrawSelector;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainAtlasFilter;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainFog;
import dev.engine_room.flywheel.backend.engine.terrain.TerrainVertexFormat;
import dev.engine_room.flywheel.backend.engine.uniform.DebugMode;
import dev.engine_room.flywheel.backend.engine.uniform.FrameUniforms;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.compat.backend.PipelineShaderSource;
import dev.engine_room.flywheel.lib.material.StandardMaterialShaders;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

import java.util.*;
import java.util.function.Consumer;

/**
 * {@link RenderPipeline}s for the OIT passes: per-(type, mode) producers plus fullscreen composite/depth passes.
 */
public final class OitPipelines {
    private static final String INSTANCE_BUFFER_NAME = "_flw_instances";

    // GL_MAX over (ONE*src, ONE*dst) == componentwise max -- the depthRange pass. ADDITIVE == ONE/ONE.
    private static final BlendFunction MAX_BLEND = new BlendFunction(BlendFactor.ONE, BlendFactor.ONE, BlendOp.MAX,
            BlendFactor.ONE, BlendFactor.ONE, BlendOp.MAX);
    // composite: src.rgb*src.a + dst.rgb*(1-src.a); alpha = src.a + dst.a*(1-src.a).
    private static final BlendFunction COMPOSITE_BLEND = new BlendFunction(BlendFactor.SRC_ALPHA,
            BlendFactor.ONE_MINUS_SRC_ALPHA, BlendFactor.ONE, BlendFactor.ONE_MINUS_SRC_ALPHA);

    // Reversed-Z depth test against the opaque depth, never write -- shared by every fixed-format OIT producer.
    static final DepthStencilState OIT_PRODUCER_DEPTH_STATE = new DepthStencilState(
            CompareOp.GREATER_THAN_OR_EQUAL, false, 0.0f, 0.0f);

    static final Identifier FULLSCREEN_VERTEX = ResourceUtil.rl("codegen/oit/fullscreen");
    private static final Identifier COMPOSITE_FRAGMENT = ResourceUtil.rl("codegen/oit/composite_frag");
    private static final Identifier COMPOSITE_EMISSION_FRAGMENT =
            ResourceUtil.rl("codegen/oit/composite_emission_frag");
    private static final Identifier SORTED_COMPOSITE_FRAGMENT = ResourceUtil.rl("codegen/oit/composite_sorted_frag");
    private static final Identifier SORTED_COMPOSITE_EMISSION_FRAGMENT =
            ResourceUtil.rl("codegen/oit/composite_sorted_emission_frag");
    private static final Identifier MLAB_NEAREST_DEPTH_FRAGMENT =
            ResourceUtil.rl("codegen/oit/mlab/nearest_depth_frag");
    private static final Identifier EMISSION_FRAGMENT = ResourceUtil.rl("codegen/oit/emission_frag");
    private static final Identifier DEPTH_FRAGMENT = ResourceUtil.rl("codegen/oit/depth_frag");
    private static final Identifier BOUNDS_MERGE_FRAGMENT = ResourceUtil.rl("codegen/oit/bounds_merge_frag");
    // Composite/resolve depth writeback: never farther than the scene, which a depth-test-off fragment can be.
    private static final DepthStencilState WRITEBACK_DEPTH_STATE = new DepthStencilState(
            CompareOp.GREATER_THAN_OR_EQUAL, true, 0.0f, 0.0f);

    private static final String LIGHT_LUT_NAME = "_flw_lightLut";
    private static final String LIGHT_SECTIONS_NAME = "_flw_lightSections";
    private static final Map<Identifier, ProducerFragmentKey> PRODUCER_FRAGMENT_KEY = new HashMap<>();
    private static final Map<Identifier, VertexAssembly> VERTEX_ASSEMBLY = new HashMap<>();
    private static final Identifier CHUNK_VERTEX = ResourceUtil.rl("codegen/oit/chunk");
    private static final Map<Identifier, ChunkFragmentKey> CHUNK_FRAGMENT_KEY = new HashMap<>();
    private static final Map<Identifier, ChunkVertex> SODIUM_VERTEX = new HashMap<>();
    private static final Consumer<Compilation> DRAW_PARAMETERS = ctx -> ctx.requireExtension(
            "GL_ARB_shader_draw_parameters");
    private static final Identifier[] BER_VERTEX = new Identifier[BerFamily.VALUES.length];
    private static final Map<Identifier, BerFamily> BER_VERTEX_FAMILY = new HashMap<>();
    private static final Map<Identifier, BerKey> BER_FRAGMENT_KEY = new HashMap<>();
    private static final Map<Identifier, MlabUberKey> MLAB_UBER_KEY = new HashMap<>();
    private static final Map<Identifier, ChunkMlabKey> CHUNK_MLAB_KEY = new HashMap<>();
    private static final Map<Identifier, MlabResolveKey> MLAB_RESOLVE_KEY = new HashMap<>();
    private static final Map<Identifier, BerMlabKey> BER_MLAB_KEY = new HashMap<>();
    #if MC >= 26.3
    private static final Map<Identifier, OitInsertMode> SKY_MLAB_MODE = new HashMap<>();
    private static final Map<OitInsertMode, RenderPipeline> SKY_MLAB_CACHE = new EnumMap<>(OitInsertMode.class);
    #endif
    private static final Map<Identifier, InstancedMlabFragmentKey> INSTANCED_MLAB_FRAGMENT_KEY = new HashMap<>();
    private static final PipelineShaderSource SHADER_SOURCE = (id, type) -> switch (type) {
        case VERTEX -> {
            if (id.equals(FULLSCREEN_VERTEX)) {
                yield RenderPassShaders.fullscreenVertex();
            }
            if (id.equals(CHUNK_VERTEX)) {
                yield RenderPassShaders.assembleChunkOitVertex();
            }
            ChunkVertex sodiumVertex = SODIUM_VERTEX.get(id);
            if (sodiumVertex != null) {
                yield sodiumVertex.assembleSodium(List.of());
            }
            BerFamily berFamily = BER_VERTEX_FAMILY.get(id);
            if (berFamily != null) {
                yield RenderPassShaders.assembleBerOitVertex(berFamily);
            }
            VertexAssembly va = VERTEX_ASSEMBLY.get(id);
            if (id.getPath().contains("/uber/")) {
                boolean sorted = id.getPath().endsWith("__sorted");
                yield RenderPassShaders.assembleUberIndirectVertex(va.material(), va.debug(),
                        RenderPassShaders.maybeBindlessGl().andThen(embeddedExtra(va.embedded()))
                                         .andThen(sorted ? ctx -> ctx.define("_FLW_SORTED_PRODUCER")
                                                 : ShaderAssembly.NO_EXTRA), false,
                        HeapSupport.GL_INDIRECT);
            }
            boolean indirect = id.getPath().contains("/indirect/");
            if (va.embedded()) {
                yield indirect
                        ? RenderPassShaders.assembleIndirectEmbeddedVertex(va.type(), va.material(), va.debug(),
                        RenderPassShaders.maybeBindlessGl())
                        : RenderPassShaders.assembleInstancingEmbeddedVertex(va.type(), va.material(), va.debug());
            }
            yield indirect
                    ? RenderPassShaders.assembleIndirectVertex(va.type(), va.material(), va.debug(),
                    RenderPassShaders.maybeBindlessGl())
                    : RenderPassShaders.assembleInstancingVertex(va.type(), va.material(), va.debug());
        }
        case FRAGMENT -> {
            if (id.equals(SORTED_COMPOSITE_FRAGMENT) || id.equals(SORTED_COMPOSITE_EMISSION_FRAGMENT)) {
                yield RenderPassShaders.assembleSortedOitComposite(id.equals(SORTED_COMPOSITE_EMISSION_FRAGMENT));
            }
            if (id.equals(COMPOSITE_FRAGMENT) || id.equals(COMPOSITE_EMISSION_FRAGMENT)) {
                yield RenderPassShaders.assembleOitComposite(id.equals(COMPOSITE_EMISSION_FRAGMENT));
            }
            if (id.equals(MLAB_NEAREST_DEPTH_FRAGMENT)) {
                yield RenderPassShaders.assembleMlabNearestDepth();
            }
            if (id.equals(EMISSION_FRAGMENT)) {
                yield RenderPassShaders.assembleOitEmission();
            }
            if (id.equals(DEPTH_FRAGMENT)) {
                yield RenderPassShaders.assembleOitDepth();
            }
            if (id.equals(BOUNDS_MERGE_FRAGMENT)) {
                yield RenderPassShaders.assembleOitBoundsMerge();
            }
            ChunkFragmentKey chunkKey = CHUNK_FRAGMENT_KEY.get(id);
            if (chunkKey != null) {
                yield RenderPassShaders.assembleChunkOitFragment(chunkKey.mode(), chunkKey.linear(),
                        behindExtra(chunkKey.behind()));
            }
            BerKey berKey = BER_FRAGMENT_KEY.get(id);
            if (berKey != null) {
                yield RenderPassShaders.assembleBerOitFragment(berKey.family(), berKey.mode(),
                        behindExtra(berKey.behind()));
            }
            MlabUberKey mlabUber = MLAB_UBER_KEY.get(id);
            if (mlabUber != null) {
                Consumer<Compilation> extra = RenderPassShaders.maybeBindlessGl()
                                                               .andThen(embeddedExtra(mlabUber.embedded()));
                if (mlabUber.mode() == null) {
                    yield RenderPassShaders.assembleUberSortedWaveletFragment(mlabUber.sorted(), mlabUber.light(),
                            mlabUber.material(), mlabUber.smoothness(), mlabUber.debug(), extra);
                }
                if (mlabUber.sorted() != 0) {
                    yield mlabUber.emission()
                            ? RenderPassShaders.assembleUberSortedEmissionFragment(mlabUber.mode(), mlabUber.light(),
                            mlabUber.material(), mlabUber.smoothness(), mlabUber.debug(), extra)
                            : RenderPassShaders.assembleUberSortedFragment(mlabUber.mode(), mlabUber.sorted(),
                            mlabUber.light(), mlabUber.material(), mlabUber.smoothness(), mlabUber.debug(), extra);
                }
                yield mlabUber.emission()
                        ? RenderPassShaders.assembleUberMlabEmissionFragment(mlabUber.mode(), mlabUber.light(),
                        mlabUber.material(), mlabUber.smoothness(), mlabUber.debug(), extra)
                        : RenderPassShaders.assembleUberMlabFragment(mlabUber.mode(), mlabUber.light(),
                        mlabUber.material(), mlabUber.smoothness(), mlabUber.debug(), extra);
            }
            ChunkMlabKey mlabChunk = CHUNK_MLAB_KEY.get(id);
            if (mlabChunk != null) {
                yield RenderPassShaders.assembleChunkMlabFragment(mlabChunk.mode(), mlabChunk.linear());
            }
            MlabResolveKey mlabResolve = MLAB_RESOLVE_KEY.get(id);
            if (mlabResolve != null) {
                yield RenderPassShaders.assembleMlabResolve(mlabResolve.mode(), mlabResolve.emission(),
                        mlabResolve.sorted());
            }
            #if MC >= 26.3
            OitInsertMode sky = SKY_MLAB_MODE.get(id);
            if (sky != null) {
                yield RenderPassShaders.assembleSkyMlabFragment(sky);
            }
            #endif
            BerMlabKey berMlab = BER_MLAB_KEY.get(id);
            if (berMlab != null) {
                yield RenderPassShaders.assembleBerMlabFragment(berMlab.family(), berMlab.mode());
            }
            InstancedMlabFragmentKey instancedMlab = INSTANCED_MLAB_FRAGMENT_KEY.get(id);
            if (instancedMlab != null) {
                yield RenderPassShaders.assembleMlabFragment(instancedMlab.mode(), instancedMlab.emission(),
                        instancedMlab.light(), instancedMlab.material(), instancedMlab.smoothness(),
                        instancedMlab.cutout(), instancedMlab.fog(), instancedMlab.debug(),
                        embeddedExtra(instancedMlab.embedded()));
            }
            ProducerFragmentKey pfk = PRODUCER_FRAGMENT_KEY.get(id);
            Consumer<Compilation> emission = emissionExtra(pfk.emission()).andThen(embeddedExtra(pfk.embedded()))
                                                                          .andThen(behindExtra(pfk.behind()));
            if (id.getPath().contains("/uber/")) {
                yield RenderPassShaders.assembleUberOitFragment(pfk.mode(), pfk.light(), pfk.material(),
                        pfk.smoothness(), pfk.debug(), RenderPassShaders.maybeBindlessGl().andThen(emission));
            }
            yield RenderPassShaders.assembleOitFragment(pfk.mode(), pfk.light(), pfk.indirect(), pfk.material(),
                    pfk.smoothness(), pfk.cutout(), pfk.fog(), pfk.debug(),
                    (pfk.indirect() ? RenderPassShaders.maybeBindlessGl() : ShaderAssembly.NO_EXTRA).andThen(emission));
        }
    };
    private static final StatePipelines<ProducersKey, ProducerState> PRODUCERS = new StatePipelines<>(
            (key, state, _) -> buildProducers(key, state),
            (_, pipeline) -> RenderPipelineCompiler.request(pipeline, SHADER_SOURCE, null));
    // Superseded variants (Iris's chunk vertex type, Sodium's fog shape and pixel filter) stay cached.
    private static final Map<ChunkKey, RenderPipeline> CHUNKS = new HashMap<>();
    private static final Map<BerKey, RenderPipeline> BER_CACHE = new HashMap<>();
    private static final StatePipelines<UberProducersKey, ProducerState> UBER_PRODUCERS = new StatePipelines<>(
            OitPipelines::buildUberProducers,
            (_, pipeline) -> RenderPipelineCompiler.request(pipeline, SHADER_SOURCE, null));
    private static final StatePipelines<UberProducersKey, ProducerState> UBER_BEHIND =
            sortedProducers(OitMode.EVALUATE);
    private static final StatePipelines<UberProducersKey, ProducerState> UBER_RANGE =
            sortedProducers(OitMode.DEPTH_RANGE);
    private static final BlendFunction PREMULT_BLEND = new BlendFunction(BlendFactor.ONE,
            BlendFactor.ONE_MINUS_SRC_ALPHA, BlendFactor.ONE, BlendFactor.ONE_MINUS_SRC_ALPHA);
    static final ColorTargetState MLAB_NO_COLOR = PipelineOps.colorTarget(Optional.empty(), GpuFormat.RGBA8_UNORM,
            ColorTargetState.WRITE_NONE);
    #if MC < 26.3
    static final List<String> MLAB_LAYER_SAMPLERS = List.of("_flw_layerColor", "_flw_layerDepth", "_flw_layerColor1",
            "_flw_layerDepth1", "_flw_layerColor2", "_flw_layerDepth2", "_flw_layerColor3", "_flw_layerDepth3");
    #endif
    private static final StatePipelines<MlabUberKey, ProducerState> UBER_MLAB = new StatePipelines<>(
            (key, state, generation) -> new RenderPipeline[]{buildUberMlab(key, state, generation)},
            (key, pipeline) -> RenderPipelineCompiler.request(pipeline, SHADER_SOURCE, key.sorted() != 0
                    ? ProgramAvailability.Feature.SORTED_BLOCKS : ProgramAvailability.insert(key.mode())));
    private static final StatePipelines<InstancedMlabKey, ProducerState> INSTANCED_MLAB = new StatePipelines<>(
            (key, state, _) -> new RenderPipeline[]{buildInstancedMlab(key, state)},
            (key, pipeline) -> RenderPipelineCompiler.request(pipeline, SHADER_SOURCE,
                    ProgramAvailability.insert(key.fragment().mode())));
    private static final Map<MlabResolveKey, RenderPipeline> MLAB_RESOLVE_CACHE = new HashMap<>();
    private static final Map<BerMlabKey, RenderPipeline> BER_MLAB_CACHE = new HashMap<>();

    static {
        for (BerFamily family : BerFamily.VALUES) {
            Identifier vertexId = ResourceUtil.rl("codegen/oit/ber" + family.suffix);
            BER_VERTEX[family.ordinal()] = vertexId;
            BER_VERTEX_FAMILY.put(vertexId, family);
        }
    }

    #if MC < 26.4
    private static RenderPipeline compositePipeline;
    private static final RenderPipeline[] SORTED_COMPOSITES = new RenderPipeline[2];
    private static RenderPipeline compositeEmissionPipeline;
    private static RenderPipeline emissionPipeline;
    private static RenderPipeline depthPipeline;
    private static RenderPipeline boundsMergePipeline;
    #endif
    private static RenderPipeline mlabNearestDepthPipeline;
    private static boolean behindBlock;

    private OitPipelines() {
    }

    #if MC < 26.4
    /**
     * Render thread: from here the wavelets' evaluate producers are those that read the transmittance of a sorted
     * block in front of them, until reset.
     */
    static void behindBlock(boolean behind) {
        behindBlock = behind;
    }

    /**
     * Whether what replays into the wavelets behind a sorted block is built; requests it.
     */
    public static boolean behindReady(boolean chunks, boolean sodium, boolean layers) {
        behindBlock = true;
        try {
            var evaluate = new Wavelet(OitMode.EVALUATE);
            boolean ready = true;
            if (chunks) {
                ready = chunkReady(ChunkVertex.VANILLA, evaluate);
                #if MC >= 26.3
                ready &= chunkReady(ChunkVertex.VANILLA_MULTIDRAW, evaluate);
                #endif
            }
            if (sodium) {
                ready &= chunkReady(ChunkVertex.SODIUM, evaluate);
                if (GlCompat.SUPPORTS_TERRAIN) {
                    ready &= chunkReady(ChunkVertex.SODIUM_SETTLED, evaluate)
                            & chunkReady(ChunkVertex.SODIUM_FADING, evaluate);
                }
            }
            for (BerFamily family : BerFamily.VALUES) {
                ready &= ready(berPipeline(family, OitMode.EVALUATE), ProgramAvailability.Feature.SORTED_BLOCKS);
            }
            if (layers) ready &= FabulousOitPipelines.behindReady();
            return ready;
        } finally {
            behindBlock = false;
        }
    }

    private static boolean chunkReady(ChunkVertex vertex, ChunkStage stage) {
        var base = chunkBase(vertex, stage);
        var overlays = TerrainOverlayDraw.sources();
        return overlays.isEmpty() ? ready(base, ProgramAvailability.Feature.SORTED_BLOCKS)
                : TerrainOverlayPipelines.producerReady(base, chunkOverlaySource(base, overlays),
                ProgramAvailability.Feature.SORTED_BLOCKS);
    }
    #endif

    static boolean behind(OitMode mode) {
        return behindBlock && mode == OitMode.EVALUATE;
    }

    static String modeName(OitMode mode, boolean behind) {
        return behind ? mode.name + "_behind" : mode.name;
    }

    static Consumer<Compilation> behindExtra(boolean behind) {
        return behind ? RenderPassShaders.BEHIND_BLOCK : ShaderAssembly.NO_EXTRA;
    }

    private static Identifier chunkFragmentId(OitMode mode, boolean linear, boolean behind) {
        Identifier id = ResourceUtil.rl("codegen/oit/chunk_frag" + modeName(mode, behind) + (linear ? "_linear" : ""));
        CHUNK_FRAGMENT_KEY.putIfAbsent(id, new ChunkFragmentKey(mode, linear, behind));
        return id;
    }

    /**
     * {@code mode}'s instancing wavelet producer of the material and type, null until every mode's is published (they
     * draw together); requests them. {@code prepare}: as {@link StatePipelines#select}.
     */
    public static @Nullable RenderPipeline producer(Material material, InstanceType<?> instanceType, OitMode mode,
                                                    boolean embedded, boolean prepare) {
        ProducersKey key = new ProducersKey(instanceType, material.light(), material.shaders(),
                BackendConfig.INSTANCE.lightSmoothness(), material.cutout(), material.fog(), FrameUniforms.debugMode(),
                embedded, embedded && RenderPassShaders.readsEmbedded(material), OitTransparency.additive(material));
        var group = PRODUCERS.select(key, ProducerState.of(material), ProgramGeneration.NONE, prepare);
        return group == null ? null : group[mode.ordinal()];
    }

    private static @Nullable RenderPipeline[] buildProducers(ProducersKey key, ProducerState state) {
        boolean debug = key.debug() != DebugMode.OFF;
        VERTEX_ASSEMBLY.putIfAbsent(vertexId(key.instanceType(), false, key.materialShaders(), key.embedded(), debug),
                new VertexAssembly(key.instanceType(), key.materialShaders(), key.embedded(), debug));
        RenderPipeline[] group = new RenderPipeline[OitMode.COUNT];
        for (OitMode mode : OitMode.PRODUCERS) {
            boolean emission = mode == OitMode.EVALUATE && key.additive();
            PRODUCER_FRAGMENT_KEY.putIfAbsent(producerFragmentId(mode, key.light(), false, key.materialShaders(),
                            key.smoothness(), key.cutout(), key.fog(), key.debug(), emission, key.embeddedFragment()),
                    new ProducerFragmentKey(mode, key.light(), false, key.materialShaders(), key.smoothness(),
                            key.cutout(), key.fog(), key.debug(), emission, key.embeddedFragment(), false));
            group[mode.ordinal()] = buildProducer(new ProducerKey(key.instanceType(), key.light(),
                    key.materialShaders(), key.smoothness(), key.cutout(), key.fog(), key.debug(), mode, false,
                    key.embedded(), key.embeddedFragment(), emission), state);
        }
        return group;
    }

    /**
     * {@code mode}'s uber wavelet producer of the material's shaders and state from the newest generation whose every
     * mode is published (they draw together), null before the first; requests the current generation's.
     * {@code embedded}: the {@link RenderPassShaders#readsEmbedded} variant of an embedded run; {@code prepare}: as
     * {@link StatePipelines#select}.
     */
    public static @Nullable RenderPipeline uberProducer(Material material, OitMode mode, boolean embedded,
                                                        boolean prepare) {
        return behind(mode) ? uberProducer(UBER_BEHIND, 0, material, embedded, prepare)
                : uberProducer(UBER_PRODUCERS, mode.ordinal(), material, embedded, prepare);
    }

    /**
     * The depth range producer of an additive material in front of or behind a sorted block, in every OIT mode; as
     * {@link #uberProducer}.
     */
    static @Nullable RenderPipeline additiveRange(Material material, boolean embedded, boolean prepare) {
        return uberProducer(UBER_RANGE, 0, material, embedded, prepare);
    }

    private static @Nullable RenderPipeline uberProducer(StatePipelines<UberProducersKey, ProducerState> producers,
                                                         int slot, Material material, boolean embedded,
                                                         boolean prepare) {
        UberProducersKey key = new UberProducersKey(material.light(), material.shaders(),
                BackendConfig.INSTANCE.lightSmoothness(), FrameUniforms.debugMode(),
                OitTransparency.additive(material), embedded);
        var group = producers.select(key, ProducerState.of(material), ProgramGeneration.current(), prepare);
        return group == null ? null : group[slot];
    }

    private static @Nullable RenderPipeline[] buildUberProducers(UberProducersKey key, ProducerState state,
                                                                 ProgramGeneration generation) {
        boolean debug = key.debug() != DebugMode.OFF;
        VERTEX_ASSEMBLY.putIfAbsent(uberVertexId(key.materialShaders(), debug, key.embedded(), generation),
                new VertexAssembly(null, key.materialShaders(), key.embedded(), debug));
        RenderPipeline[] group = new RenderPipeline[OitMode.COUNT];
        for (OitMode mode : OitMode.PRODUCERS) group[mode.ordinal()] = buildUber(key, state, generation, mode, false);
        return group;
    }

    // One mode's producer alone, for sorted blocks: the evaluate one draws behind them.
    private static StatePipelines<UberProducersKey, ProducerState> sortedProducers(OitMode mode) {
        return new StatePipelines<>((key, state, generation) -> {
            boolean debug = key.debug() != DebugMode.OFF;
            VERTEX_ASSEMBLY.putIfAbsent(uberVertexId(key.materialShaders(), debug, key.embedded(), generation),
                    new VertexAssembly(null, key.materialShaders(), key.embedded(), debug));
            return new RenderPipeline[]{buildUber(key, state, generation, mode, mode == OitMode.EVALUATE)};
        }, (_, pipeline) -> RenderPipelineCompiler.request(pipeline, SHADER_SOURCE,
                ProgramAvailability.Feature.SORTED_BLOCKS));
    }

    private static RenderPipeline buildUber(UberProducersKey key, ProducerState state, ProgramGeneration generation,
                                            OitMode mode, boolean behind) {
        boolean emission = mode == OitMode.EVALUATE && key.additive();
        PRODUCER_FRAGMENT_KEY.putIfAbsent(uberProducerFragmentId(mode, key.light(), key.materialShaders(),
                        key.smoothness(), key.debug(), emission, key.embedded(), behind, generation),
                new ProducerFragmentKey(mode, key.light(), true, key.materialShaders(), key.smoothness(), null, null,
                        key.debug(), emission, key.embedded(), behind));
        return buildUberProducer(new UberProducerKey(key.light(), key.materialShaders(), key.smoothness(), key.debug(),
                mode, emission, key.embedded(), behind), state, generation);
    }

    private static Consumer<Compilation> embeddedExtra(boolean embedded) {
        return embedded ? RenderPassShaders.EMBEDDED : ShaderAssembly.NO_EXTRA;
    }

    private static Consumer<Compilation> emissionExtra(boolean emission) {
        return emission ? RenderPassShaders.EMISSION_PRODUCER : ShaderAssembly.NO_EXTRA;
    }

    private static Identifier uberVertexId(MaterialShaders materialShaders, boolean debug, boolean embedded,
                                           ProgramGeneration generation) {
        return ResourceUtil.rl("codegen/oit/uber/" + (embedded ? "embedded/" : "") + "g" + generation.types()
                + "__" + ResourceUtil.toDebugFileNameNoExtension(materialShaders.vertexSource())
                + (debug ? "__debug" : ""));
    }

    private static Identifier uberProducerFragmentId(OitMode mode, LightShader light, MaterialShaders materialShaders,
                                                     LightSmoothness smoothness, DebugMode debug, boolean emission,
                                                     boolean embedded, boolean behind, ProgramGeneration generation) {
        return ResourceUtil.rl("codegen/oit/producer_frag/uber/" + (embedded ? "embedded/" : "") + "g"
                + generation.cutouts() + "_" + generation.fogs()
                + "__" + ResourceUtil.toDebugFileNameNoExtension(light.source())
                + "__" + ResourceUtil.toDebugFileNameNoExtension(materialShaders.fragmentSource())
                + "__" + smoothness.getSerializedName() + modeName(mode, behind) + (emission ? "_emission" : "")
                + (debug == DebugMode.OFF ? "" : "__debug_" + debug.getSerializedName()));
    }

    private static RenderPipeline buildUberProducer(UberProducerKey key, ProducerState state,
                                                    ProgramGeneration generation) {
        OitMode mode = key.mode();
        RenderPipeline.Builder builder = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET)
                                                       .withLocation(ResourceUtil.rl("pipeline/oit/" + key.cacheName()
                                                               + state.cacheName()))
                                                       .withVertexShader(uberVertexId(key.materialShaders(),
                                                               key.debug() != DebugMode.OFF, key.embedded(),
                                                               generation))
                                                       .withFragmentShader(uberProducerFragmentId(mode, key.light(),
                                                               key.materialShaders(), key.smoothness(), key.debug(),
                                                               key.emission(), key.embedded(), key.behind(),
                                                               generation))
                                                       .withVertexBinding(0, InternalVertex.VERTEX_FORMAT)
                                                       .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                                                       .withDepthStencilState(state.depthStencil())
                                                       .withCull(state.cull());

        builder.withBindGroupLayout(producerBindGroup(mode, true, false, key.light()));

        return withOitColorTargets(builder, mode, OitFramebuffer.INSTANCE_BOUNDS_FORMAT, "OIT").build();
    }

    private static Identifier producerFragmentId(OitMode mode, LightShader light, boolean indirect,
                                                 MaterialShaders materialShaders, LightSmoothness smoothness,
                                                 CutoutShader cutout, FogShader fog, DebugMode debug,
                                                 boolean emission, boolean embedded) {
        return ResourceUtil.rl("codegen/oit/producer_frag/" + (embedded ? "embedded/" : "")
                + (indirect ? "ind_" : "ins_") + ResourceUtil.toDebugFileNameNoExtension(light.source())
                + "__" + ResourceUtil.toDebugFileNameNoExtension(materialShaders.fragmentSource())
                + "__" + ResourceUtil.toDebugFileNameNoExtension(cutout.source())
                + "__" + ResourceUtil.toDebugFileNameNoExtension(fog.source())
                + "__" + smoothness.getSerializedName() + mode.name + (emission ? "_emission" : "")
                + (debug == DebugMode.OFF ? "" : "__debug_" + debug.getSerializedName()));
    }

    #if MC < 26.4
    /**
     * {@code emission}: frames with {@code ORDER_INDEPENDENT_ADDITIVE} producers; adds {@code _flw_emission} inside the
     * composite write.
     */
    public static RenderPipeline composite(boolean emission) {
        RenderPipeline pipeline;
        if (emission) {
            if (compositeEmissionPipeline == null) {
                compositeEmissionPipeline = buildComposite(true);
            }
            pipeline = compositeEmissionPipeline;
        } else {
            if (compositePipeline == null) {
                compositePipeline = buildComposite(false);
            }
            pipeline = compositePipeline;
        }
        RenderPipelineCompiler.precompile(pipeline, SHADER_SOURCE);
        return pipeline;
    }

    public static RenderPipeline emission() {
        if (emissionPipeline == null) {
            emissionPipeline = buildEmission();
        }
        RenderPipelineCompiler.precompile(emissionPipeline, SHADER_SOURCE);
        return emissionPipeline;
    }

    #endif

    // 26.4: vanilla's translucent chunks pull their vertices; they replay through vanilla's own OIT pipelines.
    #if MC < 26.4
    public static RenderPipeline chunkProducer(OitMode mode) {
        return chunk(ChunkVertex.VANILLA, new Wavelet(mode));
    }

    #if MC >= 26.3
    public static RenderPipeline chunkProducer(OitMode mode, boolean multidraw) {
        return chunk(multidraw ? ChunkVertex.VANILLA_MULTIDRAW : ChunkVertex.VANILLA, new Wavelet(mode));
    }
    #endif
    #endif

    public static RenderPipeline chunkSodiumProducer(OitMode mode) {
        return chunk(ChunkVertex.SODIUM, new Wavelet(mode));
    }

    public static RenderPipeline chunkSodiumProducer(OitMode mode, boolean fading) {
        return chunk(fading ? ChunkVertex.SODIUM_FADING : ChunkVertex.SODIUM_SETTLED, new Wavelet(mode));
    }

    #if MC < 26.4
    public static RenderPipeline chunkMlab(OitInsertMode mode) {
        return chunk(ChunkVertex.VANILLA, new Insert(mode));
    }

    #if MC >= 26.3
    public static RenderPipeline chunkMlab(OitInsertMode mode, boolean multidraw) {
        return chunk(multidraw ? ChunkVertex.VANILLA_MULTIDRAW : ChunkVertex.VANILLA, new Insert(mode));
    }
    #endif
    #endif

    public static RenderPipeline chunkSodiumMlab(OitInsertMode mode, boolean fading) {
        return chunk(fading ? ChunkVertex.SODIUM_FADING : ChunkVertex.SODIUM_SETTLED, new Insert(mode));
    }

    /**
     * The per-section twin of {@link #chunkSodiumMlab(OitInsertMode, boolean)}, as {@link #chunkSodiumProducer(OitMode)}.
     */
    public static RenderPipeline chunkSodiumMlab(OitInsertMode mode) {
        return chunk(ChunkVertex.SODIUM, new Insert(mode));
    }

    #if MC < 26.4
    /**
     * Warm-up: vanilla's translucent chunk producers of {@code mode}, with their terrain overlay variants.
     */
    public static void warmChunkProducers(OitMode mode) {
        warmChunk(ChunkVertex.VANILLA, new Wavelet(mode));
        #if MC >= 26.3
        warmChunk(ChunkVertex.VANILLA_MULTIDRAW, new Wavelet(mode));
        #endif
    }
    #endif

    /**
     * Warm-up on a GL host: the Sodium-arena producers of {@code mode} (per section and, with GPU terrain, multi-draw
     * settled and fading), with their terrain overlay variants.
     */
    public static void warmSodiumChunkProducers(OitMode mode) {
        warmSodiumChunks(new Wavelet(mode));
    }

    #if MC < 26.4
    /**
     * {@link #warmChunkProducers}'s insert twin.
     */
    public static void warmChunkMlab(OitInsertMode mode) {
        warmChunk(ChunkVertex.VANILLA, new Insert(mode));
        #if MC >= 26.3
        warmChunk(ChunkVertex.VANILLA_MULTIDRAW, new Insert(mode));
        #endif
    }

    #endif

    /**
     * {@link #warmSodiumChunkProducers}'s insert twin.
     */
    public static void warmSodiumChunkMlab(OitInsertMode mode) {
        warmSodiumChunks(new Insert(mode));
    }

    private static void warmSodiumChunks(ChunkStage stage) {
        warmChunk(ChunkVertex.SODIUM, stage);
        if (GlCompat.SUPPORTS_TERRAIN) {
            warmChunk(ChunkVertex.SODIUM_SETTLED, stage);
            warmChunk(ChunkVertex.SODIUM_FADING, stage);
        }
    }

    private static void warmChunk(ChunkVertex vertex, ChunkStage stage) {
        var base = chunkBase(vertex, stage);
        RenderPipelineCompiler.precompile(base, SHADER_SOURCE);
        TerrainOverlayPipelines.warmProducer(base, overlays -> chunkOverlaySource(base, overlays));
    }

    private static RenderPipeline chunk(ChunkVertex vertex, ChunkStage stage) {
        var base = chunkBase(vertex, stage);
        var overlays = TerrainOverlayDraw.sources();
        if (overlays.isEmpty()) {
            RenderPipelineCompiler.precompile(base, SHADER_SOURCE);
            return base;
        }
        return TerrainOverlayPipelines.producer(base, chunkOverlaySource(base, overlays));
    }

    private static RenderPipeline chunkBase(ChunkVertex vertex, ChunkStage stage) {
        boolean sodium = vertex.sodium();
        return CHUNKS.computeIfAbsent(new ChunkKey(vertex, stage, TerrainAtlasFilter.linear(),
                sodium ? TerrainVertexFormat.current() : DefaultVertexFormat.BLOCK, sodium && TerrainFog.spherical()),
                OitPipelines::buildChunk);
    }

    // Built from the state the key was taken from, which the Sodium vertex assembly reads.
    private static RenderPipeline buildChunk(ChunkKey key) {
        ChunkVertex vertex = key.vertex();
        boolean sodium = vertex.sodium();
        String variant = sodium ? (TerrainVertexFormat.extended() ? "_ext" : "") + TerrainFog.suffix() : "";
        String stage = switch (key.stage()) {
            case Wavelet(OitMode mode, boolean behind) -> vertex.path + modeName(mode, behind);
            case Insert(OitInsertMode mode) -> "mlab/" + vertex.path + "_" + mode.name().toLowerCase(Locale.ROOT);
        };
        Identifier fragment = switch (key.stage()) {
            case Wavelet(OitMode mode, boolean behind) -> chunkFragmentId(mode, key.linear(), behind);
            case Insert(OitInsertMode mode) -> chunkMlabFragmentId(mode, key.linear());
        };
        Identifier vertexShader = CHUNK_VERTEX;
        if (sodium) {
            // Layout and fog shape ride the vertex shader: variants differing in either must not share a module.
            vertexShader = ResourceUtil.rl("codegen/oit/" + vertex.path + variant);
            SODIUM_VERTEX.putIfAbsent(vertexShader, vertex);
        }
        RenderPipeline.Builder builder = RenderPipeline.builder()
                                                       .withLocation(ResourceUtil.rl("pipeline/oit/" + stage
                                                               + (key.linear() ? "_linear" : "")
                                                               + (vertex == ChunkVertex.VANILLA_MULTIDRAW
                                                               ? "_multidraw" : "") + variant))
                                                       .withVertexShader(vertexShader)
                                                       .withFragmentShader(fragment)
                                                       .withVertexBinding(0, key.format())
                                                       .withPrimitiveTopology(sodium ? PrimitiveTopology.TRIANGLES
                                                               : PrimitiveTopology.QUADS)
                                                       .withDepthStencilState(OIT_PRODUCER_DEPTH_STATE)
                                                       .withCull(true)
                                                       .withBindGroupLayout(BindGroupLayouts.GLOBALS)
                                                       .withBindGroupLayout(BindGroupLayouts.FOG)
                                                       .withBindGroupLayout(BindGroupLayouts.SAMPLER0_SAMPLER2)
                                                       .withBindGroupLayout(BindGroupLayouts.PROJECTION);
        if (sodium) builder.withBindGroupLayout(BindGroupLayouts.CHUNK_SECTION);
        else withChunkSectionLayout(builder, vertex == ChunkVertex.VANILLA_MULTIDRAW);
        switch (key.stage()) {
            case Wavelet(OitMode mode, _) -> {
                BindGroupLayout oitSamplers = chunkOitSamplers(mode);
                if (oitSamplers != null) {
                    builder.withBindGroupLayout(oitSamplers);
                }
                withOitColorTargets(builder, mode, sodium ? "Sodium chunk-OIT" : "Chunk-OIT");
            }
            case Insert _ -> builder.withColorTargetState(0, MLAB_NO_COLOR);
        }
        return builder.build();
    }

    private static PipelineShaderSource chunkOverlaySource(RenderPipeline base, List<Identifier> overlays) {
        return (_, type) -> {
            #if MC >= 26.3
            var id = base.getShaders().get(type);
            #else
            var id = type == ShaderType.VERTEX ? base.getVertexShader() : base.getFragmentShader();
            #endif
            return switch (type) {
                case VERTEX -> id.equals(CHUNK_VERTEX)
                        ? RenderPassShaders.assembleChunkOitVertex(
                        base.getShaderDefines().flags().contains("MULTIDRAW_TERRAIN"), overlays)
                        : SODIUM_VERTEX.get(id).assembleSodium(overlays);
                case FRAGMENT -> {
                    var wavelet = CHUNK_FRAGMENT_KEY.get(id);
                    if (wavelet != null)
                        yield RenderPassShaders.assembleChunkOitFragment(wavelet.mode(), wavelet.linear(),
                                behindExtra(wavelet.behind()), overlays);
                    var insert = CHUNK_MLAB_KEY.get(id);
                    yield RenderPassShaders.assembleChunkMlabFragment(insert.mode(), insert.linear(),
                            ShaderAssembly.NO_EXTRA, overlays);
                }
            };
        };
    }

    private static void withChunkSectionLayout(RenderPipeline.Builder builder, boolean multidraw) {
        #if MC >= 26.3
        builder.withBindGroupLayout(BindGroupLayouts.TERRAIN_INFO);
        if (multidraw) {
            builder.withShaderDefine("MULTIDRAW_TERRAIN")
                   .withVertexBinding(1, DefaultVertexFormat.CHUNK_DATA_INSTANCED);
        } else {
            builder.withBindGroupLayout(BindGroupLayouts.CHUNK_SECTION);
        }
        #else
        builder.withBindGroupLayout(BindGroupLayouts.CHUNK_SECTION);
        #endif
    }

    #if MC < 26.4
    private static BindGroupLayout.Builder withCoefficientSamplers(BindGroupLayout.Builder b) {
        if (OitConfig.coefficientArray()) {
            return b;
        }
        return b.withImageSampler("_flw_coefficients0")
                .withImageSampler("_flw_coefficients1")
                .withImageSampler("_flw_coefficients2")
                .withImageSampler("_flw_coefficients3");
    }
    #endif

    static BindGroupLayout.Builder withOitReadSamplers(BindGroupLayout.Builder b, OitMode mode) {
        if (mode == OitMode.DEPTH_RANGE) {
            return b;
        }
        #if MC >= 26.4
        // Vanilla's depth-bin inputs, held by its OIT pass.
        b.withUniform(DepthBinOit.DEPTH_BOUNDS_SAMPLER, UniformType.INPUT_ATTACHMENT);
        if (mode == OitMode.EVALUATE) {
            b.withUniform(DepthBinOit.BINS0, UniformType.INPUT_ATTACHMENT)
             .withUniform(DepthBinOit.BINS1, UniformType.INPUT_ATTACHMENT);
        }
        return b;
        #else
        b = b.withImageSampler("_flw_depthRange")
             .withImageSampler("_flw_blueNoise");
        if (mode == OitMode.EVALUATE) {
            b = withCoefficientSamplers(b);
        }
        return b;
        #endif
    }

    private static BindGroupLayout chunkOitSamplers(OitMode mode) {
        if (mode == OitMode.DEPTH_RANGE) {
            return null;
        }
        return withOitReadSamplers(BindGroupLayout.builder(), mode).build();
    }

    private static Identifier berFragmentId(BerKey key) {
        Identifier id = ResourceUtil.rl("codegen/oit/ber_frag" + key.family().suffix + modeName(key.mode(), key.behind()));
        BER_FRAGMENT_KEY.putIfAbsent(id, key);
        return id;
    }

    public static RenderPipeline berProducer(BerFamily family, OitMode mode) {
        RenderPipeline pipeline = berPipeline(family, mode);
        RenderPipelineCompiler.precompile(pipeline, SHADER_SOURCE);
        return pipeline;
    }

    private static RenderPipeline berPipeline(BerFamily family, OitMode mode) {
        return BER_CACHE.computeIfAbsent(new BerKey(family, mode, behind(mode)), OitPipelines::buildBerProducer);
    }

    private static RenderPipeline buildBerProducer(BerKey key) {
        BerFamily family = key.family();
        OitMode mode = key.mode();
        RenderPipeline.Builder builder = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET)
                                                       .withLocation(ResourceUtil.rl(
                                                               "pipeline/oit/ber" + family.suffix
                                                                       + modeName(mode, key.behind())))
                                                       .withVertexShader(BER_VERTEX[family.ordinal()])
                                                       .withFragmentShader(berFragmentId(key))
                                                       .withVertexBinding(0, family.format)
                                                       .withPrimitiveTopology(PrimitiveTopology.QUADS)
                                                       .withDepthStencilState(OIT_PRODUCER_DEPTH_STATE)
                                                       .withCull(family.cull)
                                                       .withBindGroupLayout(berOitSamplers(family, mode));

        return withOitColorTargets(builder, mode, "BER-OIT").build();
    }

    static RenderPipeline.Builder withOitColorTargets(RenderPipeline.Builder builder, OitMode mode,
                                                      String producerName) {
        return withOitColorTargets(builder, mode, OitFramebuffer.depthBoundsFormat(), producerName);
    }

    private static RenderPipeline.Builder withOitColorTargets(RenderPipeline.Builder builder, OitMode mode,
                                                              GpuFormat boundsFormat, String producerName) {
        switch (mode) {
            case DEPTH_RANGE -> builder.withColorTargetState(0,
                    PipelineOps.colorTarget(Optional.of(MAX_BLEND), boundsFormat, ColorTargetState.WRITE_ALL));
            case GENERATE_COEFFICIENTS -> {
                for (int i = 0; i < #if MC >= 26.4 OitFramebuffer.BINS #else 4 #endif; i++) {
                    builder.withColorTargetState(i, PipelineOps.colorTarget(Optional.of(BlendFunction.ADDITIVE),
                            OitFramebuffer.COEFFICIENTS_FORMAT, ColorTargetState.WRITE_ALL));
                }
            }
            case EVALUATE -> builder.withColorTargetState(0,
                    PipelineOps.colorTarget(Optional.of(BlendFunction.ADDITIVE), OitFramebuffer.ACCUMULATE_FORMAT,
                            ColorTargetState.WRITE_ALL));
            default ->
                    throw new IllegalArgumentException(producerName + " producer requires a non-OFF mode, got " + mode);
        }
        return builder;
    }

    private static BindGroupLayout berOitSamplers(BerFamily family, OitMode mode) {
        BindGroupLayout.Builder builder = BindGroupLayout.builder()
                                                         .withImageSampler("Sampler0");
        if (family.overlay) {
            builder.withImageSampler("Sampler1");
        }
        if (family.lightmap) {
            builder.withImageSampler("Sampler2");
        }
        return withOitReadSamplers(builder, mode).build();
    }

    private static Identifier vertexId(InstanceType<?> instanceType, boolean indirect, MaterialShaders materialShaders,
                                       boolean embedded, boolean debug) {
        return ResourceUtil.rl("codegen/oit/" + (indirect ? "indirect/" : "instancing/") + (embedded ? "embedded/" : "")
                + ResourceUtil.toDebugFileNameNoExtension(instanceType.vertexShader())
                + "__" + ResourceUtil.toDebugFileNameNoExtension(materialShaders.vertexSource())
                + (debug ? "__debug" : ""));
    }

    private static RenderPipeline buildProducer(ProducerKey key, ProducerState state) {
        OitMode mode = key.mode();
        RenderPipeline.Builder builder = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET)
                                                       .withLocation(ResourceUtil.rl("pipeline/oit/" + key.cacheName()
                                                               + state.cacheName()))
                                                       .withVertexShader(vertexId(key.instanceType(), key.indirect(),
                                                               key.materialShaders(), key.embedded(),
                                                               key.debug() != DebugMode.OFF))
                                                       .withFragmentShader(
                                                               producerFragmentId(mode, key.light(), key.indirect(),
                                                                       key.materialShaders(), key.smoothness(),
                                                                       key.cutout(), key.fog(), key.debug(),
                                                                       key.emission(), key.embeddedFragment()))
                                                       .withVertexBinding(0, InternalVertex.VERTEX_FORMAT)
                                                       .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                                                       .withDepthStencilState(state.depthStencil())
                                                       .withCull(state.cull());

        builder.withBindGroupLayout(producerBindGroup(mode, key.indirect(), key.embedded(), key.light()));
        if (!key.indirect() && key.materialShaders().vertexSource().equals(StandardMaterialShaders.LINE.vertexSource()))
            builder.withBindGroupLayout(BindGroupLayout.builder()
                                                       .withUniform("_FlwLineFrameUniforms", UniformType.UNIFORM_BUFFER)
                                                       .build());

        return withOitColorTargets(builder, mode, OitFramebuffer.INSTANCE_BOUNDS_FORMAT, "OIT").build();
    }

    private static BindGroupLayout producerBindGroup(OitMode mode, boolean indirect, boolean embedded,
                                                     LightShader _) {
        BindGroupLayout.Builder b = BindGroupLayout.builder();
        if (mode == OitMode.DEPTH_RANGE) {
            if (!(indirect && GlCompat.SUPPORTS_BINDLESS_TEXTURES)) {
                b.withImageSampler("Sampler0");
            }
            if (!indirect) {
                b.withUniform(INSTANCE_BUFFER_NAME, UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_UINT);
                b.withUniform("_FlwInstanceDraw", UniformType.UNIFORM_BUFFER);
            }
            b.withUniform("_FlwRenderOrigin", UniformType.UNIFORM_BUFFER);
        } else {
            if (!(indirect && GlCompat.SUPPORTS_BINDLESS_TEXTURES)) {
                b.withImageSampler("Sampler0");
            }
            b.withImageSampler("Sampler1")
             .withImageSampler("Sampler2");
            if (!indirect) {
                b.withUniform(INSTANCE_BUFFER_NAME, UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_UINT)
                 .withUniform(LIGHT_LUT_NAME, UniformType.TEXEL_BUFFER, GpuFormat.R32_UINT)
                 .withUniform(LIGHT_SECTIONS_NAME, UniformType.TEXEL_BUFFER, GpuFormat.R32_UINT);
            }
            withOitReadSamplers(b, mode);
            if (!indirect) {
                b.withUniform("_FlwInstanceDraw", UniformType.UNIFORM_BUFFER);
            }
            b.withUniform("_FlwRenderOrigin", UniformType.UNIFORM_BUFFER);
        }
        if (!indirect) {
            InstancingDrawSelector.addTo(b);
        }
        if (embedded && !indirect) {
            b.withUniform("_FlwEmbed", UniformType.UNIFORM_BUFFER);
        }
        return b.build();
    }

    #if MC < 26.4
    /**
     * {@link #composite} with a sorted block.
     */
    static RenderPipeline sortedComposite(boolean emission) {
        RenderPipeline pipeline = sortedCompositePipeline(emission);
        RenderPipelineCompiler.precompile(pipeline, SHADER_SOURCE);
        return pipeline;
    }

    private static RenderPipeline sortedCompositePipeline(boolean emission) {
        int variant = emission ? 1 : 0;
        if (SORTED_COMPOSITES[variant] == null) SORTED_COMPOSITES[variant] = buildComposite(emission, true);
        return SORTED_COMPOSITES[variant];
    }

    private static RenderPipeline buildComposite(boolean emission) {
        return buildComposite(emission, false);
    }

    private static RenderPipeline buildComposite(boolean emission, boolean sorted) {
        BindGroupLayout.Builder samplers = BindGroupLayout.builder()
                                                          .withImageSampler("_flw_accumulate")
                                                          .withImageSampler("_flw_depthRange");
        if (emission) {
            samplers.withImageSampler("_flw_emission");
        }
        return RenderPipeline.builder(RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET)
                             .withLocation(ResourceUtil.rl((emission ? "pipeline/oit/composite_emission"
                                     : "pipeline/oit/composite") + (sorted ? "_sorted" : "")))
                             .withVertexShader(FULLSCREEN_VERTEX)
                             .withFragmentShader(sorted ? emission ? SORTED_COMPOSITE_EMISSION_FRAGMENT
                                     : SORTED_COMPOSITE_FRAGMENT : emission ? COMPOSITE_EMISSION_FRAGMENT
                                     : COMPOSITE_FRAGMENT)
                             .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                             .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false, 0.0f, 0.0f))
                             .withCull(false)
                             .withBindGroupLayout(withCoefficientSamplers(samplers).build())
                             .withColorTargetState(0,
                                     PipelineOps.colorTarget(Optional.of(emission || sorted ? PREMULT_BLEND
                                                     : COMPOSITE_BLEND),
                                             GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_ALL))
                             .build();
    }

    private static RenderPipeline buildEmission() {
        return RenderPipeline.builder(RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET)
                             .withLocation(ResourceUtil.rl("pipeline/oit/emission"))
                             .withVertexShader(FULLSCREEN_VERTEX)
                             .withFragmentShader(EMISSION_FRAGMENT)
                             .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                             .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false, 0.0f, 0.0f))
                             .withCull(false)
                             .withBindGroupLayout(BindGroupLayout.builder()
                                                                 .withImageSampler("_flw_accumulate")
                                                                 .withImageSampler("_flw_emission")
                                                                 .build())
                             .withColorTargetState(0,
                                     PipelineOps.colorTarget(Optional.of(BlendFunction.ADDITIVE), GpuFormat.RGBA8_UNORM,
                                             ColorTargetState.WRITE_ALL))
                             .build();
    }

    #endif

    private static String modeName(@Nullable OitInsertMode mode) {
        return mode == null ? "wavelet" : mode.name().toLowerCase(Locale.ROOT);
    }

    private static Identifier uberMlabFragmentId(@Nullable OitInsertMode mode, LightShader light, MaterialShaders m,
                                                 LightSmoothness s, DebugMode debug, boolean emission,
                                                 boolean embedded, int sorted, ProgramGeneration generation) {
        Identifier id = ResourceUtil.rl(
                "codegen/oit/mlab/uber_frag/" + (sorted == 0 ? "" : "sorted" + sorted + "/")
                        + (embedded ? "embedded/" : "") + "g"
                        + generation.cutouts() + "_" + generation.fogs()
                        + "__" + ResourceUtil.toDebugFileNameNoExtension(light.source())
                        + "__" + ResourceUtil.toDebugFileNameNoExtension(m.fragmentSource())
                        + "__" + s.getSerializedName() + "_" + modeName(mode)
                        + (emission ? "_emission" : "")
                        + (debug == DebugMode.OFF ? "" : "__debug_" + debug.getSerializedName()));
        return id;
    }

    private static Identifier chunkMlabFragmentId(OitInsertMode mode, boolean linear) {
        Identifier id = ResourceUtil.rl(
                "codegen/oit/mlab/chunk_frag_" + mode.name().toLowerCase(Locale.ROOT) + (linear ? "_linear" : ""));
        CHUNK_MLAB_KEY.putIfAbsent(id, new ChunkMlabKey(mode, linear));
        return id;
    }

    private static Identifier mlabResolveFragmentId(MlabResolveKey key) {
        Identifier id = ResourceUtil.rl("codegen/oit/mlab/resolve_frag_" + key.mode().name().toLowerCase(Locale.ROOT)
                + (key.sorted() == 0 ? "" : "_sorted" + key.sorted()) + (key.emission() ? "_emission" : ""));
        MLAB_RESOLVE_KEY.putIfAbsent(id, key);
        return id;
    }

    /**
     * The uber insert producer of the material's shaders and state from the newest published generation, null before
     * the first; requests the current generation's. {@code prepare}: as {@link StatePipelines#select}.
     */
    public static @Nullable RenderPipeline uberMlab(Material material, OitInsertMode mode, boolean embedded,
                                                    boolean prepare) {
        return uberMlab(material, mode, embedded, 0, prepare);
    }

    /**
     * {@code sorted}: 0, or {@link SortedLayer}'s flags for the producer of a block, or {@link SortedLayer#ACTIVE} for
     * an additive one behind it. {@code mode}: null for a block among wavelet producers.
     */
    static @Nullable RenderPipeline uberMlab(Material material, @Nullable OitInsertMode mode, boolean embedded,
                                             int sorted, boolean prepare) {
        MlabUberKey key = new MlabUberKey(mode, material.light(), material.shaders(),
                BackendConfig.INSTANCE.lightSmoothness(), FrameUniforms.debugMode(), OitTransparency.additive(material),
                embedded, sorted);
        var group = UBER_MLAB.select(key, ProducerState.of(material), ProgramGeneration.current(), prepare);
        return group == null ? null : group[0];
    }

    private static RenderPipeline buildUberMlab(MlabUberKey key, ProducerState state, ProgramGeneration generation) {
        boolean debug = key.debug() != DebugMode.OFF;
        boolean block = key.sorted() != 0 && !key.emission();
        Identifier vertex = uberVertexId(key.material(), debug, key.embedded(), generation);
        if (block) vertex = vertex.withSuffix("__sorted");
        Identifier fragment = uberMlabFragmentId(key.mode(), key.light(), key.material(), key.smoothness(),
                key.debug(), key.emission(), key.embedded(), key.sorted(), generation);
        VERTEX_ASSEMBLY.putIfAbsent(vertex, new VertexAssembly(null, key.material(), key.embedded(), debug));
        MLAB_UBER_KEY.put(fragment, key);
        RenderPipeline.Builder builder = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET)
                                                       .withLocation(ResourceUtil.rl(
                                                               "pipeline/oit/mlab/uber_" + modeName(key.mode())
                                                                       + "_" + ResourceUtil.toDebugFileNameNoExtension(
                                                                       key.light().source())
                                                                       + "_" + ResourceUtil.toDebugFileNameNoExtension(
                                                                       key.material().fragmentSource())
                                                                       + "_" + key.smoothness().getSerializedName()
                                                                       + (key.emission() ? "_emission" : "")
                                                                       + (key.sorted() == 0 ? "" : "_sorted" + key.sorted())
                                                                       + (key.embedded() ? "_embedded" : "")
                                                                       + (key.debug() == DebugMode.OFF ? "" : "_debug_" + key.debug()
                                                                                                                             .getSerializedName())
                                                                       + state.cacheName()))
                                                       .withVertexShader(vertex)
                                                       .withFragmentShader(fragment)
                                                       .withVertexBinding(0, InternalVertex.VERTEX_FORMAT)
                                                       .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                                                       .withDepthStencilState(state.depthStencil())
                                                       .withCull(state.cull())
                                                       .withBindGroupLayout(key.mode() == null
                                                               ? sortedWaveletBindGroup() : uberMlabBindGroup(
                                                               key.emission() || (key.sorted() & SortedLayer.LAYERS) != 0));
        if (block) {
            // GlSortedLayer sets each target's own blend.
            int[] targets = SortedLayer.targets(key.sorted());
            for (int i = 0; i < targets.length; i++) {
                builder.withColorTargetState(i, PipelineOps.colorTarget(Optional.of(PREMULT_BLEND),
                        SortedLayer.format(targets[i]), ColorTargetState.WRITE_ALL));
            }
            return builder.build();
        }
        builder.withColorTargetState(0, key.emission()
                                                               ? PipelineOps.colorTarget(
                                                               Optional.of(BlendFunction.ADDITIVE),
                                                               OitFramebuffer.ACCUMULATE_FORMAT,
                                                               ColorTargetState.WRITE_ALL)
                                                               : MLAB_NO_COLOR);
        return builder.build();
    }

    private static BindGroupLayout sortedWaveletBindGroup() {
        #if MC >= 26.4
        // 26.4: depth bins replace the wavelets.
        throw new UnsupportedOperationException();
        #else
        BindGroupLayout.Builder b = BindGroupLayout.builder();
        if (!GlCompat.SUPPORTS_BINDLESS_TEXTURES) {
            b.withImageSampler("Sampler0");
        }
        b.withImageSampler("Sampler1").withImageSampler("Sampler2").withImageSampler("_flw_depthRange")
         .withUniform("_FlwRenderOrigin", UniformType.UNIFORM_BUFFER);
        return withCoefficientSamplers(b).build();
        #endif
    }

    /**
     * {@code emission}: the {@code ORDER_INDEPENDENT_ADDITIVE} reader, which also attenuates by the resolve layers.
     */
    private static BindGroupLayout uberMlabBindGroup(boolean emission) {
        BindGroupLayout.Builder b = BindGroupLayout.builder();
        if (!GlCompat.SUPPORTS_BINDLESS_TEXTURES) {
            b.withImageSampler("Sampler0");
        }
        b.withImageSampler("Sampler1")
         .withImageSampler("Sampler2")
         .withUniform("_FlwRenderOrigin", UniformType.UNIFORM_BUFFER);
        #if MC < 26.3
        if (emission) {
            withLayerSamplers(b);
        }
        #endif
        return b.build();
    }

    /**
     * The instancing twin of {@link #uberMlab}: null until published; requests it.
     */
    public static @Nullable RenderPipeline instancedMlab(Material material, InstanceType<?> instanceType,
                                                         OitInsertMode mode, boolean embedded, boolean prepare) {
        var fragment = new InstancedMlabFragmentKey(mode, OitTransparency.additive(material), material.light(),
                material.shaders(), BackendConfig.INSTANCE.lightSmoothness(), material.cutout(), material.fog(),
                FrameUniforms.debugMode(), embedded && RenderPassShaders.readsEmbedded(material));
        var key = new InstancedMlabKey(instanceType, fragment, embedded);
        var group = INSTANCED_MLAB.select(key, ProducerState.of(material), ProgramGeneration.NONE, prepare);
        return group == null ? null : group[0];
    }

    private static RenderPipeline buildInstancedMlab(InstancedMlabKey key, ProducerState state) {
        InstancedMlabFragmentKey fragment = key.fragment();
        boolean debug = fragment.debug() != DebugMode.OFF;
        VERTEX_ASSEMBLY.putIfAbsent(vertexId(key.instanceType(), false, fragment.material(), key.embedded(), debug),
                new VertexAssembly(key.instanceType(), fragment.material(), key.embedded(), debug));
        INSTANCED_MLAB_FRAGMENT_KEY.putIfAbsent(fragment.id(), fragment);
        BindGroupLayout.Builder bindings = BindGroupLayout.builder()
                                                          .withImageSampler("Sampler0")
                                                          .withImageSampler("Sampler1")
                                                          .withImageSampler("Sampler2")
                                                          .withUniform(INSTANCE_BUFFER_NAME, UniformType.TEXEL_BUFFER,
                                                                  GpuFormat.RGBA32_UINT)
                                                          .withUniform("_FlwInstanceDraw", UniformType.UNIFORM_BUFFER)
                                                          .withUniform("_FlwRenderOrigin", UniformType.UNIFORM_BUFFER);
        InstancingDrawSelector.addTo(bindings);
        if (key.embedded()) {
            bindings.withUniform("_FlwEmbed", UniformType.UNIFORM_BUFFER);
        }
        #if MC < 26.3
        if (fragment.emission()) {
            withLayerSamplers(bindings);
        }
        #endif
        RenderPipeline.Builder builder = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET)
                                                       .withLocation(ResourceUtil.rl("pipeline/oit/mlab/"
                                                               + key.cacheName() + state.cacheName()))
                                                       .withVertexShader(vertexId(key.instanceType(), false,
                                                               fragment.material(), key.embedded(), debug))
                                                       .withFragmentShader(fragment.id())
                                                       .withVertexBinding(0, InternalVertex.VERTEX_FORMAT)
                                                       .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                                                       .withDepthStencilState(state.depthStencil())
                                                       .withCull(state.cull())
                                                       .withBindGroupLayout(bindings.build())
                                                       .withColorTargetState(0, fragment.emission()
                                                               ? PipelineOps.colorTarget(
                                                               Optional.of(BlendFunction.ADDITIVE),
                                                               OitFramebuffer.ACCUMULATE_FORMAT,
                                                               ColorTargetState.WRITE_ALL)
                                                               : MLAB_NO_COLOR);
        if (fragment.material().vertexSource().equals(StandardMaterialShaders.LINE.vertexSource()))
            builder.withBindGroupLayout(BindGroupLayout.builder()
                                                       .withUniform("_FlwLineFrameUniforms", UniformType.UNIFORM_BUFFER)
                                                       .build());
        return builder.build();
    }

    #if MC < 26.3
    private static BindGroupLayout.Builder withLayerSamplers(BindGroupLayout.Builder b) {
        for (String name : MLAB_LAYER_SAMPLERS) {
            b.withImageSampler(name);
        }
        return b;
    }
    #endif

    /**
     * {@code emission}: frames with {@code ORDER_INDEPENDENT_ADDITIVE} producers; adds {@code _flw_emission} inside the
     * resolve write.
     */
    public static RenderPipeline mlabResolve(OitInsertMode mode, boolean emission) {
        return mlabResolve(mode, emission, 0);
    }

    /**
     * {@code sorted}: {@link SortedLayer}'s flags, 0 without a sorted block.
     */
    static RenderPipeline mlabResolve(OitInsertMode mode, boolean emission, int sorted) {
        RenderPipeline pipeline = mlabResolvePipeline(mode, emission, sorted);
        RenderPipelineCompiler.precompile(pipeline, SHADER_SOURCE);
        return pipeline;
    }

    private static RenderPipeline mlabResolvePipeline(OitInsertMode mode, boolean emission, int sorted) {
        return MLAB_RESOLVE_CACHE.computeIfAbsent(new MlabResolveKey(mode, emission, sorted),
                OitPipelines::buildMlabResolve);
    }

    /**
     * Whether what resolves a frame with a sorted block is built, with emission and without; requests it.
     * {@code mode}: null for the wavelets' composite.
     */
    static boolean sortedResolvesReady(@Nullable OitInsertMode mode, int sorted) {
        var owner = ProgramAvailability.Feature.SORTED_BLOCKS;
        #if MC < 26.4
        if (mode == null) {
            return ready(sortedCompositePipeline(false), owner) & ready(sortedCompositePipeline(true), owner)
                    & ready(nearestDepthPipeline(), owner);
        }
        #endif
        return ready(mlabResolvePipeline(mode, false, sorted), owner)
                & ready(mlabResolvePipeline(mode, true, sorted), owner);
    }

    private static boolean ready(RenderPipeline pipeline, ProgramAvailability.Feature owner) {
        RenderPipelineCompiler.request(pipeline, SHADER_SOURCE, owner);
        return RenderPipelineCompiler.ready(pipeline);
    }

    #if MC < 26.4
    public static RenderPipeline boundsMerge() {
        if (boundsMergePipeline == null) {
            boundsMergePipeline = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET)
                                                .withLocation(ResourceUtil.rl("pipeline/oit/bounds_merge"))
                                                .withVertexShader(FULLSCREEN_VERTEX)
                                                .withFragmentShader(BOUNDS_MERGE_FRAGMENT)
                                                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                                                .withDepthStencilState(
                                                        new DepthStencilState(CompareOp.ALWAYS_PASS, false, 0.0f, 0.0f))
                                                .withCull(false)
                                                .withBindGroupLayout(BindGroupLayout.builder()
                                                                                    .withImageSampler(
                                                                                            "_flw_instanceBounds")
                                                                                    .build())
                                                .withColorTargetState(0, PipelineOps.colorTarget(Optional.of(MAX_BLEND),
                                                        OitFramebuffer.depthBoundsFormat(), ColorTargetState.WRITE_ALL))
                                                .build();
        }
        RenderPipelineCompiler.precompile(boundsMergePipeline, SHADER_SOURCE);
        return boundsMergePipeline;
    }

    public static RenderPipeline oitDepth() {
        if (depthPipeline == null) {
            depthPipeline = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET)
                                          .withLocation(ResourceUtil.rl("pipeline/oit/depth"))
                                          .withVertexShader(FULLSCREEN_VERTEX)
                                          .withFragmentShader(DEPTH_FRAGMENT)
                                          .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                                          .withDepthStencilState(WRITEBACK_DEPTH_STATE)
                                          .withCull(false)
                                          .withBindGroupLayout(BindGroupLayout.builder()
                                                                              .withImageSampler("_flw_accumulate")
                                                                              .withImageSampler("_flw_depthRange")
                                                                              .build())
                                          .withColorTargetState(0, PipelineOps.colorTarget(Optional.empty(),
                                                  GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_NONE))
                                          .build();
        }
        RenderPipelineCompiler.precompile(depthPipeline, SHADER_SOURCE);
        return depthPipeline;
    }

    #endif

    public static RenderPipeline mlabNearestDepth() {
        RenderPipeline pipeline = nearestDepthPipeline();
        RenderPipelineCompiler.precompile(pipeline, SHADER_SOURCE);
        return pipeline;
    }

    private static RenderPipeline nearestDepthPipeline() {
        if (mlabNearestDepthPipeline == null) {
            mlabNearestDepthPipeline = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET)
                                                     .withLocation(ResourceUtil.rl("pipeline/oit/mlab/nearest_depth"))
                                                     .withVertexShader(FULLSCREEN_VERTEX)
                                                     .withFragmentShader(MLAB_NEAREST_DEPTH_FRAGMENT)
                                                     .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                                                     .withDepthStencilState(WRITEBACK_DEPTH_STATE)
                                                     .withCull(false)
                                                     .withBindGroupLayout(
                                                             BindGroupLayout.builder()
                                                                            .withImageSampler("_flw_mlabNearest")
                                                                            .build())
                                                     .withColorTargetState(0, PipelineOps.colorTarget(Optional.empty(),
                                                             GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_NONE))
                                                     .build();
        }
        return mlabNearestDepthPipeline;
    }

    private static RenderPipeline buildMlabResolve(MlabResolveKey key) {
        BindGroupLayout.Builder samplers = BindGroupLayout.builder();
        #if MC < 26.3
        withLayerSamplers(samplers);
        #endif
        if (key.emission()) {
            samplers.withImageSampler("_flw_emission");
        }
        RenderPipeline.Builder builder = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET)
                                                       .withLocation(ResourceUtil.rl(
                                                               "pipeline/oit/mlab/resolve_" + key.mode().name()
                                                                                                 .toLowerCase(
                                                                                                         Locale.ROOT)
                                                                       + (key.sorted() == 0 ? "" : "_sorted" + key.sorted())
                                                                       + (key.emission() ? "_emission" : "")))
                                                       .withVertexShader(FULLSCREEN_VERTEX)
                                                       .withFragmentShader(mlabResolveFragmentId(key))
                                                       .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                                                       .withDepthStencilState(
                                                               new DepthStencilState(CompareOp.ALWAYS_PASS, false, 0.0f,
                                                                       0.0f))
                                                       .withCull(false)
                                                       .withBindGroupLayout(samplers.build())
                                                       .withColorTargetState(0,
                                                               PipelineOps.colorTarget(Optional.of(PREMULT_BLEND),
                                                                       GpuFormat.RGBA8_UNORM,
                                                                       ColorTargetState.WRITE_ALL))
                                                       // 26.2: GL_BLEND toggles globally, cached per index; unblended,
                                                       // a stale index-1 cache disables attachment 0's blend.
                                                       .withColorTargetState(1,
                                                               PipelineOps.colorTarget(Optional.of(PREMULT_BLEND),
                                                                       OitFramebuffer.NEAREST_DEPTH_FORMAT,
                                                                       ColorTargetState.WRITE_ALL));
        return builder.build();
    }

    #if MC >= 26.3
    public static RenderPipeline skyMlab(OitInsertMode mode) {
        var pipeline = SKY_MLAB_CACHE.computeIfAbsent(mode, OitPipelines::buildSkyMlab);
        RenderPipelineCompiler.precompile(pipeline, SHADER_SOURCE);
        return pipeline;
    }

    private static RenderPipeline buildSkyMlab(OitInsertMode mode) {
        String suffix = mode.name().toLowerCase(Locale.ROOT);
        var fragment = ResourceUtil.rl("codegen/oit/mlab/sky_frag_" + suffix);
        SKY_MLAB_MODE.put(fragment, mode);
        // The layer was depth-tested against opaque terrain. The fullscreen triangle has no scene depth.
        return RenderPipeline.builder(RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET)
                .withLocation(ResourceUtil.rl("pipeline/oit/mlab/sky_" + suffix))
                .withVertexShader(FULLSCREEN_VERTEX)
                .withFragmentShader(fragment)
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false, 0.0f, 0.0f))
                .withCull(false)
                .withBindGroupLayout(BindGroupLayout.builder()
                        .withImageSampler("_flw_layerColor")
                        .withImageSampler("_flw_layerDepth")
                        .build())
                .withColorTargetState(0, MLAB_NO_COLOR)
                .build();
    }
    #endif

    private static Identifier berMlabFragmentId(BerMlabKey key) {
        Identifier id = ResourceUtil.rl(
                "codegen/oit/mlab/ber_frag" + key.family().suffix + "_" + key.mode().name().toLowerCase(Locale.ROOT));
        BER_MLAB_KEY.putIfAbsent(id, key);
        return id;
    }

    public static RenderPipeline berMlab(BerFamily family, OitInsertMode mode) {
        RenderPipeline pipeline = BER_MLAB_CACHE.computeIfAbsent(new BerMlabKey(family, mode),
                OitPipelines::buildBerMlab);
        RenderPipelineCompiler.precompile(pipeline, SHADER_SOURCE);
        return pipeline;
    }

    private static RenderPipeline buildBerMlab(BerMlabKey key) {
        BerFamily family = key.family();
        BindGroupLayout.Builder samplers = BindGroupLayout.builder()
                                                          .withImageSampler("Sampler0");
        if (family.overlay) {
            samplers.withImageSampler("Sampler1");
        }
        if (family.lightmap) {
            samplers.withImageSampler("Sampler2");
        }
        return RenderPipeline.builder(RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET)
                             .withLocation(ResourceUtil.rl(
                                     "pipeline/oit/mlab/ber" + family.suffix + "_" + key.mode().name()
                                                                                        .toLowerCase(Locale.ROOT)))
                             .withVertexShader(BER_VERTEX[family.ordinal()])
                             .withFragmentShader(berMlabFragmentId(key))
                             .withVertexBinding(0, family.format)
                             .withPrimitiveTopology(PrimitiveTopology.QUADS)
                             .withDepthStencilState(OIT_PRODUCER_DEPTH_STATE)
                             .withCull(family.cull)
                             .withBindGroupLayout(samplers.build())
                             .withColorTargetState(0, MLAB_NO_COLOR)
                             .build();
    }

    private record ProducerFragmentKey(OitMode mode, LightShader light, boolean indirect, MaterialShaders material,
                                       LightSmoothness smoothness, CutoutShader cutout, FogShader fog,
                                       DebugMode debug, boolean emission, boolean embedded, boolean behind) {
    }

    private record VertexAssembly(InstanceType<?> type, MaterialShaders material, boolean embedded, boolean debug) {
    }

    private record ChunkFragmentKey(OitMode mode, boolean linear, boolean behind) {
    }

    private record BerKey(BerFamily family, OitMode mode, boolean behind) {
    }

    /**
     * The depth and cull state of an OIT producer, whose blend its pass owns.
     */
    private record ProducerState(DepthTest depthTest, boolean cull, boolean polygonOffset) {
        private static final ProducerState[] STATES = new ProducerState[DepthTest.values().length * 4];

        static ProducerState of(Material material) {
            var depthTest = material.depthTest();
            boolean cull = material.backfaceCulling();
            boolean polygonOffset = material.polygonOffset();
            int index = depthTest.ordinal() * 4 + (cull ? 2 : 0) + (polygonOffset ? 1 : 0);
            var state = STATES[index];
            if (state == null) {
                state = new ProducerState(depthTest, cull, polygonOffset);
                STATES[index] = state;
            }
            return state;
        }

        DepthStencilState depthStencil() {
            return new DepthStencilState(depthTest.compareOp, false, polygonOffset ? 1.0f : 0.0f,
                    polygonOffset ? 10.0f : 0.0f);
        }

        String cacheName() {
            return "_" + depthTest.name().toLowerCase(Locale.ROOT) + (cull ? "_cull" : "")
                    + (polygonOffset ? "_po" : "");
        }
    }

    private record ProducersKey(InstanceType<?> instanceType, LightShader light, MaterialShaders materialShaders,
                                LightSmoothness smoothness, CutoutShader cutout, FogShader fog, DebugMode debug,
                                boolean embedded, boolean embeddedFragment, boolean additive) {
    }

    private record UberProducersKey(LightShader light, MaterialShaders materialShaders, LightSmoothness smoothness,
                                    DebugMode debug, boolean additive, boolean embedded) {
    }

    private record UberProducerKey(LightShader light, MaterialShaders materialShaders, LightSmoothness smoothness,
                                   DebugMode debug, OitMode mode, boolean emission, boolean embedded,
                                   boolean behind) {
        String cacheName() {
            return "uber_" + ResourceUtil.toDebugFileNameNoExtension(light.source())
                    + "_" + ResourceUtil.toDebugFileNameNoExtension(materialShaders.vertexSource())
                    + "_" + ResourceUtil.toDebugFileNameNoExtension(materialShaders.fragmentSource())
                    + "_" + smoothness.getSerializedName() + modeName(mode, behind) + (emission ? "_emission" : "")
                    + (embedded ? "_embedded" : "")
                    + (debug == DebugMode.OFF ? "" : "_debug_" + debug.getSerializedName());
        }
    }

    private record MlabUberKey(@Nullable OitInsertMode mode, LightShader light, MaterialShaders material,
                               LightSmoothness smoothness, DebugMode debug, boolean emission, boolean embedded,
                               int sorted) {
    }

    private record ChunkMlabKey(OitInsertMode mode, boolean linear) {
    }

    private enum ChunkVertex {
        VANILLA("chunk"), VANILLA_MULTIDRAW("chunk"), SODIUM("chunk_sodium"), SODIUM_SETTLED("chunk_sodium_mdi"),
        SODIUM_FADING("chunk_sodium_mdi_fade");

        private final String path;

        ChunkVertex(String path) {
            this.path = path;
        }

        boolean sodium() {
            return this == SODIUM || this == SODIUM_SETTLED || this == SODIUM_FADING;
        }

        String assembleSodium(List<Identifier> overlays) {
            boolean mdi = this != SODIUM;
            return RenderPassShaders.assembleSodiumChunkOitVertex(mdi, this == SODIUM_FADING,
                    mdi ? DRAW_PARAMETERS : ShaderAssembly.NO_EXTRA, overlays);
        }
    }

    private sealed interface ChunkStage permits Wavelet, Insert {
    }

    private record Wavelet(OitMode mode, boolean behind) implements ChunkStage {
        Wavelet(OitMode mode) {
            this(mode, OitPipelines.behind(mode));
        }
    }

    private record Insert(OitInsertMode mode) implements ChunkStage {
    }

    // Sodium-arena producers read the live chunk vertex layout, which Iris swaps, and Sodium's fog shape.
    private record ChunkKey(ChunkVertex vertex, ChunkStage stage, boolean linear, VertexFormat format,
                            boolean spherical) {
    }

    private record MlabResolveKey(OitInsertMode mode, boolean emission, int sorted) {
    }

    private record BerMlabKey(BerFamily family, OitInsertMode mode) {
    }

    private record InstancedMlabFragmentKey(OitInsertMode mode, boolean emission, LightShader light,
                                            MaterialShaders material, LightSmoothness smoothness, CutoutShader cutout,
                                            FogShader fog, DebugMode debug, boolean embedded) {
        Identifier id() {
            return ResourceUtil.rl("codegen/oit/mlab/producer_frag/" + (embedded ? "embedded/" : "") + "ins_"
                    + ResourceUtil.toDebugFileNameNoExtension(light.source())
                    + "__" + ResourceUtil.toDebugFileNameNoExtension(material.fragmentSource())
                    + "__" + ResourceUtil.toDebugFileNameNoExtension(cutout.source())
                    + "__" + ResourceUtil.toDebugFileNameNoExtension(fog.source())
                    + "__" + smoothness.getSerializedName() + "_" + mode.name().toLowerCase(Locale.ROOT)
                    + (emission ? "_emission" : "")
                    + (debug == DebugMode.OFF ? "" : "__debug_" + debug.getSerializedName()));
        }
    }

    private record InstancedMlabKey(InstanceType<?> instanceType, InstancedMlabFragmentKey fragment,
                                    boolean embedded) {
        String cacheName() {
            return "instancing_" + fragment.mode().name().toLowerCase(Locale.ROOT)
                    + "_" + ResourceUtil.toDebugFileNameNoExtension(instanceType.vertexShader())
                    + "_" + ResourceUtil.toDebugFileNameNoExtension(fragment.light().source())
                    + "_" + ResourceUtil.toDebugFileNameNoExtension(fragment.material().vertexSource())
                    + "_" + ResourceUtil.toDebugFileNameNoExtension(fragment.material().fragmentSource())
                    + "_" + ResourceUtil.toDebugFileNameNoExtension(fragment.cutout().source())
                    + "_" + ResourceUtil.toDebugFileNameNoExtension(fragment.fog().source())
                    + "_" + fragment.smoothness().getSerializedName() + (fragment.emission() ? "_emission" : "")
                    + (embedded ? "_embedded" : "")
                    + (fragment.debug() == DebugMode.OFF ? "" : "_debug_" + fragment.debug().getSerializedName());
        }
    }

    private record ProducerKey(InstanceType<?> instanceType, LightShader light, MaterialShaders materialShaders,
                               LightSmoothness smoothness, CutoutShader cutout, FogShader fog, DebugMode debug,
                               OitMode mode, boolean indirect, boolean embedded, boolean embeddedFragment,
                               boolean emission) {
        String cacheName() {
            StringBuilder sb = new StringBuilder();
            sb.append(indirect ? "ind_" : "ins_")
              .append(ResourceUtil.toDebugFileNameNoExtension(instanceType.vertexShader()))
              .append('_')
              .append(ResourceUtil.toDebugFileNameNoExtension(light.source()))
              .append('_')
              .append(ResourceUtil.toDebugFileNameNoExtension(materialShaders.vertexSource()))
              .append('_')
              .append(ResourceUtil.toDebugFileNameNoExtension(materialShaders.fragmentSource()))
              .append('_')
              .append(ResourceUtil.toDebugFileNameNoExtension(cutout.source()))
              .append('_')
              .append(ResourceUtil.toDebugFileNameNoExtension(fog.source()))
              .append('_')
              .append(smoothness.getSerializedName())
              .append(mode.name)
              .append(emission ? "_emission" : "");
            if (debug != DebugMode.OFF) {
                sb.append("_debug_")
                  .append(debug.getSerializedName());
            }
            if (embedded) {
                sb.append(embeddedFragment ? "_embfrag" : "_emb");
            }
            return sb.toString().toLowerCase(Locale.ROOT);
        }
    }
}
