package dev.engine_room.flywheel.iris.experimental.mixin;

import dev.engine_room.flywheel.iris.compile.NativeDepth;
import net.irisshaders.iris.vulkan.VulkanSamplerHeap;
import org.lwjgl.vulkan.VK10;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * A native-depth pack's hardware shadow comparisons follow its reversed shadow depth; each pack owns its heap.
 */
@Mixin(VulkanSamplerHeap.class)
abstract class ExperimentalNativeVkShadowSamplersMixin {
    // The compare op is inert without compare enabled.
    @ModifyArg(method = "createSampler", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/VkSamplerCreateInfo;compareOp(I)Lorg/lwjgl/vulkan/VkSamplerCreateInfo;"))
    private int flywheel$reversedCompare(int compare) {
        return NativeDepth.active() ? VK10.VK_COMPARE_OP_GREATER_OR_EQUAL : compare;
    }
}
