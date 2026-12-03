package dev.engine_room.flywheel.impl.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.opengl.GlBuffer;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import dev.engine_room.flywheel.backend.gl.buffer.GlDeviceAddressRetirement;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(GlBuffer.Direct.class)
abstract class GlBufferMixin {
    // Sodium's arenas, which the GL mesh terrain paths read by device address.
    #if MC >= 26.3
    @WrapOperation(method = "close", at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/backend/opengl/GlStateManager;_glDeleteBuffers(I)V"), require = 1)
    #else
    @WrapOperation(method = "close", at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/opengl/GlStateManager;_glDeleteBuffers(I)V"), require = 1)
    #endif
    private void flywheel$retireDeviceAddressed(int handle, Operation<Void> original) {
        if (GlDeviceAddressRetirement.releaseForeign(handle)) {
            GlDeviceAddressRetirement.retire(() -> GlStateManager._glDeleteBuffers(handle));
        } else {
            original.call(handle);
        }
    }
}
