package dev.engine_room.flywheel.impl.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.engine_room.flywheel.impl.SectionDrawCache;
import net.minecraft.client.renderer.DynamicGpuDataStorageNonMapped;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.nio.ByteBuffer;
import java.util.List;

@Mixin(DynamicGpuDataStorageNonMapped.class)
abstract class SectionInfoStorageMixin {
    @Shadow @Final private int blockSize;
    @Shadow private int nextBlock;
    @Shadow private int capacity;
    @Shadow private ByteBuffer cpuBuffer;
    @Shadow private GpuBuffer gpuBuffer;

    @WrapMethod(method = "writeDataBatched")
    private GpuBufferSlice flywheel$writeSectionInfos(List<?> data, Operation<GpuBufferSlice> original) {
        if (!(data instanceof SectionDrawCache.Rows<?> rows) || data.isEmpty()) {
            return original.call(data);
        }
        int count = data.size();
        if (nextBlock + count > capacity) {
            // Resizing retires the previous buffer. Let vanilla handle that upload with the same sampled fades.
            if (rows.owner.hasFades()) return rows.owner.withFades(() -> original.call(data));
            return original.call(data);
        }

        int offset = nextBlock * blockSize;
        int bytes = count * blockSize;
        rows.owner.writeInfos(cpuBuffer, offset, blockSize);
        var result = gpuBuffer.slice(offset, bytes);
        // Both backends consume the source during writeToBuffer. Expose the range without a new view.
        cpuBuffer.flip().position(offset);
        RenderSystem.getDevice().createCommandEncoder().writeToBuffer(result, cpuBuffer);
        cpuBuffer.clear();
        nextBlock += count;
        return result;
    }
}
