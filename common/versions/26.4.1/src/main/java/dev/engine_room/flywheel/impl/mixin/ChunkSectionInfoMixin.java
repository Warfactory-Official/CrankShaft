package dev.engine_room.flywheel.impl.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.engine_room.flywheel.impl.SectionDrawCache;
import net.minecraft.client.renderer.DynamicGpuData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(DynamicGpuData.ChunkSectionInfo.class)
abstract class ChunkSectionInfoMixin {
    @ModifyExpressionValue(method = "write", at = @At(value = "FIELD",
            target = "Lnet/minecraft/client/renderer/DynamicGpuData$ChunkSectionInfo;visibility:F"))
    private float flywheel$uploadVisibility(float visibility) {
        return SectionDrawCache.uploadVisibility((DynamicGpuData.ChunkSectionInfo) (Object) this, visibility);
    }
}
