package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.backend.compile.component.UberCullComponent;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.compile.core.ShaderCache;
import dev.engine_room.flywheel.backend.engine.indirect.InstanceTypeIds;
import dev.engine_room.flywheel.backend.gl.shader.ShaderType;
import dev.engine_room.flywheel.backend.glsl.GlslVersion;
import dev.engine_room.flywheel.backend.glsl.ShaderSources;
import dev.engine_room.flywheel.backend.glsl.SourceComponent;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.shader.VkComputePipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderCompiler;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import dev.engine_room.flywheel.backend.vk.shader.VkUniformBlock;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.lwjgl.vulkan.VK10;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The far renderer's Vulkan compute kernels: {@link FarPrograms}' sources, transformed by
 * {@link VkShaderTransform#toVulkanFar} and laid out by the descriptors each declares. Owned by {@link VkPrograms}.
 */
public final class VkFarPrograms {
    private static final Identifier CULL_API_IMPL = ResourceUtil.rl("internal/indirect/cull_api_impl.glsl");
    private static final Pattern PUSH_NAME = Pattern.compile("\\b(?:uint|int|float)\\s+(\\w+)\\s*;");

    /**
     * A kernel: its pipeline, the set-0 descriptors it declares (binding to type), its push-constant names in offset
     * order and, for layered and opaque depth kernels, its parameter block at {@link #PARAMETERS}.
     */
    public record Kernel(VkComputePipeline pipeline, Map<Integer, Integer> bindings, List<String> push,
                         @Nullable VkUniformBlock parameters) {
        public Kernel(VkComputePipeline pipeline, Map<Integer, Integer> bindings, List<String> push) {
            this(pipeline, bindings, push, null);
        }
    }

    /**
     * The binding of the parameter block of kernels whose plain uniforms include more than scalars.
     */
    public static final int PARAMETERS = 47;

    public enum Source {
        ENTRIES("entries", false),
        PARTS("parts", false),
        BAKE_FINISH("bake_finish", false),
        BAKE_MIP("bake_mip", false),
        BAKE_COMPARE("bake_compare", false),
        LAYER_SORT("layer_sort", true),
        LAYER_MIP("layer_mip", true),
        LAYER_COPY("layer_copy", true),
        LAYER_COMPARE("layer_compare", true),
        OPAQUE_DEPTH("opaque_depth", false),
        OPAQUE_SNAPSHOT("opaque_snapshot", false),
        CULL("cull", false),
        BOUNDS("bounds", false),
        BRICKS("bricks", false);

        private final Identifier id;
        private final boolean layered;

        Source(String name, boolean layered) {
            id = ResourceUtil.rl("internal/far/" + name + ".glsl");
            this.layered = layered;
        }

        boolean uber() {
            return this == CULL || this == BOUNDS || this == BRICKS;
        }
    }

    private static final List<Source> PLAIN = List.of(Source.ENTRIES, Source.PARTS, Source.BAKE_FINISH,
            Source.BAKE_MIP, Source.BAKE_COMPARE, Source.OPAQUE_DEPTH, Source.OPAQUE_SNAPSHOT);
    private static final List<Source> LAYERED = List.of(Source.LAYER_SORT, Source.LAYER_MIP, Source.LAYER_COPY,
            Source.LAYER_COMPARE);
    private static final List<Source> UBER = List.of(Source.CULL, Source.BOUNDS, Source.BRICKS);

    private final ShaderSources sources;
    private final Map<Source, VkAsyncBuilds.Build<?>> plain = new EnumMap<>(Source.class);
    private final ProgramVersions<VkAsyncBuilds.Build<?>[]> uber = new ProgramVersions<>(VkAsyncBuilds.GROUP);
    private VkAsyncBuilds.Build<?> @Nullable [] selected;

    VkFarPrograms(ShaderSources sources) {
        this.sources = sources;
    }

    /**
     * Requests the plain kernels and the current snapshot's row kernels; the snapshot the published row kernels
     * cover once the plain ones are built too, else null. Render thread, after the frame's build poll.
     */
    public InstanceTypeIds.@Nullable Snapshot prepare() {
        for (Source source : PLAIN) request(source);
        var current = InstanceTypeIds.snapshot();
        selected = uber.select(new ProgramGeneration(current.types().size(), 0, 0), current, snapshot -> {
            var group = new VkAsyncBuilds.Build<?>[UBER.size()];
            for (int i = 0; i < group.length; i++) {
                Source source = UBER.get(i);
                group[i] = VkAsyncBuilds.request(() -> build(source, snapshot), VkFarPrograms::delete);
            }
            return group;
        });
        for (Source source : PLAIN) {
            if (plain.get(source).result() == null) return null;
        }
        return selected == null ? null : snapshotOf(uber.generation());
    }

    /**
     * Requests the layered kernels without making opaque users wait for them. Render thread.
     */
    public boolean prepareLayers() {
        boolean ready = true;
        for (Source source : LAYERED) {
            request(source);
            ready &= plain.get(source).result() != null;
        }
        return ready;
    }

    /**
     * A built kernel; row kernels from the snapshot {@link #prepare} published.
     */
    public @Nullable Kernel kernel(Source source) {
        if (source.uber()) return (Kernel) selected[UBER.indexOf(source)].result();
        var build = plain.get(source);
        return build == null ? null : (Kernel) build.result();
    }

    void delete() {
        uber.release();
        for (var build : plain.values()) {
            var kernel = (Kernel) build.result();
            if (kernel != null) delete(kernel);
        }
        plain.clear();
    }

    private void request(Source source) {
        plain.computeIfAbsent(source, _ -> VkAsyncBuilds.request(() -> build(source, null), VkFarPrograms::delete));
    }

    // Type ids only append: a generation's snapshot is a prefix of the current one.
    private static InstanceTypeIds.Snapshot snapshotOf(ProgramGeneration generation) {
        var current = InstanceTypeIds.snapshot();
        return current.types().size() == generation.types() ? current
                : new InstanceTypeIds.Snapshot(current.types().subList(0, generation.types()));
    }

    private Kernel build(Source source, InstanceTypeIds.@Nullable Snapshot snapshot) {
        Compilation compilation = new Compilation();
        compilation.version(GlslVersion.V460);
        if (snapshot == null) compilation.define("_FLW_FAR_NO_ROWS");
        compilation.define(ShaderType.COMPUTE.define);
        compilation.define("_FLW_SUBGROUP_SIZE", Integer.toString(VkCaps.SUBGROUP_SIZE));
        compilation.define("_FLW_VK");
        if (VkCaps.SUBGROUP_BALLOT) {
            compilation.define("_FLW_HAS_SUBGROUP");
            compilation.requireExtension("GL_KHR_shader_subgroup_basic");
            compilation.requireExtension("GL_KHR_shader_subgroup_ballot");
        }
        List<SourceComponent> roots = snapshot == null ? List.of(sources.get(source.id))
                : List.of(sources.get(CULL_API_IMPL), new UberCullComponent(snapshot.types(), sources, false),
                sources.get(source.id));
        ShaderCache.expand(roots, compilation::appendComponent);
        String glsl = compilation.assembledSource();
        VkUniformBlock parameters = null;
        if (source.layered || source == Source.OPAQUE_DEPTH) {
            // Folded before the transform, which would move its scalars into push constants.
            var folded = VkUniformBlock.fold(glsl, "_FlwFarParameters", PARAMETERS);
            glsl = folded.glsl();
            parameters = folded.block();
        }
        String vk = VkShaderTransform.toVulkanFar(glsl, VkShaderTransform.Stage.COMPUTE);
        var declared = VkShaderTransform.declaredBindings(vk);
        int pushBytes = VkShaderTransform.pushConstantBytes(vk);
        String name = "far/" + source.name().toLowerCase() + (snapshot == null ? "" : snapshot.types().size());
        long module = VkShaderCompiler.compileModule(name, vk, VkShaderCompiler.KIND_COMPUTE);
        VkDescriptorLayout layout = null;
        try {
            List<VkDescriptorLayout.Binding> bindings = new ArrayList<>();
            declared.forEach((binding, type) -> bindings.add(new VkDescriptorLayout.Binding(binding, type,
                    VkDescriptorLayout.STAGE_COMPUTE)));
            layout = new VkDescriptorLayout(bindings, pushBytes, pushBytes == 0 ? 0 : VkDescriptorLayout.STAGE_COMPUTE);
            return new Kernel(new VkComputePipeline(layout, module), declared, pushNames(vk), parameters);
        } catch (Throwable failure) {
            if (layout != null) layout.delete();
            VK10.vkDestroyShaderModule(VkContext.vkDevice(), module, null);
            throw failure;
        }
    }

    private static List<String> pushNames(String vk) {
        int start = vk.indexOf("uniform _FlwDownsamplePush {");
        if (start < 0) return List.of();
        String block = vk.substring(start, vk.indexOf('}', start));
        List<String> names = new ArrayList<>();
        var matcher = PUSH_NAME.matcher(block);
        while (matcher.find()) names.add(matcher.group(1));
        return names;
    }

    private static void delete(Object kernel) {
        ((Kernel) kernel).pipeline().delete();
    }
}
