package dev.engine_room.flywheel.backend.engine.indirect;

import dev.engine_room.flywheel.backend.compile.OitInsertMode;
import dev.engine_room.flywheel.backend.vk.buffer.VkBuffer;
import org.jspecify.annotations.Nullable;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;

final class VkAbufferOitChain extends VkInsertOitChain {
    /**
     * Nodes per pixel where the sorted blocks blend among its samples instead of the wavelets'. Surfaces past that
     * average over the view are lost.
     */
    static final int STAND_IN_DEPTH = 4;

    private final int depth;
    @Nullable
    private VkBuffer nodes;
    @Nullable
    private VkBuffer counter;

    /**
     * {@code depth}: nodes per pixel.
     */
    VkAbufferOitChain(VkIndirectDrawManager m, OitFramebuffer framebuffer, int depth) {
        super(m, framebuffer, OitInsertMode.ABUFFER);
        this.depth = depth;
    }

    @Override
    int maxNodes(long pixels) {
        return (int) Math.min(pixels * depth, Integer.MAX_VALUE);
    }

    @Override
    void ensurePayload(long _, int _, int maxNodes) {
        long nodesBytes = maxNodes * GlInsertOitChain.ABUF_NODE_BYTES;
        if (nodes == null) {
            nodes = new VkBuffer(VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, nodesBytes, true);
            counter = new VkBuffer(VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK12.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                    Integer.BYTES, true);
        } else {
            nodes.ensureCapacityExact(nodesBytes);
        }
    }

    @Override
    void releasePayload() {
        if (nodes != null) {
            nodes.delete();
            nodes = null;
        }
        if (counter != null) {
            counter.delete();
            counter = null;
        }
    }

    @Override
    VkMlabBuffers buffers() {
        return new VkMlabBuffers(countOrHead, nodes, ubo, counter);
    }

    @Override
    int headClearValue() {
        return 0xFFFFFFFF; // NULL list heads
    }

    @Override
    void recordClearExtra(VkCommandBuffer cmd) {
        VK12.vkCmdFillBuffer(cmd, counter.vkBuffer(), 0L, Integer.BYTES, 0);
    }
}
