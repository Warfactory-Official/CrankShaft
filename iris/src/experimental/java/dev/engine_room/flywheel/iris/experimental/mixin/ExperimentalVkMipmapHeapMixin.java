package dev.engine_room.flywheel.iris.experimental.mixin;

import net.irisshaders.iris.vulkan.VulkanColorMipmaps;
import net.irisshaders.iris.vulkan.VulkanDepthMipmaps;
import net.irisshaders.iris.vulkan.VulkanRenderBackend;
import net.irisshaders.iris.vulkan.VulkanSamplerHeap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Compat with Iris 1.12.1: the backend-wide mipmap generators build their layouts and pipelines against the first
 * heap that uses them and keep them past its pack. They rebuild lazily after closing, so a heap change resets them.
 */
@Mixin(VulkanRenderBackend.class)
abstract class ExperimentalVkMipmapHeapMixin {
    @Shadow
    @Final
    private VulkanColorMipmaps mipmaps;
    @Shadow
    @Final
    private VulkanDepthMipmaps depthMipmaps;
    @Shadow
    public VulkanSamplerHeap activeHeap;
    @Unique
    private VulkanSamplerHeap flywheel$mipmapHeap;

    @Inject(method = {"generateMipmaps", "generateDepthMips"}, at = @At("HEAD"))
    private void flywheel$followHeap(CallbackInfo _) {
        if (activeHeap == flywheel$mipmapHeap) return;
        mipmaps.close();
        depthMipmaps.close();
        flywheel$mipmapHeap = activeHeap;
    }
}
