package dev.engine_room.flywheel.impl.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import org.lwjgl.opengl.GL30C;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(GlStateManager.class)
abstract class GlFramebufferBindingMixin {
    @Shadow public int writeFbo;

    // The first call changes the read binding. When both bindings change, GL_FRAMEBUFFER sets both
    // at once. Vanilla still updates readFbo and its writeFbo comparison skips the second call.
    @ModifyArg(method = "_glBindFramebuffer", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL33C;glBindFramebuffer(II)V", ordinal = 0), index = 0)
    private int flywheel$bindFramebufferPair(int readTarget, @Local(argsOnly = true, ordinal = 0) int target,
                                            @Local(argsOnly = true, ordinal = 1) int framebuffer) {
        if (target == GL30C.GL_FRAMEBUFFER && writeFbo != framebuffer) {
            writeFbo = framebuffer;
            return GL30C.GL_FRAMEBUFFER;
        }
        return readTarget;
    }
}
