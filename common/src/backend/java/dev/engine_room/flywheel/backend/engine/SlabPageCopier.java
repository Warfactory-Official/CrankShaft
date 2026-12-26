package dev.engine_room.flywheel.backend.engine;

/**
 * Snapshots a live range at a page's host address before the next visual update can overwrite it.
 * GL scatters batched snapshots. Vulkan scatters or coalesces copies from fenced frame storage.
 */
@FunctionalInterface
public interface SlabPageCopier {
    void copyPage(long sourceAddress, long dstByteOffset, long byteSize);
}
