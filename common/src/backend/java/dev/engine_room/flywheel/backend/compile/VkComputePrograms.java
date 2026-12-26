package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.api.compute.ComputeProgram;
import dev.engine_room.flywheel.backend.compile.component.ComputeSources;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.compile.core.ShaderCache;
import dev.engine_room.flywheel.backend.engine.compute.ComputeScheduler;
import dev.engine_room.flywheel.backend.engine.indirect.BufferBindings;
import dev.engine_room.flywheel.backend.gl.shader.ShaderType;
import dev.engine_room.flywheel.backend.glsl.GlslVersion;
import dev.engine_room.flywheel.backend.glsl.ShaderSources;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout.Binding;
import dev.engine_room.flywheel.backend.vk.shader.VkComputePipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderCompiler;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderTransform;
import org.jspecify.annotations.Nullable;

import java.util.List;

import static dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout.*;

public final class VkComputePrograms extends ComputePrograms {
    // One layout for all: a program leaves alone what it does not declare.
    private static final List<Binding> BINDINGS = List.of(
            new Binding(BufferBindings.HEAP_COMPUTE, TYPE_STORAGE_BUFFER, STAGE_COMPUTE),
            new Binding(BufferBindings.OBJECTS_COMPUTE, TYPE_STORAGE_BUFFER, STAGE_COMPUTE),
            new Binding(BufferBindings.MOVED_COMPUTE, TYPE_STORAGE_BUFFER, STAGE_COMPUTE),
            new Binding(VkShaderTransform.FRAME_UBO, TYPE_UNIFORM_BUFFER, STAGE_COMPUTE),
            new Binding(VkShaderTransform.COMPUTE_ARGS_UBO, TYPE_UNIFORM_BUFFER, STAGE_COMPUTE));

    VkComputePrograms(ShaderSources sources) {
        super(sources);
    }

    @Override
    protected boolean supports(ComputeProgram.Requirement requirement) {
        return switch (requirement) {
            case DOUBLE_PRECISION -> VkCaps.SHADER_FLOAT64_NEGOTIATED;
            case SUBGROUPS -> VkCaps.SUBGROUP_BALLOT;
        };
    }

    @Override
    protected Build create(ComputeProgram program, String label) {
        return new Build(program, label);
    }

    @Override
    protected void start(ComputePrograms.Build requested) {
        var build = (Build) requested;
        build.request = VkAsyncBuilds.request(() -> build(build), pipeline -> {
            if (pipeline != null) pipeline.delete();
        });
    }

    /**
     * A job per registered program, and per kernel of {@code more} with them, each complete when it returns.
     */
    public List<Runnable> warmJobs(ComputeScheduler.Kernel... more) {
        return registered(more).stream().<Runnable>map(build -> () -> start(build)).toList();
    }

    private @Nullable VkComputePipeline build(Build build) {
        String source = null;
        try {
            var program = build.program;
            var compilation = new Compilation();
            compilation.version(GlslVersion.V460);
            compilation.define(ShaderType.COMPUTE.define);
            compilation.define("_FLW_VK");
            compilation.define("_FLW_SUBGROUP_SIZE", Integer.toString(VkCaps.SUBGROUP_SIZE));
            preamble(program, compilation);
            ShaderCache.expand(ComputeSources.assemble(program, sources), compilation::appendComponent);
            source = compilation.assembledSource();
            source = VkShaderTransform.toVulkan(source, VkShaderTransform.Stage.COMPUTE);
            return pipeline(VkShaderCompiler.compileModule(build.label, source, VkShaderCompiler.KIND_COMPUTE));
        } catch (RuntimeException failure) {
            fail(build, failure, source);
            return null;
        }
    }

    private static VkComputePipeline pipeline(long module) {
        VkDescriptorLayout layout = null;
        try {
            layout = new VkDescriptorLayout(BINDINGS, 0, 0);
            return new VkComputePipeline(layout, module);
        } catch (Throwable failure) {
            if (layout != null) layout.delete();
            VkShaderCompiler.destroyModule(module);
            throw failure;
        }
    }

    /**
     * After pending builds have joined.
     */
    @Override
    public void delete() {
        for (var build : builds.values()) {
            var request = ((Build) build).request;
            if (request != null) VkAsyncBuilds.TRACKER.release(request);
        }
        builds.clear();
    }

    public static final class Build extends ComputePrograms.Build {
        private VkAsyncBuilds.@Nullable Build<VkComputePipeline> request;

        private Build(ComputeProgram program, String label) {
            super(program, label);
        }

        @Override
        public boolean ready() {
            return request != null && request.result() != null;
        }

        public VkComputePipeline pipeline() {
            return request.result();
        }
    }
}
