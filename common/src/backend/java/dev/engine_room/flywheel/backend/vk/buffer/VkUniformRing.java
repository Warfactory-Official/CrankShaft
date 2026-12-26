package dev.engine_room.flywheel.backend.vk.buffer;

import org.lwjgl.vulkan.VK10;

/**
 * {@link VkHostRing} slices for uniform descriptors.
 */
public final class VkUniformRing {
    private final VkHostRing ring = new VkHostRing(VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, 1 << 16, 256);

    public Slice allocate(int size) {
        long address = ring.allocate(size);
        return new Slice(ring.buffer(), ring.offset(), address, size);
    }

    public void delete() {
        ring.delete();
    }

    public record Slice(long buffer, long offset, long address, long size) {
    }
}
