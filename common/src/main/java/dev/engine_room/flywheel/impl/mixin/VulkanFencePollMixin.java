package dev.engine_room.flywheel.impl.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanUtils;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(VulkanCommandEncoder.class)
abstract class VulkanFencePollMixin {
    @Shadow @Final private VulkanDevice device;
    @Shadow @Final private long submitSemaphore;

    // Query after the encoder's completed and unsubmitted checks. A pending poll needs no driver wait.
    // Leave successful waits and advancement of the completed index to the encoder.
    @Inject(method = "awaitSubmitCompletion(JJ)Z", cancellable = true, require = 1,
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/system/MemoryStack;stackPush()Lorg/lwjgl/system/MemoryStack;"))
    private void flywheel$pollSubmission(long submitIndex, long timeoutNS, CallbackInfoReturnable<Boolean> cir) {
        if (timeoutNS != 0L) return;
        try (var stack = MemoryStack.stackPush()) {
            var value = stack.mallocLong(1);
            int result = VK12.vkGetSemaphoreCounterValue(device.vkDevice(), submitSemaphore, value);
            VulkanUtils.crashIfFailure(device, result, "Failed to query submit semaphore");
            if (value.get(0) < submitIndex) cir.setReturnValue(false);
        }
    }
}
