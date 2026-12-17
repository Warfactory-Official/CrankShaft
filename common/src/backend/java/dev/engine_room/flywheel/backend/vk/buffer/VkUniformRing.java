package dev.engine_room.flywheel.backend.vk.buffer;

import dev.engine_room.flywheel.backend.vk.VkContext;
import org.lwjgl.vulkan.VK10;

import java.util.ArrayList;
import java.util.List;

/**
 * Host-written uniform slices for one submission: each submit index reuses the chunks of the submit two before it,
 * which the host's two-submit fence has completed. Render thread.
 */
public final class VkUniformRing {
    private static final long CHUNK = 1 << 16;
    private static final int ALIGNMENT = 256;
    @SuppressWarnings("unchecked")
    private final List<VkBuffer>[] chunks = new List[]{new ArrayList<>(), new ArrayList<>()};
    private long submit = -1;
    private int parity;
    private int chunk;
    private long offset;

    public Slice allocate(int size) {
        long current = VkContext.encoder().currentSubmitIndex;
        if (current != submit) {
            submit = current;
            parity = (int) (current & 1);
            chunk = 0;
            offset = 0;
        }
        var list = chunks[parity];
        if (chunk < list.size() && offset + size > list.get(chunk).sizeBytes()) {
            chunk++;
            offset = 0;
        }
        if (chunk == list.size()) list.add(new VkBuffer(VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, Math.max(CHUNK, size)));
        var buffer = list.get(chunk);
        var slice = new Slice(buffer.vkBuffer(), offset, buffer.mappedAddress() + offset, size);
        offset = (offset + size + ALIGNMENT - 1) / ALIGNMENT * ALIGNMENT;
        return slice;
    }

    public void delete() {
        for (var list : chunks) {
            list.forEach(VkBuffer::delete);
            list.clear();
        }
    }

    public record Slice(long buffer, long offset, long address, long size) {
    }
}
