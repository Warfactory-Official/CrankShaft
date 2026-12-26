package dev.engine_room.flywheel.backend.engine.compute;

import dev.engine_room.flywheel.api.compute.ComputeProgram;
import dev.engine_room.flywheel.api.compute.ComputeTask;
import dev.engine_room.flywheel.api.compute.GpuCompute;
import dev.engine_room.flywheel.api.compute.GpuMemory;
import dev.engine_room.flywheel.api.compute.InstanceBlock;
import dev.engine_room.flywheel.api.compute.StructType;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.model.Model;
import dev.engine_room.flywheel.backend.compile.component.StructComponent;
import dev.engine_room.flywheel.backend.engine.embed.Environment;

import java.util.function.Function;

/**
 * An engine's compute, its instance blocks drawing in {@code environment}.
 */
public record GpuComputeImpl(ComputeScheduler scheduler, Environment environment) implements GpuCompute {
    @Override
    public boolean supports(ComputeProgram program) {
        return scheduler.supports(program);
    }

    @Override
    public GpuMemory allocate(StructType type, int count, GpuMemory.Usage usage) {
        return scheduler.heap().allocate(StructComponent.uints(type.layout()), count, usage);
    }

    @Override
    public InstanceBlock instances(InstanceType<?> type, Model model, int capacity, int bias,
                                   InstanceBlock.Slots slots) {
        return scheduler.instances(environment, type, model, capacity, bias, slots);
    }

    @Override
    public <T extends ComputeTask> T task(Object key, Function<GpuCompute, T> factory) {
        return scheduler.task(key, this, factory);
    }

    @Override
    public void release(Object key) {
        scheduler.release(key);
    }
}
