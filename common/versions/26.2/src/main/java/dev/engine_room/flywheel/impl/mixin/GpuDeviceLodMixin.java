package dev.engine_room.flywheel.impl.mixin;

import com.mojang.blaze3d.systems.GpuDevice;
import dev.engine_room.flywheel.impl.compat.LodCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GpuDevice.class)
abstract class GpuDeviceLodMixin {
    // Device-lived buffers and textures must be released before the device closes its backend.
    @Inject(method = "close", at = @At("HEAD"))
    private void flywheel$closeLodResources(CallbackInfo _) {
        LodCompat.destroyGpuResources();
    }
}
