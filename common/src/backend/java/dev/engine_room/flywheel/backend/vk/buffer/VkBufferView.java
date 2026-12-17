package dev.engine_room.flywheel.backend.vk.buffer;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;

/**
 * A Mojang buffer naming a VkBuffer that its creator allocates, grows and deletes. Consumers bind it; they never
 * close, map or destroy it. Valid until the creator {@link #release releases} it. Render thread.
 */
public final class VkBufferView extends VulkanGpuBuffer {
    private static final int USAGE = GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_COPY_SRC | GpuBuffer.USAGE_VERTEX
            | GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_INDIRECT_PARAMETERS;
    private boolean released;

    public VkBufferView(long vkBuffer, long size) {
        super(vkBuffer, USAGE, size);
    }

    /**
     * The creator replaced or deleted the named buffer.
     */
    public void release() {
        released = true;
    }

    @Override
    public boolean isClosed() {
        return released;
    }

    @Override
    public void close() {
        throw new UnsupportedOperationException("A Vulkan buffer view is released by its creator");
    }

    @Override
    public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
        throw new UnsupportedOperationException("A Vulkan buffer view is never mapped");
    }

    @Override
    public void destroy() {
        throw new UnsupportedOperationException("A Vulkan buffer view is released by its creator");
    }
}
