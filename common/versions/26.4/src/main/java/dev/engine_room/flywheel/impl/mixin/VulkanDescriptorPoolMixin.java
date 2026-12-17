package dev.engine_room.flywheel.impl.mixin;

import com.mojang.renderpearl.backend.vulkan.DescriptorPool;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

// TODO(26.4): Mojang's DescriptorPool reserves no input attachments; remove once fixed upstream.
// Its depth-bin OIT pipelines bind them, which drivers enforcing pool sizes refuse to allocate.
@Mixin(DescriptorPool.class)
abstract class VulkanDescriptorPoolMixin {
    @ModifyArg(method = "<init>", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/VkDescriptorPoolCreateInfo;pPoolSizes(Lorg/lwjgl/vulkan/VkDescriptorPoolSize$Buffer;)"
                    + "Lorg/lwjgl/vulkan/VkDescriptorPoolCreateInfo;"))
    private VkDescriptorPoolSize.Buffer flywheel$reserveInputAttachments(VkDescriptorPoolSize.Buffer sizes) {
        int count = sizes.remaining();
        // The constructor's own frame, popped after pool creation.
        var reserved = VkDescriptorPoolSize.calloc(count + 1, MemoryStack.stackGet());
        for (int i = 0; i < count; i++) reserved.get(i).set(sizes.get(i));
        // As many as its combined image samplers.
        reserved.get(count).type(VK10.VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT).descriptorCount(4096);
        return reserved;
    }
}
