package dev.engine_room.flywheel.impl.mixin;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import org.jspecify.annotations.Nullable;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFramebufferCreateInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.nio.LongBuffer;

/**
 * Terrain, instances and main-pass continuations repeatedly load the same color and depth attachments. RenderPearl
 * queues both framebuffers and image views for destruction after their submission, so the handles stay valid for
 * every command buffer that the encoder records under that submit index.
 */
@Mixin(VulkanCommandEncoder.class)
abstract class VulkanFramebufferMixin {
    @Shadow public long currentSubmitIndex;

    @Unique private long flywheel$framebufferSubmit = -1L;
    @Unique private long flywheel$framebuffer;
    @Unique private long flywheel$renderPass;
    @Unique private long flywheel$firstView;
    @Unique private long flywheel$secondView;
    @Unique private int flywheel$width;
    @Unique private int flywheel$height;
    @Unique private boolean flywheel$reusingFramebuffer;

    @Redirect(method = "createRenderPass", require = 1,
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VK12;vkCreateFramebuffer(Lorg/lwjgl/vulkan/VkDevice;Lorg/lwjgl/vulkan/VkFramebufferCreateInfo;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"))
    private int flywheel$createFramebuffer(VkDevice device, VkFramebufferCreateInfo info,
                                           @Nullable VkAllocationCallbacks allocator, LongBuffer result,
                                           @Local(ordinal = 0) LongBuffer attachments) {
        // 26.4.1: the encoder creates single-layer framebuffers with default flags and no extension chain.
        flywheel$reusingFramebuffer = info.attachmentCount() == 2 && flywheel$framebufferSubmit == currentSubmitIndex
                && flywheel$renderPass == info.renderPass() && flywheel$width == info.width()
                && flywheel$height == info.height() && flywheel$firstView == attachments.get(0)
                && flywheel$secondView == attachments.get(1);
        if (flywheel$reusingFramebuffer) {
            result.put(0, flywheel$framebuffer);
            return VK12.VK_SUCCESS;
        }

        int status = VK12.vkCreateFramebuffer(device, info, allocator, result);
        if (info.attachmentCount() == 2 && status == VK12.VK_SUCCESS) {
            flywheel$framebufferSubmit = currentSubmitIndex;
            flywheel$framebuffer = result.get(0);
            flywheel$renderPass = info.renderPass();
            flywheel$firstView = attachments.get(0);
            flywheel$secondView = attachments.get(1);
            flywheel$width = info.width();
            flywheel$height = info.height();
        }
        return status;
    }

    @WrapWithCondition(method = "createRenderPass", require = 1,
            at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;queueForDestroy(Lcom/mojang/renderpearl/backend/vulkan/Destroyable;)V"))
    private boolean flywheel$queueNewFramebuffer(VulkanCommandEncoder _, Destroyable _) {
        return !flywheel$reusingFramebuffer;
    }
}
