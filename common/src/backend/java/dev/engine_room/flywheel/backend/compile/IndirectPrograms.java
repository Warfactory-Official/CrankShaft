package dev.engine_room.flywheel.backend.compile;

import com.google.common.collect.ImmutableList;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.backend.FlwBackend;
import dev.engine_room.flywheel.backend.compile.component.UberCullComponent;
import dev.engine_room.flywheel.backend.compile.core.CompilationHarness;
import dev.engine_room.flywheel.backend.compile.core.Compile;
import dev.engine_room.flywheel.backend.engine.indirect.InstanceTypeIds;
import dev.engine_room.flywheel.backend.engine.uniform.Uniforms;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.gl.shader.GlProgram;
import dev.engine_room.flywheel.backend.gl.shader.ShaderType;
import dev.engine_room.flywheel.backend.glsl.GlslVersion;
import dev.engine_room.flywheel.backend.glsl.ShaderSources;
import dev.engine_room.flywheel.backend.util.AtomicReferenceCounted;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Set;
import java.util.function.Function;

public class IndirectPrograms extends AtomicReferenceCounted {
    private static final Identifier CULL_SHADER_API_IMPL = ResourceUtil.rl("internal/indirect/cull_api_impl.glsl");
    private static final Identifier CULL_SHADER_MAIN = ResourceUtil.rl("internal/indirect/cull.glsl");
    private static final Identifier APPLY_SHADER_MAIN = ResourceUtil.rl("internal/indirect/apply.glsl");
    private static final Identifier ORDER_SHADER_MAIN = ResourceUtil.rl("internal/indirect/order.glsl");
    private static final Identifier SCATTER_SHADER_MAIN = ResourceUtil.rl("internal/indirect/scatter.glsl");
    private static final Identifier DOWNSAMPLE_FIRST = ResourceUtil.rl("internal/indirect/downsample_first.glsl");
    private static final Identifier DOWNSAMPLE_SECOND = ResourceUtil.rl("internal/indirect/downsample_second.glsl");
    private static final Identifier TERRAIN_REGION_TEST = ResourceUtil.rl("internal/indirect/terrain_region_test.comp");
    private static final Identifier TERRAIN_CULL = ResourceUtil.rl("internal/indirect/terrain_cull.comp");
    private static final Identifier TERRAIN_TRANSLUCENT_CULL_BUILD = ResourceUtil.rl(
            "internal/indirect/terrain_translucent_cull_build.comp");
    // The shader-pack guest's shadow pass: instances inside Iris's light frustum, supplied by the Iris module.
    private static final Identifier SHADOW_CULL_MAIN = ResourceUtil.rl("iris/shadow_cull.glsl");
    /**
     * Uniform block binding of the shadow cull's light frustum.
     */
    public static final int SHADOW_CULL_BINDING = 13;

    // The terrain HiZ-cull comps deref NV-bindless device pointers from the scene UBO on GL with NV_shader_buffer_load,
    // else bind the same buffers as SSBOs (_FLW_TERRAIN_SSBO); VK compiles them with descriptor SSBOs. The GL-only
    // extensions are declared here: a conditional #extension can't ride a body.
    private static final Set<Identifier> TERRAIN_CULL_UTILS = Set.of(TERRAIN_REGION_TEST, TERRAIN_CULL,
            TERRAIN_TRANSLUCENT_CULL_BUILD);

    private static final Compile<InstanceTypeIds.Snapshot> CULL = new Compile<>();
    private static final Compile<InstanceTypeIds.Snapshot> SHADOW_CULL = new Compile<>();
    private static final Compile<InstanceType<?>> SORTED_MERGE = new Compile<>();
    private static final Identifier SORTED_MERGE_MAIN = ResourceUtil.rl("internal/sorted_merge.comp");
    private static final Identifier SORTED_BATCHES = ResourceUtil.rl("internal/sorted_batches.comp");
    private static final Compile<Identifier> UTIL = new Compile<>();

    @Nullable
    private static IndirectPrograms instance;
    private static @Nullable Function<IndirectPrograms, GlMeshTerrainPrograms> meshTerrainFactory;

    private final CompilationHarness<InstanceTypeIds.Snapshot> culling;
    private final CompilationHarness<InstanceTypeIds.Snapshot> cullingPass2;
    private final CompilationHarness<InstanceTypeIds.Snapshot> cullingFrustum;
    private final CompilationHarness<Identifier> utils;
    private final GlComputePrograms compute;
    private final CompilationHarness<InstanceTypeIds.Snapshot> cullingShadow;
    private final ProgramVersions<InstanceTypeIds.Snapshot> shadowCull;
    private final CompilationHarness<InstanceType<?>> sortedMerging;
    private final @Nullable GlMeshTerrainPrograms meshTerrain;
    private final ProgramVersions<InstanceTypeIds.Snapshot> cull = new ProgramVersions<>(
            new ProgramVersions.Tracker<>() {
                @Override
                public ProgramVersions.State state(InstanceTypeIds.Snapshot snapshot) {
                    boolean ready = true;
                    for (var harness : cullHarnesses()) {
                        if (harness.ready(snapshot)) continue;
                        if (!harness.pending(snapshot)) return ProgramVersions.State.ABSENT;
                        ready = false;
                    }
                    return ready ? ProgramVersions.State.PUBLISHED : ProgramVersions.State.PENDING;
                }

                @Override
                public void release(InstanceTypeIds.Snapshot snapshot) {
                    for (var harness : cullHarnesses()) harness.release(snapshot);
                }
            });

    private IndirectPrograms(CompilationHarness<InstanceTypeIds.Snapshot> culling,
                             CompilationHarness<InstanceTypeIds.Snapshot> cullingPass2,
                             CompilationHarness<InstanceTypeIds.Snapshot> cullingFrustum,
                             CompilationHarness<Identifier> utils, GlComputePrograms compute,
                             CompilationHarness<InstanceTypeIds.Snapshot> cullingShadow,
                             CompilationHarness<InstanceType<?>> sortedMerging) {
        this.culling = culling;
        this.cullingPass2 = cullingPass2;
        this.cullingFrustum = cullingFrustum;
        this.utils = utils;
        this.compute = compute;
        this.cullingShadow = cullingShadow;
        this.sortedMerging = sortedMerging;
        shadowCull = versions(cullingShadow);
        meshTerrain = meshTerrainFactory != null && GlCompat.SUPPORTS_TERRAIN_MESH ? meshTerrainFactory.apply(this)
                : null;
    }

    private static ProgramVersions<InstanceTypeIds.Snapshot> versions(
            CompilationHarness<InstanceTypeIds.Snapshot> harness) {
        return new ProgramVersions<>(new ProgramVersions.Tracker<>() {
            @Override
            public ProgramVersions.State state(InstanceTypeIds.Snapshot snapshot) {
                return harness.ready(snapshot) ? ProgramVersions.State.PUBLISHED
                        : harness.pending(snapshot) ? ProgramVersions.State.PENDING
                        : ProgramVersions.State.ABSENT;
            }

            @Override
            public void release(InstanceTypeIds.Snapshot snapshot) {
                harness.release(snapshot);
            }
        });
    }

    // The newest published version, null before the first; requests the current snapshot's.
    private static InstanceTypeIds.@Nullable Snapshot select(ProgramVersions<InstanceTypeIds.Snapshot> versions,
                                                             CompilationHarness<InstanceTypeIds.Snapshot> harness) {
        InstanceTypeIds.Snapshot current = InstanceTypeIds.snapshot();
        return versions.select(new ProgramGeneration(current.types().size(), 0, 0), current, snapshot -> {
            harness.request(snapshot);
            return snapshot;
        });
    }

    /**
     * Mesh terrain tier registration at backend initialization, before the first program set.
     */
    public static void registerMeshTerrain(Function<IndirectPrograms, GlMeshTerrainPrograms> factory) {
        meshTerrainFactory = factory;
    }

    public @Nullable GlMeshTerrainPrograms meshTerrain() {
        return meshTerrain;
    }

    private static List<String> getExtensions(GlslVersion glslVersion) {
        var extensions = ImmutableList.<String>builder();
        if (glslVersion.compareTo(GlslVersion.V400) < 0) {
            extensions.add("GL_ARB_gpu_shader5");
        }
        if (glslVersion.compareTo(GlslVersion.V420) < 0) {
            extensions.add("GL_ARB_shading_language_420pack");
            extensions.add("GL_ARB_shader_image_load_store");
        }
        if (glslVersion.compareTo(GlslVersion.V430) < 0) {
            extensions.add("GL_ARB_shader_storage_buffer_object");
            extensions.add("GL_ARB_shader_image_size");
        }
        if (glslVersion.compareTo(GlslVersion.V460) < 0) {
            extensions.add("GL_ARB_shader_draw_parameters");
        }
        return extensions.build();
    }

    static List<String> getComputeExtensions(GlslVersion glslVersion) {
        var extensions = ImmutableList.<String>builder();

        extensions.addAll(getExtensions(glslVersion));

        if (glslVersion.compareTo(GlslVersion.V430) < 0) {
            extensions.add("GL_ARB_compute_shader");
        }
        return extensions.build();
    }

    static void reload(ShaderSources sources) {
        if (!GlCompat.SUPPORTS_INDIRECT) {
            return;
        }

        try {
            var extensions = getComputeExtensions(GlCompat.MAX_GLSL_VERSION);
            var cullingCompiler = createCullingCompiler(sources, extensions, "_FLW_CULL_VIS_OUT", "");
            var cullingPass2Compiler = createCullingCompiler(sources, extensions, "_FLW_CULL_PASS2", "_pass2");
            var cullingFrustumCompiler = createCullingCompiler(sources, extensions, "_FLW_CULL_FRUSTUM_ONLY",
                    "_frustum");
            var utilCompiler = createUtilCompiler(sources, extensions);

            IndirectPrograms newInstance = new IndirectPrograms(cullingCompiler, cullingPass2Compiler,
                    cullingFrustumCompiler, utilCompiler, new GlComputePrograms(sources),
                    createShadowCullingCompiler(sources), createSortedMergeCompiler(sources, extensions));

            setInstance(newInstance);
        } catch (Throwable t) {
            FlwBackend.LOGGER.error("[indirect] reload FAILED (instance left null)", t);
        }
    }

    private static CompilationHarness<InstanceTypeIds.Snapshot> createCullingCompiler(ShaderSources sources,
                                                                                      List<String> extensions,
                                                                                      String variant, String suffix) {
        return CULL.program()
                   .link(CULL.shader(GlCompat.MAX_GLSL_VERSION, ShaderType.COMPUTE)
                             .nameMapper(snapshot -> "culling/uber" + snapshot.types().size() + suffix)
                             .requireExtensions(extensions)
                             .define("_FLW_SUBGROUP_SIZE", GlCompat.SUBGROUP_SIZE)
                             .onCompile((_, ctx) -> {
                                 ctx.define(variant);
                                 if (GlCompat.CAPABILITIES.GL_KHR_shader_subgroup) {
                                     ctx.define("_FLW_HAS_SUBGROUP");
                                     ctx.requireExtension("GL_KHR_shader_subgroup_basic");
                                     ctx.requireExtension("GL_KHR_shader_subgroup_ballot");
                                 }
                             })
                             .withResource(CULL_SHADER_API_IMPL)
                             .with((snapshot, loader) -> new UberCullComponent(snapshot.types(), loader,
                                     HeapSupport.GL_INDIRECT))
                             .withResource(CULL_SHADER_MAIN))
                   .postLink((_, program) -> Uniforms.setUniformBlockBindings(program))
                   .harness("culling" + suffix, sources);
    }

    private static CompilationHarness<InstanceTypeIds.Snapshot> createShadowCullingCompiler(ShaderSources sources) {
        return SHADOW_CULL.program()
                          .link(SHADOW_CULL.shader(GlCompat.MAX_GLSL_VERSION, ShaderType.COMPUTE)
                                           .nameMapper(snapshot -> "culling/shadow_uber" + snapshot.types().size())
                                           .requireExtensions(List.of())
                                           .withResource(CULL_SHADER_API_IMPL)
                                           .with((snapshot, loader) -> new UberCullComponent(snapshot.types(),
                                                   loader, HeapSupport.GL_INDIRECT))
                                           .withResource(SHADOW_CULL_MAIN))
                          .postLink((_, program) -> {
                              Uniforms.setUniformBlockBindings(program);
                              program.setUniformBlockBinding("_FlwShadowCull", SHADOW_CULL_BINDING);
                          })
                          .harness("culling_shadow", sources);
    }

    private static CompilationHarness<InstanceType<?>> createSortedMergeCompiler(ShaderSources sources,
                                                                                 List<String> extensions) {
        return SORTED_MERGE.program()
                           .link(SORTED_MERGE.shader(GlCompat.MAX_GLSL_VERSION, ShaderType.COMPUTE)
                                             .nameMapper(type -> "sorted_merge/"
                                                     + ResourceUtil.toDebugFileNameNoExtension(type.cullShader()))
                                             .requireExtensions(extensions)
                                             .withResource(CULL_SHADER_API_IMPL)
                                             .with((type, loader) -> new UberCullComponent(List.of(type), loader,
                                                     HeapSupport.GL_INDIRECT))
                                             .withResource(SORTED_MERGE_MAIN))
                           .postLink((_, program) -> Uniforms.setUniformBlockBindings(program))
                           .harness("sorted_merge", sources);
    }

    /**
     * A compiler for utility shaders, directly compiles the shader at the resource location specified by the parameter.
     */
    private static CompilationHarness<Identifier> createUtilCompiler(ShaderSources sources, List<String> extensions) {
        return UTIL.program()
                   .link(UTIL.shader(GlCompat.MAX_GLSL_VERSION, ShaderType.COMPUTE)
                             .nameMapper(resourceLocation -> "utilities/" + ResourceUtil.toDebugFileNameNoExtension(
                                     resourceLocation))
                             .requireExtensions(extensions)
                             .define("_FLW_SUBGROUP_SIZE", GlCompat.SUBGROUP_SIZE)
                             .onCompile((id, ctx) -> {
                                 if (id.equals(ORDER_SHADER_MAIN) && GlCompat.CAPABILITIES.GL_KHR_shader_subgroup) {
                                     ctx.define("_FLW_HAS_SUBGROUP");
                                     ctx.requireExtension("GL_KHR_shader_subgroup_basic");
                                     ctx.requireExtension("GL_KHR_shader_subgroup_ballot");
                                 }
                                 if (!TERRAIN_CULL_UTILS.contains(id)) {
                                     return;
                                 }
                                 if (GlCompat.SUPPORTS_NV_BUFFER_LOAD) {
                                     ctx.requireExtension("GL_NV_gpu_shader5");
                                     ctx.requireExtension("GL_NV_shader_buffer_load");
                                 } else {
                                     ctx.define("_FLW_TERRAIN_SSBO");
                                 }
                             })
                             .withResource(s -> s))
                   .harness("utilities", sources);
    }

    static void setInstance(@Nullable IndirectPrograms newInstance) {
        if (instance != null) {
            instance.release();
        }
        if (newInstance != null) {
            newInstance.acquire();
        }
        instance = newInstance;
    }

    @Nullable
    public static IndirectPrograms get() {
        return instance;
    }

    public static boolean allLoaded() {
        return instance != null;
    }

    public static void kill() {
        setInstance(null);
    }

    /**
     * Warm-up: the current snapshot's cull programs, compiled now.
     */
    public void warmCulling() {
        InstanceTypeIds.Snapshot snapshot = InstanceTypeIds.snapshot();
        for (var harness : cullHarnesses()) harness.get(snapshot);
    }

    /**
     * Warm-up: the current snapshot's shadow-frustum cull program, compiled now.
     */
    public void warmShadowCulling() {
        cullingShadow.get(InstanceTypeIds.snapshot());
    }

    /**
     * The newest snapshot whose shadow-frustum cull program is published, null before the first; requests the
     * current snapshot's. Instances of later types get arbitrary visibility.
     */
    public InstanceTypeIds.@Nullable Snapshot shadowCullSnapshot() {
        return select(shadowCull, cullingShadow);
    }

    public GlProgram getShadowCullingProgram(InstanceTypeIds.Snapshot snapshot) {
        return cullingShadow.get(snapshot);
    }

    /**
     * The newest snapshot whose cull programs (pass 1, pass 2, frustum-only) are all published, null before the
     * first; requests the current snapshot's. Instances of later types get arbitrary visibility.
     */
    public InstanceTypeIds.@Nullable Snapshot cullSnapshot() {
        InstanceTypeIds.Snapshot current = InstanceTypeIds.snapshot();
        return cull.select(new ProgramGeneration(current.types().size(), 0, 0), current, this::requestCulling);
    }

    private InstanceTypeIds.Snapshot requestCulling(InstanceTypeIds.Snapshot snapshot) {
        for (var harness : cullHarnesses()) harness.request(snapshot);
        return snapshot;
    }

    private List<CompilationHarness<InstanceTypeIds.Snapshot>> cullHarnesses() {
        return List.of(culling, cullingPass2, cullingFrustum);
    }

    public GlProgram getCullingProgram(InstanceTypeIds.Snapshot snapshot) {
        return culling.get(snapshot);
    }

    public GlProgram getCullingPass2Program(InstanceTypeIds.Snapshot snapshot) {
        return cullingPass2.get(snapshot);
    }

    public GlProgram getCullingFrustumProgram(InstanceTypeIds.Snapshot snapshot) {
        return cullingFrustum.get(snapshot);
    }

    public GlProgram getApplyProgram() {
        return utils.get(APPLY_SHADER_MAIN);
    }

    public GlProgram getComputeProgram(Identifier shader) {
        return utils.get(shader);
    }

    public GlComputePrograms compute() {
        return compute;
    }

    public GlProgram getOrderProgram() {
        return utils.get(ORDER_SHADER_MAIN);
    }

    /**
     * Merges sorted blocks of {@code type}; null until built, requesting it.
     */
    public @Nullable GlProgram sortedMergeProgram(InstanceType<?> type) {
        return sorted(sortedMerging, type);
    }

    /**
     * Null until built, requesting it.
     */
    public @Nullable GlProgram sortedBatchesProgram() {
        return sorted(utils, SORTED_BATCHES);
    }

    private static <K> @Nullable GlProgram sorted(CompilationHarness<K> harness, K key) {
        if (harness.ready(key)) return harness.get(key);
        harness.request(key, ProgramAvailability.Feature.SORTED_BLOCKS);
        return null;
    }

    public GlProgram getScatterProgram() {
        return utils.get(SCATTER_SHADER_MAIN);
    }

    public GlProgram getDownsampleFirstProgram() {
        return utils.get(DOWNSAMPLE_FIRST);
    }

    public GlProgram getDownsampleSecondProgram() {
        return utils.get(DOWNSAMPLE_SECOND);
    }

    public GlProgram getTerrainRegionTestProgram() {
        return utils.get(TERRAIN_REGION_TEST);
    }

    public GlProgram getTerrainCullProgram() {
        return utils.get(TERRAIN_CULL);
    }

    public GlProgram getTerrainTranslucentCullBuildProgram() {
        return utils.get(TERRAIN_TRANSLUCENT_CULL_BUILD);
    }

    @Override
    protected void _delete() {
        if (meshTerrain != null) meshTerrain.delete();
        culling.delete();
        cullingPass2.delete();
        cullingFrustum.delete();
        cullingShadow.delete();
        sortedMerging.delete();
        utils.delete();
        compute.delete();
    }
}
