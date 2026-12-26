package dev.engine_room.flywheel.api.compute;

import dev.engine_room.flywheel.api.instance.InstanceType;
import net.minecraft.resources.Identifier;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A complete compute shader: it declares its own local size and {@code main()}, and may use shared memory. Register
 * it with {@code ShaderWarmupRegistry} before resources load; otherwise its first use builds it in the background.
 *
 * <p>Besides {@link StructType}'s accessors it reads the frame uniforms, {@code uint flw_gameMillis},
 * {@code uint flw_arg(uint index)} and {@code float flw_argf(uint index)}, and may include library sources.</p>
 *
 * @param shader       {@code flywheel/} is implicitly prepended to the {@link Identifier}'s path
 * @param structs      the structs it loads or stores
 * @param instances    GLSL name to the instance type it stores: {@code "Puff"} generates {@code struct Puff} with the
 *                     layout's fields and {@code void Puff_store(uint block, uint slot, Puff value)}, where
 *                     {@code block} is an {@link InstanceBlock#address()}
 * @param defines      preprocessor flags applied before any source, including {@link #COHERENT_HEAP}
 * @param requirements device features it cannot run without
 */
public record ComputeProgram(Identifier shader, List<StructType> structs, Map<String, InstanceType<?>> instances,
                             List<String> defines, Set<Requirement> requirements) {
    /**
     * Declares the heap coherent for invocations communicating within a dispatch. In a work group the shader
     * must also order the accesses with {@code memoryBarrierBuffer()} and {@code barrier()}.
     */
    public static final String COHERENT_HEAP = "FLW_COHERENT_HEAP";

    public ComputeProgram {
        structs = List.copyOf(structs);
        instances = Map.copyOf(instances);
        defines = List.copyOf(defines);
        requirements = Set.copyOf(requirements);
    }

    public enum Requirement {
        DOUBLE_PRECISION,
        SUBGROUPS
    }
}
