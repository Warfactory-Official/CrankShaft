package dev.engine_room.flywheel.backend.mixin;

import com.mojang.renderpearl.backend.opengl.GlStateManager;
import dev.engine_room.flywheel.backend.gl.GlStateTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// 26.2: Mojang RHI binds through GlStateManager behind flywheel's back; reconcile the tracker
// cache so bind-skip guards don't elide needed re-binds.
@Mixin(GlStateManager.class)
abstract class GlStateManagerMixin {
    #if MC < 26.4
    @Inject(method = "_glBindBuffer(II)V", at = @At("RETURN"), require = 1)
    private static void flywheel$onBindBuffer(int target, int buffer, CallbackInfo _) {
        GlStateTracker._setBuffer(target, buffer);
    }

    @Inject(method = "_glBindVertexArray(I)V", at = @At("RETURN"), require = 1)
    private static void flywheel$onBindVertexArray(int array, CallbackInfo _) {
        GlStateTracker._setVertexArray(array);
    }

    @Inject(method = "_glUseProgram(I)V", at = @At("RETURN"), require = 1)
    private static void flywheel$onUseProgram(int program, CallbackInfo _) {
        GlStateTracker._setProgram(program);
        GlStateTracker.invalidateEncoderProgramCache();
    }
    #endif

    @Inject(method = "_glDeleteBuffers(I)V", at = @At("RETURN"), require = 1)
    private static void flywheel$onDeleteBuffers(int buffer, CallbackInfo _) {
        GlStateTracker._onBufferDeleted(buffer);
    }
}
