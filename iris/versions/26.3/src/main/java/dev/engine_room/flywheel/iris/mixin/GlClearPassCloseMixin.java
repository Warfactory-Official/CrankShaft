package dev.engine_room.flywheel.iris.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.opengl.GlCommandEncoder;
#if MC >= 26.4
import com.mojang.renderpearl.backend.opengl.GlStateManager;
#endif
import dev.engine_room.flywheel.iris.GlClearSequence;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(GlCommandEncoder.class)
abstract class GlClearPassCloseMixin {
    @WrapOperation(method = "submitRenderPass", at = @At(value = "INVOKE", target =
            "Lcom/mojang/renderpearl/backend/opengl/GlStateManager;_glBindFramebuffer(II)V"))
    #if MC >= 26.4
    private void flywheel$deferClearUnbind(GlStateManager state, int target, int framebuffer,
                                           Operation<Void> original) {
        if (GlClearSequence.active) GlClearSequence.pendingUnbind = true;
        else original.call(state, target, framebuffer);
    }
    #else
    private void flywheel$deferClearUnbind(int target, int framebuffer, Operation<Void> original) {
        if (GlClearSequence.active) GlClearSequence.pendingUnbind = true;
        else original.call(target, framebuffer);
    }
    #endif
}
