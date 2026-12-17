package dev.engine_room.flywheel.iris.compile;

import com.mojang.renderpearl.api.vertex.VertexFormat;
import dev.engine_room.flywheel.iris.GuestProgramSamplers;
import net.irisshaders.iris.compat.dh.DHCompatInternal;
import net.irisshaders.iris.compat.dh.IrisDhProgram;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.samplers.PackSamplers;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import org.jspecify.annotations.Nullable;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A variant of one of Iris's DH programs: a second construction of that program, whose constructor applies this
 * variant's stages, inputs and resources while {@link #building} names it. Render thread.
 */
public abstract class DhProgramVariant {
    private static @Nullable DhProgramVariant building;
    /**
     * The variant's own uniforms, registered before {@link #build}.
     */
    protected final HostUniforms host;

    protected DhProgramVariant(String block) {
        host = new HostUniforms(block);
    }

    /**
     * The variant under construction, read by Iris's DH program constructor.
     */
    public static @Nullable DhProgramVariant building() {
        return building;
    }

    /**
     * Constructs the variant's program from the opaque DH program's own inputs.
     */
    protected IrisDhProgram build(DHCompatInternal compat, IrisRenderingPipeline parent, ProgramSource source) {
        return build(compat, parent, source, false);
    }

    /**
     * {@code translucent}: as Iris's transparent DH program, sampling the targets as they stand after translucents.
     */
    protected IrisDhProgram build(DHCompatInternal compat, IrisRenderingPipeline parent, ProgramSource source,
                                  boolean translucent) {
        building = this;
        try {
            return new IrisDhProgram(compat, parent, source, false, false, translucent);
        } finally {
            building = null;
        }
    }

    /**
     * As Iris's DH shadow program, into DH's shadow targets.
     */
    protected IrisDhProgram buildShadow(DHCompatInternal compat, IrisRenderingPipeline parent, ProgramSource source) {
        building = this;
        try {
            return new IrisDhProgram(compat, parent, source, false, true, false);
        } finally {
            building = null;
        }
    }

    /**
     * Iris's DH-transformed vertex and fragment stages, before its uniform and input patches.
     */
    public abstract Map<PatchShaderType, String> stages(Map<PatchShaderType, String> transformed);

    /**
     * Iris's patched stages, with the DH projection taken per draw and the variant's own uniforms in its block.
     */
    public Map<PatchShaderType, String> uniforms(Map<PatchShaderType, String> patched) {
        var renamed = new EnumMap<PatchShaderType, String>(PatchShaderType.class);
        patched.forEach((stage, source) -> renamed.put(stage, FarDhShaders.drawProjection(source)));
        return host.hoist(renamed);
    }

    /**
     * The vertex formats the variant's stages read, in place of DH's.
     */
    public List<VertexFormat> formats(List<VertexFormat> dh) {
        return dh;
    }

    /**
     * Resources binding the variant's engine storage blocks per draw.
     */
    public ProgramSamplers resources(PackSamplers pack, ShaderResourceLayout layout) {
        return new GuestProgramSamplers(pack, layout, storage());
    }

    protected abstract Set<String> storage();

    /**
     * After Iris registered the DH draw uniforms.
     */
    public abstract void register(DrawUniforms uniforms);

    /**
     * Before Iris finishes the program's samplers.
     */
    public abstract void register(ProgramSamplers resources);
}
