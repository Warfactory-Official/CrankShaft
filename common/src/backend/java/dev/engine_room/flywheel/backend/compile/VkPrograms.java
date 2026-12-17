package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.compile.component.UberCullComponent;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.compile.core.ShaderCache;
import dev.engine_room.flywheel.backend.engine.indirect.InstanceTypeIds;
import dev.engine_room.flywheel.backend.gl.shader.ShaderType;
import dev.engine_room.flywheel.backend.glsl.GlslVersion;
import dev.engine_room.flywheel.backend.glsl.ShaderSources;
import dev.engine_room.flywheel.backend.glsl.SourceComponent;
import dev.engine_room.flywheel.backend.util.AtomicReferenceCounted;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.shader.VkComputePipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderCompiler;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.lwjgl.vulkan.VK12;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout.*;

/**
 * Vulkan analogue of {@code IndirectPrograms}: the ref-counted root of every raw-VK pipeline. Owns the
 * instance-path compute (uber cull / apply / HiZ downsample); the graphics pipelines live in per-domain factories.
 */
public class VkPrograms extends AtomicReferenceCounted {
    public static final Consumer<Compilation> VK = ctx -> ctx.define("_FLW_VK");
    public static final Consumer<Compilation> LOCAL_READ = ctx -> ctx.define("_FLW_OIT_LOCAL_READ");
    public static final Consumer<Compilation> BINDLESS = ctx -> {
        ctx.requireExtension("GL_EXT_nonuniform_qualifier");
        ctx.define("_FLW_BINDLESS");
        ctx.define("_FLW_BINDLESS_CAPACITY", String.valueOf(VkCaps.BINDLESS_TABLE_CAPACITY));
    };
    private static final Identifier CULL_API_IMPL = ResourceUtil.rl("internal/indirect/cull_api_impl.glsl");
    private static final Identifier CULL_MAIN = ResourceUtil.rl("internal/indirect/cull.glsl");

    private static final Identifier APPLY_MAIN = ResourceUtil.rl("internal/indirect/apply.glsl");
    private static final Identifier ORDER_MAIN = ResourceUtil.rl("internal/indirect/order.glsl");
    private static final Identifier SCATTER_MAIN = ResourceUtil.rl("internal/indirect/vk_scatter.glsl");
    private static final Identifier DOWNSAMPLE_FIRST = ResourceUtil.rl("internal/indirect/downsample_first.glsl");
    private static final Identifier DOWNSAMPLE_SECOND = ResourceUtil.rl("internal/indirect/downsample_second.glsl");
    private static final Identifier DOWNSAMPLE_FIRST_SMALL = ResourceUtil.rl(
            "internal/indirect/vk_downsample_first_small.glsl");
    private static final Identifier DOWNSAMPLE_SECOND_SMALL = ResourceUtil.rl(
            "internal/indirect/vk_downsample_second_small.glsl");
    @Nullable
    private static VkPrograms instance;
    private static boolean activeBindlessTextures;
    private static @Nullable Function<VkPrograms, VkMeshTerrainPrograms> meshTerrainFactory;

    public enum InstanceRoute {
        INDIRECT,
        DIRECT
    }

    public enum HiZRoute {
        MULTI_MIP,
        SINGLE_MIP,
        NONE
    }

    private final ShaderSources sources;
    private InstanceRoute instanceRoute;
    private final boolean drawIndex;
    private HiZRoute hiZRoute;
    private boolean gpuTerrainAccepted;
    private boolean gpuTranslucentTerrainAccepted;
    private final boolean bindlessTextures;
    private final boolean localRead;
    private final boolean descriptorBuffers;
    private final boolean scatterUploads;
    private final int depthFormat;
    private final VkUberPipelines uber;
    private final VkOitPipelines oit;
    private final VkMeshVisualPipelines meshVisual = new VkMeshVisualPipelines();
    private final VkTerrainPrograms terrain;
    private final VkFarPrograms far;
    private final VkFarPipelines farPipelines = new VkFarPipelines();
    private final ProgramVersions<VkAsyncBuilds.Build<?>[]> cull = new ProgramVersions<>(VkAsyncBuilds.GROUP);
    private final Map<GpuProgramKey, VkComputePipeline> gpuComputePipelines = new HashMap<>();
    private final @Nullable VkMeshTerrainPrograms meshTerrain;
    @Nullable
    private VkComputePipeline applyPipeline;
    @Nullable
    private VkComputePipeline orderPipeline;
    @Nullable
    private VkComputePipeline scatterPipeline;
    @Nullable
    private VkComputePipeline downsampleFirstPipeline;
    @Nullable
    private VkComputePipeline downsampleSecondPipeline;
    @Nullable
    private VkComputePipeline downsampleFirstSmallPipeline;
    @Nullable
    private VkComputePipeline downsampleSecondSmallPipeline;

    private VkPrograms(ShaderSources sources) {
        this.sources = sources;
        depthFormat = VkContext.mainDepthFormat();
        uber = new VkUberPipelines(depthFormat);
        oit = new VkOitPipelines(depthFormat, VkContext.mainColorFormat());
        terrain = new VkTerrainPrograms(sources, depthFormat);
        far = new VkFarPrograms(sources);
        hiZRoute = VkCaps.MULTI_MIP_HIZ && ProgramAvailability.allows(ProgramAvailability.Feature.HIZ_MULTI)
                ? HiZRoute.MULTI_MIP
                : VkCaps.SINGLE_MIP_HIZ && ProgramAvailability.allows(ProgramAvailability.Feature.HIZ_SINGLE)
                ? HiZRoute.SINGLE_MIP : HiZRoute.NONE;
        instanceRoute = VkCaps.GPU_INSTANCE_CULL && hiZRoute != HiZRoute.NONE
                && ProgramAvailability.allows(ProgramAvailability.Feature.INSTANCE_CULL)
                ? InstanceRoute.INDIRECT : InstanceRoute.DIRECT;
        drawIndex = ProgramAvailability.allows(ProgramAvailability.Feature.DRAW_INDEX);
        gpuTerrainAccepted = ProgramAvailability.allows(ProgramAvailability.Feature.OPAQUE_TERRAIN);
        gpuTranslucentTerrainAccepted = ProgramAvailability.allows(ProgramAvailability.Feature.TERRAIN_OIT);
        bindlessTextures = VkCaps.BINDLESS_TEXTURES_NEGOTIATED
                && ProgramAvailability.allows(ProgramAvailability.Feature.BINDLESS);
        localRead = VkCaps.DYNAMIC_RENDERING_LOCAL_READ_NEGOTIATED
                && ProgramAvailability.allows(ProgramAvailability.Feature.LOCAL_READ);
        descriptorBuffers = VkCaps.DESCRIPTOR_BUFFER_NEGOTIATED
                && ProgramAvailability.allows(ProgramAvailability.Feature.DESCRIPTOR_BUFFER);
        scatterUploads = VkCaps.MAX_PER_STAGE_DESCRIPTOR_STORAGE_BUFFERS >= 3
                && VkCaps.canComputeWorkgroup(32, 1, 1)
                && ProgramAvailability.allows(ProgramAvailability.Feature.INSTANCE_SCATTER);
        meshTerrain = meshTerrainFactory != null && VkCaps.MESH_SHADER_NEGOTIATED ? meshTerrainFactory.apply(this) : null;
    }

    /**
     * Mesh terrain tier registration at backend initialization, before the first program set.
     */
    public static void registerMeshTerrain(Function<VkPrograms, VkMeshTerrainPrograms> factory) {
        meshTerrainFactory = factory;
    }

    public @Nullable VkMeshTerrainPrograms meshTerrain() {
        return meshTerrain;
    }

    public InstanceRoute instanceRoute() {
        return instanceRoute;
    }

    public boolean drawIndex() {
        return drawIndex && instanceRoute == InstanceRoute.INDIRECT;
    }

    public HiZRoute hiZRoute() {
        return hiZRoute;
    }

    public boolean bindlessTextures() {
        return bindlessTextures;
    }

    public static boolean bindlessTexturesEnabled() {
        return activeBindlessTextures;
    }

    public boolean localRead() {
        return localRead;
    }

    public boolean descriptorBuffers() {
        return descriptorBuffers;
    }

    public boolean scatterUploads() {
        return scatterUploads;
    }

    public int depthFormat() {
        return depthFormat;
    }

    public boolean rejectInstanceRoute() {
        if (instanceRoute == InstanceRoute.DIRECT) {
            return false;
        }
        instanceRoute = InstanceRoute.DIRECT;
        return true;
    }

    public boolean rejectHiZRoute() {
        if (hiZRoute == HiZRoute.NONE) {
            return false;
        }
        hiZRoute = hiZRoute == HiZRoute.MULTI_MIP && VkCaps.SINGLE_MIP_HIZ
                && ProgramAvailability.allows(ProgramAvailability.Feature.HIZ_SINGLE)
                ? HiZRoute.SINGLE_MIP : HiZRoute.NONE;
        if (hiZRoute == HiZRoute.NONE) {
            instanceRoute = InstanceRoute.DIRECT;
        }
        return true;
    }

    public boolean usesGpuTerrain() {
        return gpuTerrainAccepted && VkCaps.GPU_OPAQUE_TERRAIN && hiZRoute != HiZRoute.NONE;
    }

    public boolean usesGpuTranslucentTerrain() {
        return gpuTranslucentTerrainAccepted && VkCaps.GPU_TRANSLUCENT_CULL && hiZRoute != HiZRoute.NONE;
    }

    public boolean rejectGpuTerrain() {
        boolean accepted = gpuTerrainAccepted;
        gpuTerrainAccepted = false;
        return accepted;
    }

    public boolean rejectGpuTranslucentTerrain() {
        boolean accepted = gpuTranslucentTerrainAccepted;
        gpuTranslucentTerrainAccepted = false;
        return accepted;
    }

    public static void reload(ShaderSources sources) {
        setInstance(new VkPrograms(sources));
    }

    public static VkPrograms rejectFeature(ProgramAvailability.Feature feature) {
        VkPrograms old = Objects.requireNonNull(instance);
        switch (feature) {
            case INSTANCE_CULL -> old.rejectInstanceRoute();
            case HIZ_MULTI, HIZ_SINGLE -> old.rejectHiZRoute();
            case OPAQUE_TERRAIN -> old.rejectGpuTerrain();
            case TERRAIN_OIT -> old.rejectGpuTranslucentTerrain();
            default -> {
            }
        }
        VkPrograms replacement = new VkPrograms(old.sources);
        if (old.hiZRoute.ordinal() > replacement.hiZRoute.ordinal()) {
            replacement.hiZRoute = old.hiZRoute;
        }
        if (old.instanceRoute == InstanceRoute.DIRECT || replacement.hiZRoute == HiZRoute.NONE) {
            replacement.instanceRoute = InstanceRoute.DIRECT;
        }
        replacement.gpuTerrainAccepted &= old.gpuTerrainAccepted;
        replacement.gpuTranslucentTerrainAccepted &= old.gpuTranslucentTerrainAccepted;
        setInstance(replacement);
        return replacement;
    }

    static void setInstance(@Nullable VkPrograms newInstance) {
        if (instance != null) {
            instance.release();
        }
        if (newInstance != null) {
            newInstance.acquire();
        }
        instance = newInstance;
        activeBindlessTextures = newInstance != null && newInstance.bindlessTextures;
    }

    @Nullable
    public static VkPrograms get() {
        return instance;
    }

    public static boolean allLoaded() {
        return instance != null;
    }

    public static void kill() {
        setInstance(null);
    }

    static <T> T optional(ProgramAvailability.Feature feature, Supplier<T> factory) {
        try {
            return factory.get();
        } catch (ProgramAvailability.Failure failure) {
            throw failure;
        } catch (BackendUnavailableException failure) {
            throw tagged(feature, failure);
        }
    }

    static BackendUnavailableException tagged(ProgramAvailability.Feature feature, BackendUnavailableException cause) {
        return cause instanceof ProgramAvailability.Failure ? cause : new ProgramAvailability.Failure(feature, cause);
    }

    static <T> T bindless(Supplier<T> factory) {
        return bindless(activeBindlessTextures, factory);
    }

    /**
     * {@link #bindless(Supplier)} with the mode the render thread sampled, for worker builds.
     */
    static <T> T bindless(boolean bindless, Supplier<T> factory) {
        return bindless ? optional(ProgramAvailability.Feature.BINDLESS, factory) : factory.get();
    }

    private static void destroyModule(long module) {
        if (module != 0L) {
            VK12.vkDestroyShaderModule(VkContext.vkDevice(), module, null);
        }
    }

    static long compileCompute(String name, List<SourceComponent> roots, String... extraDefines) {
        Compilation c = new Compilation();
        c.version(GlslVersion.V460);
        for (String define : extraDefines) {
            c.define(define);
        }
        c.define(ShaderType.COMPUTE.define);
        c.define("_FLW_SUBGROUP_SIZE", Integer.toString(VkCaps.SUBGROUP_SIZE));
        c.define("_FLW_VK");
        if (VkCaps.SUBGROUP_BALLOT) {
            c.define("_FLW_HAS_SUBGROUP");
            c.requireExtension("GL_KHR_shader_subgroup_basic");
            c.requireExtension("GL_KHR_shader_subgroup_ballot");
        }
        ShaderCache.expand(roots, c::appendComponent);
        String vk = VkShaderTransform.toVulkan(c.assembledSource(), VkShaderTransform.Stage.COMPUTE);
        return VkShaderCompiler.compileModule(name, vk, VkShaderCompiler.KIND_COMPUTE);
    }

    private static List<Binding> cullBindings() {
        List<Binding> b = new ArrayList<>();
        b.add(new Binding(0, TYPE_STORAGE_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(1, TYPE_STORAGE_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(2, TYPE_STORAGE_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(3, TYPE_STORAGE_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(6, TYPE_STORAGE_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(7, TYPE_STORAGE_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(16, TYPE_UNIFORM_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(17, TYPE_UNIFORM_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(18, TYPE_UNIFORM_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(19, TYPE_UNIFORM_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(10, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_COMPUTE));
        return b;
    }

    private static List<Binding> applyBindings() {
        List<Binding> b = new ArrayList<>();
        b.add(new Binding(3, TYPE_STORAGE_BUFFER, STAGE_COMPUTE));
        b.add(new Binding(4, TYPE_STORAGE_BUFFER, STAGE_COMPUTE));
        return b;
    }

    private static List<Binding> orderBindings() {
        List<Binding> b = new ArrayList<>();
        for (int binding : new int[]{0, 1, 2, 3, 4, 6}) {
            b.add(new Binding(binding, TYPE_STORAGE_BUFFER, STAGE_COMPUTE));
        }
        return b;
    }

    private static List<Binding> downsampleFirstBindings() {
        List<Binding> b = new ArrayList<>();
        b.add(new Binding(1, TYPE_STORAGE_IMAGE, STAGE_COMPUTE));
        b.add(new Binding(10, TYPE_COMBINED_IMAGE_SAMPLER, STAGE_COMPUTE));
        return b;
    }

    private static List<Binding> downsampleSecondBindings() {
        List<Binding> b = new ArrayList<>();
        for (int i = 0; i <= 6; i++) {
            b.add(new Binding(i, TYPE_STORAGE_IMAGE, STAGE_COMPUTE));
        }
        return b;
    }

    public VkUberPipelines uber() {
        return uber;
    }

    public VkOitPipelines oit() {
        return oit;
    }

    public VkMeshVisualPipelines meshVisual() {
        return meshVisual;
    }

    public VkTerrainPrograms terrain() {
        return terrain;
    }

    public VkFarPrograms far() {
        return far;
    }

    public VkFarPipelines farPipelines() {
        return farPipelines;
    }

    /**
     * The newest instance type snapshot's cull pipelines (pass 1 and pass 2) once both are built, null before the
     * first; builds the current snapshot's. Instances of later types get arbitrary visibility.
     */
    public @Nullable CullPipelines cullPipelines() {
        var snapshot = InstanceTypeIds.snapshot();
        var group = cull.select(new ProgramGeneration(snapshot.types().size(), 0, 0), snapshot, this::requestCull);
        return group == null ? null : new CullPipelines((VkComputePipeline) group[0].result(),
                (VkComputePipeline) group[1].result(), cull.generation().types());
    }

    private VkAsyncBuilds.Build<?>[] requestCull(InstanceTypeIds.Snapshot snapshot) {
        return new VkAsyncBuilds.Build<?>[]{requestCull(snapshot, false), requestCull(snapshot, true)};
    }

    private VkAsyncBuilds.Build<?> requestCull(InstanceTypeIds.Snapshot snapshot, boolean pass2) {
        return VkAsyncBuilds.request(() -> optional(ProgramAvailability.Feature.INSTANCE_CULL,
                () -> buildCull(snapshot, pass2)), VkComputePipeline::delete);
    }

    /**
     * {@code types}: the instance types both cover.
     */
    public record CullPipelines(VkComputePipeline pass1, VkComputePipeline pass2, int types) {
    }

    public VkComputePipeline applyPipeline() {
        if (applyPipeline == null) {
            applyPipeline = optional(ProgramAvailability.Feature.INSTANCE_CULL,
                    () -> buildComputePipeline("utilities/apply", APPLY_MAIN, applyBindings(), Integer.BYTES));
        }
        return applyPipeline;
    }

    public VkComputePipeline orderPipeline() {
        if (orderPipeline == null) {
            orderPipeline = optional(ProgramAvailability.Feature.INSTANCE_CULL,
                    () -> buildComputePipeline("utilities/order", ORDER_MAIN, orderBindings(), 0));
        }
        return orderPipeline;
    }

    public VkComputePipeline scatterPipeline() {
        if (scatterPipeline == null) {
            scatterPipeline = optional(ProgramAvailability.Feature.INSTANCE_SCATTER,
                    () -> buildComputePipeline("utilities/scatter", SCATTER_MAIN,
                            List.of(new Binding(0, TYPE_STORAGE_BUFFER, STAGE_COMPUTE),
                                    new Binding(1, TYPE_STORAGE_BUFFER, STAGE_COMPUTE),
                                    new Binding(2, TYPE_STORAGE_BUFFER, STAGE_COMPUTE)), Integer.BYTES));
        }
        return scatterPipeline;
    }

    public VkComputePipeline gpuSimulationPipeline(Identifier source, boolean doublePrecision, List<String> defines) {
        return gpuComputePipelines.computeIfAbsent(new GpuProgramKey(source, 8, 12, doublePrecision, defines),
                this::buildGpuComputePipeline);
    }

    public VkComputePipeline gpuSortPipeline(Identifier source) {
        return gpuComputePipelines.computeIfAbsent(new GpuProgramKey(source, 5, 4, false, List.of()),
                this::buildGpuComputePipeline);
    }

    public VkComputePipeline gpuPublishPipeline(Identifier source) {
        return gpuComputePipelines.computeIfAbsent(new GpuProgramKey(source, 4, 4, false, List.of()),
                this::buildGpuComputePipeline);
    }

    private VkComputePipeline buildGpuComputePipeline(GpuProgramKey key) {
        Compilation compilation = new Compilation();
        compilation.version(GlslVersion.V460);
        compilation.define(ShaderType.COMPUTE.define);
        compilation.define("_FLW_VK");
        for (String define : key.defines()) {
            compilation.define(define);
        }
        if (key.doublePrecision()) {
            compilation.requireExtension("GL_ARB_gpu_shader_fp64");
        }
        ShaderCache.expand(List.of(sources.get(key.source())), compilation::appendComponent);
        String source = VkShaderTransform.toVulkan(compilation.assembledSource(), VkShaderTransform.Stage.COMPUTE);
        long module = VkShaderCompiler.compileModule("population/" + key.source(), source,
                VkShaderCompiler.KIND_COMPUTE);
        List<Binding> bindings = new ArrayList<>();
        for (int i = 0; i < key.bindings(); i++) {
            bindings.add(new Binding(i, TYPE_STORAGE_BUFFER, STAGE_COMPUTE));
        }
        VkDescriptorLayout layout = null;
        try {
            layout = new VkDescriptorLayout(bindings, key.pushBytes(), key.pushBytes() == 0 ? 0 : STAGE_COMPUTE);
            return new VkComputePipeline(layout, module);
        } catch (Throwable failure) {
            if (layout != null) {
                layout.delete();
            }
            destroyModule(module);
            throw failure;
        }
    }

    private record GpuProgramKey(Identifier source, int bindings, int pushBytes, boolean doublePrecision,
                                 List<String> defines) {
    }

    public VkComputePipeline downsampleFirstPipeline() {
        if (hiZRoute == HiZRoute.SINGLE_MIP) {
            if (downsampleFirstSmallPipeline == null) {
                downsampleFirstSmallPipeline = optional(ProgramAvailability.Feature.HIZ_SINGLE,
                        () -> buildComputePipeline("hiz/downsample_first_small",
                                DOWNSAMPLE_FIRST_SMALL, downsampleFirstBindings(), 0));
            }
            return downsampleFirstSmallPipeline;
        }
        if (hiZRoute == HiZRoute.NONE) {
            throw new IllegalStateException("HiZ route is disabled");
        }
        if (downsampleFirstPipeline == null) {
            downsampleFirstPipeline = optional(ProgramAvailability.Feature.HIZ_MULTI,
                    () -> buildComputePipeline("hiz/downsample_first", DOWNSAMPLE_FIRST,
                            downsampleFirstBindings(), 0));
        }
        return downsampleFirstPipeline;
    }

    public VkComputePipeline downsampleSecondPipeline() {
        if (hiZRoute == HiZRoute.SINGLE_MIP) {
            if (downsampleSecondSmallPipeline == null) {
                downsampleSecondSmallPipeline = optional(ProgramAvailability.Feature.HIZ_SINGLE,
                        () -> buildComputePipeline("hiz/downsample_second_small",
                                DOWNSAMPLE_SECOND_SMALL, List.of(new Binding(0, TYPE_STORAGE_IMAGE, STAGE_COMPUTE),
                                        new Binding(1, TYPE_STORAGE_IMAGE, STAGE_COMPUTE)), 0));
            }
            return downsampleSecondSmallPipeline;
        }
        if (hiZRoute == HiZRoute.NONE) {
            throw new IllegalStateException("HiZ route is disabled");
        }
        if (downsampleSecondPipeline == null) {
            downsampleSecondPipeline = optional(ProgramAvailability.Feature.HIZ_MULTI,
                    () -> buildComputePipeline("hiz/downsample_second", DOWNSAMPLE_SECOND,
                            downsampleSecondBindings(), 8));
        }
        return downsampleSecondPipeline;
    }

    private VkComputePipeline buildComputePipeline(String name, Identifier source, List<Binding> bindings,
                                                   int pushBytes) {
        long module = compileCompute(name, List.of(sources.get(source)));
        VkDescriptorLayout layout = null;
        try {
            layout = new VkDescriptorLayout(bindings, pushBytes, pushBytes == 0 ? 0 : STAGE_COMPUTE);
            return new VkComputePipeline(layout, module);
        } catch (Throwable t) {
            if (layout != null) {
                layout.delete();
            }
            destroyModule(module);
            throw t;
        }
    }

    private VkComputePipeline buildCull(InstanceTypeIds.Snapshot snapshot, boolean pass2) {
        List<SourceComponent> roots = List.of(
                sources.get(CULL_API_IMPL),
                new UberCullComponent(snapshot.types(), sources),
                sources.get(CULL_MAIN));
        String name = "culling/uber" + snapshot.types().size() + (pass2 ? "_pass2" : "");
        long module = compileCompute(name, roots, pass2 ? "_FLW_CULL_PASS2" : "_FLW_CULL_VIS_OUT");
        VkDescriptorLayout layout = null;
        try {
            layout = new VkDescriptorLayout(cullBindings(), 0, 0);
            return new VkComputePipeline(layout, module);
        } catch (Throwable t) {
            if (layout != null) {
                layout.delete();
            }
            destroyModule(module);
            throw t;
        }
    }

    @Override
    protected void _delete() {
        gpuComputePipelines.values().forEach(VkComputePipeline::delete);
        gpuComputePipelines.clear();
        VkAsyncBuilds.join();
        if (meshTerrain != null) meshTerrain.delete();
        cull.release();
        if (applyPipeline != null) {
            applyPipeline.delete();
            applyPipeline = null;
        }
        if (orderPipeline != null) {
            orderPipeline.delete();
            orderPipeline = null;
        }
        if (scatterPipeline != null) {
            scatterPipeline.delete();
            scatterPipeline = null;
        }
        if (downsampleFirstPipeline != null) {
            downsampleFirstPipeline.delete();
            downsampleFirstPipeline = null;
        }
        if (downsampleSecondPipeline != null) {
            downsampleSecondPipeline.delete();
            downsampleSecondPipeline = null;
        }
        if (downsampleFirstSmallPipeline != null) {
            downsampleFirstSmallPipeline.delete();
            downsampleFirstSmallPipeline = null;
        }
        if (downsampleSecondSmallPipeline != null) {
            downsampleSecondSmallPipeline.delete();
            downsampleSecondSmallPipeline = null;
        }
        far.delete();
        farPipelines.delete();
        uber.delete();
        oit.delete();
        meshVisual.delete();
        terrain.delete();
    }
}
