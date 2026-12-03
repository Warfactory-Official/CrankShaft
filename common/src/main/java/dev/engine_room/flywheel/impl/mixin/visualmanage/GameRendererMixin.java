package dev.engine_room.flywheel.impl.mixin.visualmanage;

import dev.engine_room.flywheel.backend.gl.GlGpuTimerLog;
import dev.engine_room.flywheel.backend.gl.buffer.GlDeviceAddressRetirement;
import dev.engine_room.flywheel.backend.vk.VkContext;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
abstract class GameRendererMixin {
    // Every frame, menus included: buffers retired when a world closes are reclaimed without one.
    #if MC >= 26.3
    @Inject(method = "render()V", at = @At("HEAD"), require = 1)
    #else
    @Inject(method = "render(Lnet/minecraft/client/DeltaTracker;Z)V", at = @At("HEAD"), require = 1)
    #endif
    private void flywheel$reclaimRetiredBuffers(CallbackInfo _) {
        GlDeviceAddressRetirement.reclaim();
    }

    #if MC >= 26.3
    @Inject(method = "renderLevel()V", at = @At("HEAD"), require = 1)
    #else
    @Inject(method = "renderLevel(Lnet/minecraft/client/DeltaTracker;)V", at = @At("HEAD"), require = 1)
    #endif
    private void flywheel$beginLevelRender(CallbackInfo _) {
        if (GlGpuTimerLog.ENABLED && !VkContext.isVulkanHost()) GlGpuTimerLog.beginLevel();
    }

    #if MC >= 26.3
    @Inject(method = "renderLevel()V", at = @At("RETURN"), require = 1)
    #else
    @Inject(method = "renderLevel(Lnet/minecraft/client/DeltaTracker;)V", at = @At("RETURN"), require = 1)
    #endif
    private void flywheel$endLevelRender(CallbackInfo _) {
        if (GlGpuTimerLog.ENABLED && !VkContext.isVulkanHost()) GlGpuTimerLog.endLevel();
    }
}
