package dev.engine_room.flywheel.impl.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.engine_room.flywheel.impl.SectionDrawCache;
import net.minecraft.client.renderer.DynamicGpuDataStorage;
import net.minecraft.client.renderer.DynamicGpuDataStorageMapped;
import net.minecraft.client.renderer.MappableRingBuffer;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;

@Mixin(DynamicGpuDataStorageMapped.class)
abstract class SectionCommandStorageMixin {
    @Shadow @Final private int blockSize;
    @Shadow private int nextBlock;
    @Shadow private int capacity;
    @Shadow private MappableRingBuffer ringBuffer;
    @Shadow private DynamicGpuDataStorage.@Nullable DynamicGpuData lastData;

    @WrapMethod(method = "writeDataBatchedMultiple")
    private GpuBufferSlice[] flywheel$writeSectionCommands(
            List<? extends List<? extends DynamicGpuDataStorage.DynamicGpuData>> data,
            Operation<GpuBufferSlice[]> original) {
        if (!(data instanceof SectionDrawCache.Rows<?> rows) || data.isEmpty() || !rows.owner.reuseCommands()) {
            return original.call(data);
        }
        int count = rows.owner.infos().size();
        if (nextBlock + count > capacity) {
            return original.call(data);
        }

        var buffer = ringBuffer.currentBuffer();
        int offset = nextBlock * blockSize;
        var result = new GpuBufferSlice[data.size()];
        try (var view = buffer.slice(offset, count * blockSize).map(false, true)) {
            rows.owner.writeCommands(view.data(), blockSize);
            for (int i = 0; i < data.size(); i++) {
                int bytes = data.get(i).size() * blockSize;
                result[i] = buffer.slice(offset, bytes);
                offset += bytes;
            }
        }
        nextBlock += count;
        lastData = data.getLast().getLast();
        return result;
    }
}
