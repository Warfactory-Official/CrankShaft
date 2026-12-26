package dev.engine_room.flywheel.impl.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.VkPhysicalDeviceDynamicRenderingFeatures;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;

// 26.4: Minecraft's device no longer requires dynamic rendering or push descriptors; the engine's own passes do.
// Separate sets keep dynamic rendering, which local read depends on, independent of push descriptor support.
@Mixin(VulkanFeatureSets.class)
abstract class VulkanFeatureSetsMixin {
    @Unique
    private static final FeatureSet flywheel$dynamicRendering = new FeatureSet("Flywheel dynamic rendering",
            Set.of(KHRDynamicRendering.VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME),
            Set.of(new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceDynamicRenderingFeatures.class),
                    "dynamicRendering")));
    @Unique
    private static final FeatureSet flywheel$pushDescriptor = new FeatureSet("Flywheel push descriptors",
            Set.of(KHRPushDescriptor.VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME), Set.of());

    @Inject(method = "optionalFeatureSets()Ljava/util/Set;", at = @At("RETURN"))
    private static void flywheel$requestEnginePasses(CallbackInfoReturnable<Set<FeatureSet>> cir) {
        cir.getReturnValue().add(flywheel$dynamicRendering);
        cir.getReturnValue().add(flywheel$pushDescriptor);
    }
}
