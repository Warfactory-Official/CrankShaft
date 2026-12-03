package dev.engine_room.flywheel.iris.experimental;

import net.irisshaders.iris.vulkan.VulkanSamplerHeap;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * Distinct numbers for Iris's per-pack sampler heaps, whose descriptor handles a later heap may reuse.
 */
public final class HeapGenerations {
    private static final Map<VulkanSamplerHeap, Long> GENERATIONS = new WeakHashMap<>();
    private static long next;

    private HeapGenerations() {
    }

    public static synchronized long of(VulkanSamplerHeap heap) {
        return GENERATIONS.computeIfAbsent(heap, _ -> ++next);
    }
}
