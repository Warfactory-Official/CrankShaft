package dev.engine_room.flywheel.backend.compile;

import dev.engine_room.flywheel.api.compute.ComputeProgram;
import dev.engine_room.flywheel.backend.compile.core.Compilation;
import dev.engine_room.flywheel.backend.engine.compute.ComputeScheduler;
import dev.engine_room.flywheel.backend.glsl.ShaderSources;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import dev.engine_room.flywheel.lib.util.ShaderWarmupRegistry;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * User compute programs of one resource generation. Their sources are not the engine's, so a failed build costs only
 * the program itself. Render thread, except where noted.
 */
public abstract class ComputePrograms {
    protected final ShaderSources sources;
    protected final Map<ComputeProgram, Build> builds = new HashMap<>();
    private final Set<ComputeProgram> failed = ConcurrentHashMap.newKeySet();
    private volatile boolean failures;

    protected ComputePrograms(ShaderSources sources) {
        this.sources = sources;
    }

    protected abstract boolean supports(ComputeProgram.Requirement requirement);

    protected abstract Build create(ComputeProgram program, String label);

    /**
     * Starts building in the background.
     */
    protected abstract void start(Build build);

    public abstract void delete();

    private boolean meetsRequirements(ComputeProgram program) {
        for (var requirement : program.requirements()) if (!supports(requirement)) return false;
        return true;
    }

    /**
     * Any thread.
     */
    public final boolean supports(ComputeProgram program) {
        return meetsRequirements(program) && !failed.contains(program);
    }

    /**
     * The program's build, started on the first request.
     */
    public final Build request(ComputeProgram program) {
        Build build = builds.get(program);
        if (build == null) {
            build = add(program);
            build.requested = true;
            if (meetsRequirements(program)) {
                start(build);
            } else {
                build.failed = true;
                FlwPrograms.LOGGER.error("Compute program {} needs {}, which this device does not support",
                        program.shader(), program.requirements());
            }
        }
        return build;
    }

    private Build add(ComputeProgram program) {
        Build build = create(program, "compute/" + ResourceUtil.toDebugFileNameNoExtension(program.shader()) + "_"
                + builds.size());
        builds.put(program, build);
        return build;
    }

    /**
     * New builds for the registered programs this device can run and, if there are any, the engine's kernels with
     * {@code more}, for a warm-up to complete.
     */
    protected final List<Build> registered(ComputeScheduler.Kernel... more) {
        var programs = new ArrayList<>(ShaderWarmupRegistry.computePrograms());
        if (!programs.isEmpty()) {
            programs.addAll(ComputeScheduler.Kernel.programs());
            for (var kernel : more) programs.add(kernel.program());
        }
        var added = new ArrayList<Build>();
        for (var program : programs) {
            if (!builds.containsKey(program) && meetsRequirements(program)) added.add(add(program));
        }
        return added;
    }

    /**
     * Whether a requested program has failed since the last call. Those of a warm-up fail before anything asks for them.
     */
    public final boolean takeFailures() {
        boolean taken = failures;
        if (taken) failures = false;
        return taken;
    }

    /**
     * Any thread.
     */
    protected final void fail(Build build, RuntimeException failure, @Nullable String source) {
        var text = new StringBuilder();
        if (source != null) {
            int line = 1;
            for (var it = source.lines().iterator(); it.hasNext(); ) {
                text.append(line++).append(": ").append(it.next()).append('\n');
            }
        }
        FlwPrograms.LOGGER.error("Compute program {} failed to build\n{}", build.program.shader(), text, failure);
        failed.add(build.program);
        build.failed = true;
        if (build.requested) failures = true;
    }

    /**
     * Extensions and flags ahead of any source.
     */
    protected static void preamble(ComputeProgram program, Compilation compilation) {
        if (program.requirements().contains(ComputeProgram.Requirement.SUBGROUPS)) {
            compilation.requireExtension("GL_KHR_shader_subgroup_basic");
            compilation.requireExtension("GL_KHR_shader_subgroup_ballot");
        }
        for (String define : program.defines()) compilation.define(define);
    }

    public abstract static class Build {
        protected final ComputeProgram program;
        protected final String label;
        private boolean requested;
        private volatile boolean failed;

        protected Build(ComputeProgram program, String label) {
            this.program = program;
            this.label = label;
        }

        public abstract boolean ready();

        public final boolean failed() {
            return failed;
        }
    }
}
