package dev.engine_room.flywheel.backend.engine.far;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.engine_room.flywheel.backend.vk.buffer.VkBuffer;
import dev.engine_room.flywheel.backend.vk.buffer.VkBufferView;
import org.jspecify.annotations.Nullable;
import org.lwjgl.vulkan.VK10;

/**
 * Device-local storage of the Vulkan capture services, grown without its contents and named for host passes by a
 * {@link VkBufferView}. Render thread.
 */
final class VkServiceBuffer {
    private static final int USAGE = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT
            | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
    private final VkBuffer buffer = new VkBuffer(USAGE, 256, true);
    private @Nullable VkBufferView view;

    void ensure(long bytes) {
        if (buffer.ensureCapacityDiscard(bytes) && view != null) {
            view.release();
            view = null;
        }
    }

    long vk() {
        return buffer.vkBuffer();
    }

    long size() {
        return buffer.sizeBytes();
    }

    /**
     * Valid until the next growth.
     */
    GpuBuffer gpuBuffer() {
        if (view == null) view = new VkBufferView(buffer.vkBuffer(), buffer.sizeBytes());
        return view;
    }

    void delete() {
        if (view != null) view.release();
        buffer.delete();
    }
}
