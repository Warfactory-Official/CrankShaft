package dev.engine_room.flywheel.backend.compile.component;

import dev.engine_room.flywheel.api.compute.ComputeProgram;
import dev.engine_room.flywheel.backend.compile.ShaderAssembly.RawSource;
import dev.engine_room.flywheel.backend.engine.indirect.BufferBindings;
import dev.engine_room.flywheel.backend.glsl.ShaderSources;
import dev.engine_room.flywheel.backend.glsl.SourceComponent;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * The sources of a {@link ComputeProgram}. Its interface is named blocks only.
 */
public final class ComputeSources {
    /**
     * {@code uvec4[4]}: the dispatch's arguments.
     */
    public static final String ARGS_BLOCK_NAME = "_FlwComputeArgs";
    public static final int ARGS_BYTES = 64;
    /**
     * OpenGL uniform buffer binding of {@link #ARGS_BLOCK_NAME}.
     */
    public static final int ARGS_BINDING_GL = 14;
    private static final Identifier FRAME_UNIFORMS = ResourceUtil.rl("internal/uniforms/frame.glsl");
    private static final Identifier ARGS = ResourceUtil.rl("internal/compute/args.glsl");
    private static final SourceComponent OBJECTS = new RawSource(ResourceUtil.rl("objects").toString(),
            "layout(std430, binding = " + BufferBindings.OBJECTS_COMPUTE + ") restrict buffer _FlwObjects {\n"
                    + "    uint _flw_objects[];\n"
                    + "};\n");

    private ComputeSources() {
    }

    /**
     * The program's roots in order. The caller supplies the version, extensions and defines; {@code _flw_objects} is
     * declared only for programs that store instances.
     */
    public static List<SourceComponent> assemble(ComputeProgram program, ShaderSources sources) {
        var roots = new ArrayList<SourceComponent>();
        roots.add(sources.get(FRAME_UNIFORMS));
        roots.add(sources.get(ARGS));
        roots.add(HeapComponent.COMPUTE);
        roots.addAll(StructComponent.of(program.structs(), HeapComponent.COMPUTE));
        // An immutable map's order differs between runs, and the text keys program binaries.
        var instances = new TreeMap<>(program.instances());
        if (!instances.isEmpty()) roots.add(OBJECTS);
        instances.forEach((name, type) -> roots.add(new InstanceStoreComponent(name, type)));
        roots.add(InstanceStructComponent.selecting(
                instances.values().stream().map(type -> type.layout()).toList(), sources.get(program.shader())));
        return roots;
    }
}
