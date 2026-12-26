package dev.engine_room.flywheel.iris.engine;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.engine_room.flywheel.backend.engine.indirect.ScatterList;
import dev.engine_room.flywheel.backend.engine.indirect.TransferList;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.iris.compile.GuestPipelines;
import dev.engine_room.flywheel.lib.util.ResourceUtil;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.gl.IrisRenderSystem;
import net.minecraft.resources.Identifier;
import org.joml.Vector3i;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryUtil;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Packs disjoint instance updates into one transfer, then scatters them into the arena on the GPU. */
final class GuestInstanceUploads implements AutoCloseable {
    private static final Identifier SCATTER = ResourceUtil.rl("internal/indirect/scatter.glsl");
    private static final Set<String> STORAGE = Set.of("Copies", "Src", "Dst");
    private static final int MAX_GROUPS = 65535;
    private static final int LARGE_COPY = 16 << 10;
    private final TransferList transfers = new TransferList();
    private final ScatterList copies = new ScatterList();
    private final Map<String, List<GpuBufferSlice>> buffers = new HashMap<>();
    private final Vector3i groups = new Vector3i(0, 1, 1);
    private GpuBuffer upload;
    private long bytes;

    static void warm() {
        GuestPipelines.compute(SCATTER, STORAGE);
    }

    void add(GpuBuffer destination, long offset, long source, long size) {
        if (size > LARGE_COPY) {
            write(destination, offset, source, size);
            return;
        }
        if (copies.copyCount() + Math.ceilDiv(size, copies.maxBytesPerScatter) > MAX_GROUPS) flush(destination);

        // The render thread owns the slabs through preparation. Each source remains live until flush.
        transfers.push(0, source, offset, size);
        for (long start = 0; start < size; start += copies.maxBytesPerScatter) {
            long length = Math.min(copies.maxBytesPerScatter, size - start);
            copies.push(length, bytes + start, offset + start);
        }
        bytes += size;
    }

    void flush(GpuBuffer destination) {
        if (transfers.isEmpty()) return;
        if (transfers.length() == 1) {
            write(destination, transfers.dstOffset(0), transfers.srcOffset(0), transfers.size(0));
        } else {
            scatter(destination);
        }
        transfers.reset();
        copies.reset();
        bytes = 0;
    }

    private static void write(GpuBuffer destination, long offset, long source, long size) {
        RenderSystem.getDevice().createCommandEncoder().writeToBuffer(destination.slice(offset, size),
                MemoryUtil.memByteBuffer(source, Math.toIntExact(size)));
    }

    private void scatter(GpuBuffer destination) {
        // Keep the two storage bindings aligned. The scatter shader fetches all 64 lanes before masking
        // a partial workgroup, so its source slice includes one extra group's worth of readable bytes.
        long dataOffset = (copies.usedBytes() + 255L) & ~255L;
        long size = dataOffset + bytes;
        long capacity = size + copies.maxBytesPerScatter;
        if (upload == null || upload.size() < capacity) {
            if (upload != null) Iris.getRenderBackend().retire(upload::close);
            upload = Iris.getRenderBackend().createStorageBuffer("flywheel guest instance upload",
                    Long.highestOneBit(capacity - 1) << 1, null);
        }

        var encoder = RenderSystem.getDevice().createCommandEncoder();
        GpuBufferSlice staging;
        try (var view = encoder.transientMemory().allocateStaging(size, 4, GpuBuffer.USAGE_COPY_SRC)) {
            staging = view.slice();
            long base = MemoryUtil.memAddress(view.data());
            MemoryUtil.memCopy(copies.ptr(), base, copies.usedBytes());
            long cursor = base + dataOffset;
            for (int i = 0; i < transfers.length(); i++) {
                long length = transfers.size(i);
                MemoryUtil.memCopy(transfers.srcOffset(i), cursor, length);
                cursor += length;
            }
        }
        encoder.copyToBuffer(staging, upload.slice(0, size));
        buffers.put("Copies", List.of(upload.slice(0, copies.usedBytes())));
        buffers.put("Src", List.of(upload.slice(dataOffset, capacity - dataOffset)));
        buffers.put("Dst", List.of(destination.slice()));
        groups.x = copies.copyCount();
        GuestPipelines.compute(SCATTER, STORAGE).dispatch(buffers, groups);
        if (!VkContext.isVulkanHost()) {
            // Culling reads the updated slots. History gathers and arena growth can copy them later.
            IrisRenderSystem.memoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT | GL43C.GL_BUFFER_UPDATE_BARRIER_BIT);
        }
    }

    @Override
    public void close() {
        transfers.delete();
        copies.delete();
        if (upload != null) Iris.getRenderBackend().retire(upload::close);
    }
}
