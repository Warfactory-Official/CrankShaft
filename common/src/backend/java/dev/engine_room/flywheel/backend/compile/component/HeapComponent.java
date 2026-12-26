package dev.engine_room.flywheel.backend.compile.component;

import dev.engine_room.flywheel.api.compute.ComputeProgram;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.backend.engine.indirect.BufferBindings;
import dev.engine_room.flywheel.backend.glsl.SourceComponent;
import dev.engine_room.flywheel.lib.util.ResourceUtil;

import java.util.Collection;
import java.util.List;

/**
 * {@code uint flw_heap[]}, the memory behind every {@link dev.engine_room.flywheel.api.compute.GpuMemory}.
 */
public record HeapComponent(int binding, boolean writable) implements SourceComponent {
    public static final HeapComponent DRAW = new HeapComponent(BufferBindings.HEAP_DRAW, false);
    public static final HeapComponent CULL = new HeapComponent(BufferBindings.HEAP_CULL, false);
    public static final HeapComponent COMPUTE = new HeapComponent(BufferBindings.HEAP_COMPUTE, true);
    private static final String BLOCK = "_FlwHeap";
    private static final String COMPUTE_ACCESS = "\n#ifdef " + ComputeProgram.COHERENT_HEAP + "\ncoherent\n#endif\n";

    /**
     * Whether a program over {@code types} declares the heap.
     */
    public static boolean readBy(Collection<? extends InstanceType<?>> types) {
        for (InstanceType<?> type : types) {
            if (!type.structs().isEmpty()) return true;
        }
        return false;
    }

    /**
     * Whether an assembled stage declares the heap.
     */
    public static boolean declaredIn(String glsl) {
        return glsl.contains("buffer " + BLOCK + " {");
    }

    @Override
    public String name() {
        return ResourceUtil.rl("heap").toString();
    }

    @Override
    public Collection<? extends SourceComponent> included() {
        return List.of();
    }

    @Override
    public String source() {
        return "layout(std430, binding = " + binding + ") restrict " + (writable ? COMPUTE_ACCESS : "readonly ") + "buffer " + BLOCK
                + " {\n    uint flw_heap[];\n};\n";
    }
}
