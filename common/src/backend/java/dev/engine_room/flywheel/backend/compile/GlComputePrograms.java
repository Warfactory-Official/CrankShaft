package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.api.compute.ComputeProgram;
import dev.engine_room.flywheel.backend.compile.component.ComputeSources;
import dev.engine_room.flywheel.backend.compile.core.ShaderCache;
import dev.engine_room.flywheel.backend.engine.compute.ComputeScheduler;
import dev.engine_room.flywheel.backend.engine.uniform.Uniforms;
import dev.engine_room.flywheel.backend.gl.GlCompat;
import dev.engine_room.flywheel.backend.gl.shader.GlProgram;
import dev.engine_room.flywheel.backend.gl.shader.ShaderType;
import dev.engine_room.flywheel.backend.glsl.GlslProfile;
import dev.engine_room.flywheel.backend.glsl.GlslVersion;
import dev.engine_room.flywheel.backend.glsl.ShaderSources;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

public final class GlComputePrograms extends ComputePrograms {
    private static final String[] NO_ATTRIBUTES = new String[0];

    GlComputePrograms(ShaderSources sources) {
        super(sources);
    }

    @Override
    protected boolean supports(ComputeProgram.Requirement requirement) {
        return switch (requirement) {
            case DOUBLE_PRECISION -> GlCompat.MAX_GLSL_VERSION.compareTo(GlslVersion.V400) >= 0
                    || GlCompat.CAPABILITIES.GL_ARB_gpu_shader_fp64;
            case SUBGROUPS -> GlCompat.CAPABILITIES.GL_KHR_shader_subgroup;
        };
    }

    @Override
    protected Build create(ComputeProgram program, String label) {
        return new Build(program, label);
    }

    /**
     * The driver's text, or null after a failure.
     */
    private @Nullable String source(Build build) {
        var program = build.program;
        try {
            return ShaderCache.source(GlCompat.MAX_GLSL_VERSION, GlslProfile.CORE, ShaderType.COMPUTE, build.label,
                    compilation -> {
                        IndirectPrograms.getComputeExtensions(GlCompat.MAX_GLSL_VERSION)
                                        .forEach(compilation::requireExtension);
                        if (program.requirements().contains(ComputeProgram.Requirement.DOUBLE_PRECISION)
                                && GlCompat.MAX_GLSL_VERSION.compareTo(GlslVersion.V400) < 0) {
                            compilation.requireExtension("GL_ARB_gpu_shader_fp64");
                        }
                        compilation.define("_FLW_SUBGROUP_SIZE", Integer.toString(GlCompat.SUBGROUP_SIZE));
                        preamble(program, compilation);
                    }, ComputeSources.assemble(program, sources));
        } catch (RuntimeException failure) {
            fail(build, failure, null);
            return null;
        }
    }

    @Override
    protected void start(ComputePrograms.Build requested) {
        var build = (Build) requested;
        if (!GlAsyncCompiler.available()) {
            link(List.of(build));
            return;
        }
        String source = source(build);
        if (source == null) return;
        build.pending = GlAsyncCompiler.submit(build.label, new int[]{ShaderType.COMPUTE.glEnum}, new String[]{source},
                new String[]{build.label}, NO_ATTRIBUTES, build::publish, failure -> {
                    build.pending = null;
                    fail(build, failure, source);
                });
    }

    /**
     * Builds the registered programs before returning, and {@code more} kernels with them.
     */
    public void warm(ComputeScheduler.Kernel... more) {
        link(registered(more));
    }

    private void link(List<? extends ComputePrograms.Build> builds) {
        var remaining = new ArrayList<Build>();
        for (var build : builds) {
            var linking = (Build) build;
            linking.source = source(linking);
            if (linking.source != null) remaining.add(linking);
        }
        // A batch publishes all of its programs or none, and names those that stopped it.
        while (!remaining.isEmpty()) {
            try (var batch = new GlCompilationBatch()) {
                for (var build : remaining) {
                    int shader = batch.shader(ShaderType.COMPUTE.glEnum, build.source, build.label);
                    batch.link(build.label, new int[]{shader}, NO_ATTRIBUTES, build::publish);
                }
                batch.finish(() -> {
                });
                for (var build : remaining) build.source = null;
                return;
            } catch (GlCompilationBatch.Failure failure) {
                for (var it = remaining.iterator(); it.hasNext(); ) {
                    var build = it.next();
                    if (!failure.programs().contains(build.label)) continue;
                    fail(build, failure, build.source);
                    build.source = null;
                    it.remove();
                }
            }
        }
    }

    @Override
    public void delete() {
        for (var build : builds.values()) ((Build) build).delete();
        builds.clear();
    }

    public static final class Build extends ComputePrograms.Build {
        private GlAsyncCompiler.@Nullable Pending pending;
        private @Nullable GlProgram linked;
        private @Nullable String source;

        private Build(ComputeProgram program, String label) {
            super(program, label);
        }

        private void publish(int handle) {
            pending = null;
            linked = new GlProgram(handle);
            Uniforms.setUniformBlockBindings(linked);
            linked.setUniformBlockBinding(ComputeSources.ARGS_BLOCK_NAME, ComputeSources.ARGS_BINDING_GL);
        }

        @Override
        public boolean ready() {
            return linked != null;
        }

        public GlProgram linked() {
            return linked;
        }

        private void delete() {
            if (pending != null) pending.cancel();
            if (linked != null) linked.delete();
        }
    }
}
