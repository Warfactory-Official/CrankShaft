package dev.engine_room.flywheel.iris.mixin;

import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.descriptor.VkBindlessTable;
import dev.engine_room.flywheel.iris.compile.GuestBindless;
import dev.engine_room.flywheel.iris.TextureTableLayout;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Mixin(VulkanSamplerHeap.class)
abstract class VkTextureTableLayoutMixin implements TextureTableLayout {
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
    private GuestBindless.Limits flywheel$textureTableLimits;
    @Unique
    private Map<List<VulkanShaderBindings.LayoutBinding>, Long> flywheel$guestDrawLayouts;
    @Unique
    private Map<List<VulkanShaderBindings.LayoutBinding>, Long> flywheel$storageLayouts;
    // At the table's set of storage programs without the table.
    @Unique
    private long flywheel$emptyLayout;
    // Read by pipeline-layout creation on Iris's compilation workers.
    @Unique
    private Map<Long, GuestDrawLayout> flywheel$guestLayouts;

    @Shadow
    public abstract List<VulkanShaderBindings.LayoutBinding> drawLayoutKey(long layout);

    // Iris's constructor does not run this mixin's field initializers.
    @Inject(method = "<init>", at = @At("RETURN"))
    private void flywheel$checkTextureTable(CallbackInfo _) {
        flywheel$guestDrawLayouts = new HashMap<>();
        flywheel$storageLayouts = new HashMap<>();
        flywheel$guestLayouts = new ConcurrentHashMap<>();
        if (!VkCaps.BINDLESS_TEXTURES_NEGOTIATED) return;
        try (var stack = MemoryStack.stackPush()) {
            var indexing = VkPhysicalDeviceVulkan12Properties.calloc(stack).sType$Default();
            VK11.vkGetPhysicalDeviceProperties2(device.getPhysicalDevice(),
                    VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(indexing));
            // Iris heap update-after-bind => these limits count every set, table included.
            flywheel$textureTableLimits = new GuestBindless.Limits(
                    Integer.toUnsignedLong(indexing.maxPerStageDescriptorUpdateAfterBindSamplers()),
                    Integer.toUnsignedLong(indexing.maxDescriptorSetUpdateAfterBindSamplers()),
                    Integer.toUnsignedLong(indexing.maxPerStageDescriptorUpdateAfterBindSampledImages()),
                    Integer.toUnsignedLong(indexing.maxDescriptorSetUpdateAfterBindSampledImages()),
                    Integer.toUnsignedLong(indexing.maxPerStageUpdateAfterBindResources()));
            flywheel$textureTableSupported = GuestBindless.fits(flywheel$textureTableLimits, layout);
        }
    }

    @Override
    public boolean flywheel$supportsTextureTable() {
        return flywheel$textureTableSupported;
    }

    @Override
    public GuestBindless.Limits flywheel$textureTableLimits() {
        return flywheel$textureTableLimits;
    }

    @Override
    public long flywheel$guestDrawLayout(long drawLayout, boolean table,
                                         List<VulkanShaderBindings.LayoutBinding> storage) {
        long storageLayout = storage.isEmpty() ? 0L : flywheel$storageLayouts.computeIfAbsent(storage,
                bindings -> flywheel$createLayout(bindings,
                        KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR, "guest storage"));
        if (storageLayout != 0L && !table && flywheel$emptyLayout == 0L) {
            flywheel$emptyLayout = flywheel$createLayout(List.of(), 0, "guest empty");
        }
        var bindings = drawLayoutKey(drawLayout);
        var key = new ArrayList<>(bindings);
        if (table) {
            key.add(flywheel$keyEntry(GuestBindless.SET, new VulkanShaderBindings.LayoutBinding(0,
                    VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VkCaps.BINDLESS_TABLE_CAPACITY, 0)));
        }
        for (var binding : storage) key.add(flywheel$keyEntry(GuestBindless.STORAGE_SET, binding));
        return flywheel$guestDrawLayouts.computeIfAbsent(List.copyOf(key), guestKey -> {
            // Mirrors Iris's draw layout. 26.4: Iris allocates draw sets from Minecraft's pool instead of pushing.
            #if MC >= 26.4
            long copy = flywheel$createLayout(bindings, 0, "guest draw");
            #else
            long copy = flywheel$createLayout(bindings, bindings.isEmpty() ? 0
                    : KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR, "guest draw");
            #endif
            flywheel$guestLayouts.put(copy, new GuestDrawLayout(guestKey, table, storageLayout));
            return copy;
        });
    }

    @Unique
    private static VulkanShaderBindings.LayoutBinding flywheel$keyEntry(int set,
                                                                       VulkanShaderBindings.LayoutBinding binding) {
        return new VulkanShaderBindings.LayoutBinding(-1 - (set << 16 | binding.binding()), binding.type(),
                binding.count(), binding.stages());
    }

    // Iris keys its pipeline libraries by these bindings: a copy, unknown to Iris, would read as none and share a
    // library built against another pipeline layout.
    @Inject(method = "drawLayoutKey", at = @At("HEAD"), cancellable = true)
    private void flywheel$guestDrawLayoutKey(long layout,
                                             CallbackInfoReturnable<List<VulkanShaderBindings.LayoutBinding>> cir) {
        var guest = flywheel$guestLayouts.get(layout);
        if (guest != null) cir.setReturnValue(guest.key());
    }

    @Unique
    private long flywheel$createLayout(List<VulkanShaderBindings.LayoutBinding> bindings, int flags, String what) {
        try (var stack = MemoryStack.stackPush()) {
            var layoutBindings = VkDescriptorSetLayoutBinding.calloc(bindings.size(), stack);
            for (int i = 0; i < bindings.size(); i++) {
                var binding = bindings.get(i);
                layoutBindings.get(i).binding(binding.binding()).descriptorType(binding.type())
                              .descriptorCount(binding.count()).stageFlags(binding.stages());
            }
            var handle = stack.mallocLong(1);
            VulkanChecks.check(VK10.vkCreateDescriptorSetLayout(device, VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType$Default().flags(flags).pBindings(layoutBindings), null, handle), "create " + what + " layout");
            return handle.get(0);
        }
    }

    @Inject(method = "pipelineSetLayouts", at = @At("RETURN"), cancellable = true)
    private void flywheel$guestSets(MemoryStack stack, long draw, CallbackInfoReturnable<LongBuffer> cir) {
        var guest = flywheel$guestLayouts.get(draw);
        if (guest == null) return;
        long table = guest.table() ? VkBindlessTable.existingSetLayout() : flywheel$emptyLayout;
        if (guest.table() && table == 0L) {
            throw new IllegalStateException("Guest texture table layout released before its pipeline");
        }
        cir.setReturnValue(guest.storage() == 0L ? stack.longs(setLayout, draw, table)
                : stack.longs(setLayout, draw, table, guest.storage()));
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void flywheel$closeGuestLayouts(CallbackInfo _) {
        flywheel$guestDrawLayouts.values().forEach(layout -> VK10.vkDestroyDescriptorSetLayout(device, layout, null));
        flywheel$storageLayouts.values().forEach(layout -> VK10.vkDestroyDescriptorSetLayout(device, layout, null));
        if (flywheel$emptyLayout != 0L) VK10.vkDestroyDescriptorSetLayout(device, flywheel$emptyLayout, null);
        flywheel$guestDrawLayouts.clear();
        flywheel$storageLayouts.clear();
        flywheel$guestLayouts.clear();
        flywheel$emptyLayout = 0L;
    }
}
