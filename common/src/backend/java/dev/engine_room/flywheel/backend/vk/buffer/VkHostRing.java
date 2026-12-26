package dev.engine_room.flywheel.backend.vk.buffer;

import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;

import java.util.ArrayList;
import java.util.List;

/**
 * Host-written memory for one submission: each submit index reuses the chunks of the submit two before it, which the
 * host's two-submit fence has completed. Render thread.
 */
public final class VkHostRing {
    private final int usage;
    private final long chunkBytes;
    private final int alignment;
    @SuppressWarnings("unchecked")
    private final List<VkBuffer>[] chunks = new List[]{new ArrayList<>(), new ArrayList<>()};
    private long submit = -1;
    private int parity;
    private int chunk;
    private long end;
    private long offset;

    /**
     * @param chunkBytes the size to grow by, less where the device limits buffers of this usage further
     * @param alignment  a power of two
     */
    public VkHostRing(int usage, long chunkBytes, int alignment) {
        this.usage = usage;
        this.chunkBytes = Math.min(chunkBytes, VkCaps.bufferSizeLimit(usage));
        this.alignment = alignment;
    }

    /**
     * @return the mapped address of {@code size} bytes at {@link #offset} in {@link #buffer}
     */
    public long allocate(long size) {
        long current = VkContext.encoder().currentSubmitIndex;
        if (current != submit) {
            submit = current;
            parity = (int) (current & 1);
            chunk = 0;
            end = 0;
        }
        var list = chunks[parity];
        while (chunk < list.size() && end + size > list.get(chunk).sizeBytes()) {
            chunk++;
            end = 0;
        }
        if (chunk == list.size()) list.add(new VkBuffer(usage, Math.max(chunkBytes, size)));
        offset = end;
        end = offset + size + alignment - 1 & -alignment;
        return list.get(chunk).mappedAddress() + offset;
    }

    /**
     * The buffer of the last {@link #allocate}.
     */
    public long buffer() {
        return chunks[parity].get(chunk).vkBuffer();
    }

    public long offset() {
        return offset;
    }

    public void delete() {
        for (var list : chunks) {
            list.forEach(VkBuffer::delete);
            list.clear();
        }
    }
}
