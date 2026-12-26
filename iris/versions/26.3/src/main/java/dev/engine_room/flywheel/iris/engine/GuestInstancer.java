package dev.engine_room.flywheel.iris.engine;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.engine_room.flywheel.api.instance.Instance;
import dev.engine_room.flywheel.backend.engine.InstancerKey;
import dev.engine_room.flywheel.backend.engine.indirect.InstanceTypeIds;
import dev.engine_room.flywheel.backend.engine.instancing.InstancedInstancer;

import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.BitSet;

/**
 * Shared slab/handle lifecycle with Iris-native uploads.
 */
public class GuestInstancer<I extends Instance> extends InstancedInstancer<I> {
    final Vector4fc bounds;
    final int typeId;
    /**
     * Whether a draw blends in submission order: the cull then keeps visible instances in instance order.
     */
    boolean ordered;
    final InstanceArena arena;
    private final ByteBuffer rangeData = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder());
    GpuBufferSlice range;
    private long allocatedBytes;
    long offset;
    private boolean uploaded;
    private boolean motionHistoryReady;
    private long previousOffset;
    private int compactedFrom = Integer.MAX_VALUE;

    GuestInstancer(InstancerKey<I> key, Recreate<I> recreate, InstanceArena arena) {
        super(key, recreate);
        this.arena = arena;
        bounds = key.model().boundingSphere();
        typeId = InstanceTypeIds.id(type);
    }

    int strideWords() {
        return Math.toIntExact(instanceStride / Integer.BYTES);
    }

    int baseWord() {
        return Math.toIntExact(offset / Integer.BYTES);
    }

    void range(int visibleBase) {
        rangeData.clear().putInt(baseWord()).putInt(visibleBase).putInt(0).putInt(0).flip();
        range = RenderSystem.getDevice().createCommandEncoder().transientMemory().uploadGpu(rangeData,
                RenderSystem.getDevice().getDeviceInfo().limits().minUniformOffsetAlignment(), GpuBuffer.USAGE_UNIFORM);
    }

    @Override
    public GpuBuffer instanceTexels() {
        return arena.buffer();
    }

    void keepMotionHistory(boolean keep) {
        if (keep || keepHistory) resetTexelsReady(keep);
        if (!keep) motionHistoryReady = false;
    }

    @Override
    protected void onTrackedCompaction(int firstShifted) {
        compactedFrom = Math.min(compactedFrom, firstShifted);
    }

    @Override
    protected void prepareHistory(int count) {
        arena.prepareHistory();
    }

    @Override
    protected void copyHistory(int from, int to, int length) {
        arena.copyHistory(previousOffset + from * instanceStride, offset + to * instanceStride,
                length * instanceStride);
    }

    @Override
    protected void uploadMoved(BitSet bits, int count) {
        arena.markMoved(offset, instanceStride, bits);
    }

    @Override
    public void updateBuffer() {
        updateBuffer(null);
    }

    void updateBuffer(@Nullable GuestInstanceUploads uploads) {
        if (prepareUpload() == null) return;
        long bytes = Math.multiplyExact(instanceCount(), instanceStride);
        if (bytes == 0) return;
        long oldBytes = allocatedBytes;
        previousOffset = offset;
        boolean grew = allocatedBytes < bytes;
        // The gather copies from the old range: it stays allocated until the copies are recorded.
        boolean gather = keepHistory && motionHistoryReady;
        boolean seed = keepHistory && !motionHistoryReady;
        if (grew) {
            if (oldBytes != 0 && !gather) arena.free(offset, oldBytes);
            allocatedBytes = Math.max(bytes, Math.max(256, allocatedBytes * 2));
            offset = arena.allocate(allocatedBytes);
        }
        if (gather) {
            gatherMovedHistory(instanceCount());
            if (grew && oldBytes != 0) arena.free(previousOffset, oldBytes);
        }
        if (keepHistory) arena.markFresh(offset, instanceStride, seed ? 0 : keptInstances(instanceCount()), instanceCount());
        if (compactedFrom < instanceCount()) changed.set(compactedFrom, instanceCount());
        compactedFrom = Integer.MAX_VALUE;
        if (!uploaded || grew) {
            // A fresh allocation can seed motion history immediately below.
            RenderSystem.getDevice().createCommandEncoder().writeToBuffer(arena.buffer().slice(offset, bytes),
                    MemoryUtil.memByteBuffer(slabBlocks[0], Math.toIntExact(bytes)));
            changed.clear();
            uploaded = true;
        } else if (!changed.isEmpty()) {
            for (int start = changed.nextSetBit(0); start >= 0; ) {
                int end = Math.min(instanceCount(), changed.nextClearBit(start));
                long begin = start * instanceStride;
                long size = (end - start) * instanceStride;
                if (uploads != null && !seed) {
                    uploads.add(arena.buffer(), offset + begin, slabBlocks[0] + begin, size);
                } else {
                    RenderSystem.getDevice().createCommandEncoder().writeToBuffer(arena.buffer().slice(offset + begin, size),
                            MemoryUtil.memByteBuffer(slabBlocks[0] + begin, Math.toIntExact(size)));
                }
                start = changed.nextSetBit(end);
            }
            changed.clear();
        }
        if (seed) arena.seedHistory(offset, bytes);
        motionHistoryReady = keepHistory;
        finishInstanceUpload(instanceCount());
    }

    @Override
    public void clear() {
        super.clear();
        finishInstanceUpload(0);
        compactedFrom = Integer.MAX_VALUE;
        uploaded = false;
        motionHistoryReady = false;
    }

    @Override
    public void prepareInstanceTexels() {
        updateBuffer();
    }

    @Override
    public void delete() {
        if (allocatedBytes != 0) {
            arena.free(offset, allocatedBytes);
            allocatedBytes = 0;
        }
        super.delete();
    }
}
