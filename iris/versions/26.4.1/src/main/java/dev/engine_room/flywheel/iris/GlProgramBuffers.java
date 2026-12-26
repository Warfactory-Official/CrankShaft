package dev.engine_room.flywheel.iris;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.samplers.PackSamplers;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Render-thread scratch owned by one Iris GL program. Only blocks in the linked layout are looked up during bind.
 * A guest's narrower pack layout leaves its external blocks to the draw.
 */
public final class GlProgramBuffers {
    private final ShaderResourceLayout packLayout;
    private final List<Storage> storage = new ArrayList<>();
    private final List<String> drawOnly = new ArrayList<>();
    private final List<GpuBufferSlice> frame = Arrays.asList(new GpuBufferSlice[1]);
    private final Map<String, List<GpuBufferSlice>> bindings = new HashMap<>();

    public GlProgramBuffers(ShaderResourceLayout layout, ShaderResourceLayout packLayout) {
        this.packLayout = packLayout;
        for (var descriptor : packLayout.descriptors()) {
            if (descriptor.kind() != ShaderResourceLayout.Kind.STORAGE_BUFFER) continue;
            int first = descriptor.originalBinding() == null ? 0 : descriptor.originalBinding();
            var slices = Arrays.asList(new GpuBufferSlice[descriptor.count()]);
            storage.add(new Storage(descriptor.name(), first, slices));
            bindings.put(descriptor.name(), slices);
        }
        for (var descriptor : layout.descriptors()) {
            if (descriptor.kind() == ShaderResourceLayout.Kind.UNIFORM_BUFFER
                    || descriptor.kind() == ShaderResourceLayout.Kind.STORAGE_BUFFER && !bindings.containsKey(descriptor.name())) {
                drawOnly.add(descriptor.name());
                bindings.put(descriptor.name(), null);
            }
        }
    }

    public ShaderResourceLayout packLayout() {
        return packLayout;
    }

    public Map<String, List<GpuBufferSlice>> prepare(PackSamplers pack) {
        // Relative storage resizes and the deferred pool can replace a buffer behind the same binding.
        for (int i = 0; i < storage.size(); i++) {
            var block = storage.get(i);
            for (int j = 0; j < block.slices.size(); j++) {
                var buffer = pack.getStorageBuffer(Math.addExact(block.first, j)).buffer();
                var previous = block.slices.get(j);
                if (previous == null || previous.buffer() != buffer) block.slices.set(j, buffer.slice());
            }
        }
        return bindings;
    }

    // Reset every draw override, including ones absent on this draw. Iris inserts the frame snapshot last.
    public void merge(Map<String, List<GpuBufferSlice>> draw) {
        for (int i = 0; i < storage.size(); i++) {
            var block = storage.get(i);
            bindings.put(block.name, draw.getOrDefault(block.name, block.slices));
        }
        for (int i = 0; i < drawOnly.size(); i++) {
            String name = drawOnly.get(i);
            bindings.put(name, draw.get(name));
        }
    }

    public List<GpuBufferSlice> frame(GpuBufferSlice slice) {
        frame.set(0, slice);
        return frame;
    }

    private record Storage(String name, int first, List<GpuBufferSlice> slices) {
    }
}
