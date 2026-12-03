package dev.engine_room.flywheel.iris.experimental.mixin;

import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.descriptor.VkBindlessTable;
import dev.engine_room.flywheel.iris.compile.ExperimentalBindless;
import dev.engine_room.flywheel.iris.experimental.TextureTableLayout;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.irisshaders.iris.samplers.VulkanHeapLayout;
import net.irisshaders.iris.vulkan.VulkanChecks;
import net.irisshaders.iris.vulkan.VulkanSamplerHeap;
import net.irisshaders.iris.vulkan.VulkanShaderBindings;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Properties;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.LongBuffer;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Mixin(VulkanSamplerHeap.class)
abstract class ExperimentalVkTextureTableLayoutMixin implements TextureTableLayout {
    @Shadow
    @Final
    private VkDevice device;
    @Shadow
    @Final
    private VulkanHeapLayout layout;
    @Shadow
    private long setLayout;
    @Unique
    private boolean flywheel$textureTableSupported;
    @Unique
    private ExperimentalBindless.Limits flywheel$textureTableLimits;
    @Unique
    private Long2LongMap flywheel$tableDrawLayouts;
    // Read by pipeline-layout creation on Iris's compilation workers.
    @Unique
    private Set<Long> flywheel$tableLayouts;

    @Shadow
    public abstract List<VulkanShaderBindings.LayoutBinding> drawLayoutKey(long layout);

    // Iris's constructor does not run this mixin's field initializers.
    @Inject(method = "<init>", at = @At("RETURN"))
    private void flywheel$checkTextureTable(CallbackInfo _) {
        flywheel$tableDrawLayouts = new Long2LongOpenHashMap();
        flywheel$tableLayouts = ConcurrentHashMap.newKeySet();
        if (!VkCaps.BINDLESS_TEXTURES_NEGOTIATED || VkCaps.MAX_BOUND_DESCRIPTOR_SETS <= ExperimentalBindless.SET)
            return;
        try (var stack = MemoryStack.stackPush()) {
            var indexing = VkPhysicalDeviceVulkan12Properties.calloc(stack).sType$Default();
            VK11.vkGetPhysicalDeviceProperties2(device.getPhysicalDevice(),
                    VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(indexing));
            // Iris heap update-after-bind => these limits count every set, table included.
            flywheel$textureTableLimits = new ExperimentalBindless.Limits(
                    Integer.toUnsignedLong(indexing.maxPerStageDescriptorUpdateAfterBindSamplers()),
                    Integer.toUnsignedLong(indexing.maxDescriptorSetUpdateAfterBindSamplers()),
                    Integer.toUnsignedLong(indexing.maxPerStageDescriptorUpdateAfterBindSampledImages()),
                    Integer.toUnsignedLong(indexing.maxDescriptorSetUpdateAfterBindSampledImages()),
                    Integer.toUnsignedLong(indexing.maxPerStageUpdateAfterBindResources()));
            flywheel$textureTableSupported = ExperimentalBindless.fits(flywheel$textureTableLimits, layout);
        }
    }

    @Override
    public boolean flywheel$supportsTextureTable() {
        return flywheel$textureTableSupported;
    }

    @Override
    public ExperimentalBindless.Limits flywheel$textureTableLimits() {
        return flywheel$textureTableLimits;
    }

    @Override
    public long flywheel$tableDrawLayout(long drawLayout) {
        return flywheel$tableDrawLayouts.computeIfAbsent(drawLayout, (long iris) -> {
            var bindings = drawLayoutKey(iris);
            try (var stack = MemoryStack.stackPush()) {
                var layoutBindings = VkDescriptorSetLayoutBinding.calloc(bindings.size(), stack);
                for (int i = 0; i < bindings.size(); i++) {
                    var binding = bindings.get(i);
                    layoutBindings.get(i).binding(binding.binding()).descriptorType(binding.type())
                                  .descriptorCount(binding.count()).stageFlags(binding.stages());
                }
                var handle = stack.mallocLong(1);
                VulkanChecks.check(VK10.vkCreateDescriptorSetLayout(device, VkDescriptorSetLayoutCreateInfo.calloc(stack)
                        .sType$Default().pBindings(layoutBindings)
                        .flags(bindings.isEmpty() ? 0 : KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR),
                        null, handle), "create guest table draw layout");
                flywheel$tableLayouts.add(handle.get(0));
                return handle.get(0);
            }
        });
    }

    @Inject(method = "pipelineSetLayouts", at = @At("RETURN"), cancellable = true)
    private void flywheel$textureTable(MemoryStack stack, long draw, CallbackInfoReturnable<LongBuffer> cir) {
        if (!flywheel$tableLayouts.contains(draw)) return;
        long table = VkBindlessTable.existingSetLayout();
        if (table == 0L) throw new IllegalStateException("Guest texture table layout released before its pipeline");
        cir.setReturnValue(stack.longs(setLayout, draw, table));
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void flywheel$closeTableDrawLayouts(CallbackInfo _) {
        flywheel$tableDrawLayouts.values().forEach(layout -> VK10.vkDestroyDescriptorSetLayout(device, layout, null));
        flywheel$tableDrawLayouts.clear();
        flywheel$tableLayouts.clear();
    }
}
