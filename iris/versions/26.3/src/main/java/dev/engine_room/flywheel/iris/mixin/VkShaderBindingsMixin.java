package dev.engine_room.flywheel.iris.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import dev.engine_room.flywheel.backend.vk.descriptor.VkBindlessTable;
import dev.engine_room.flywheel.iris.compile.GuestBindless;
import net.irisshaders.iris.pipeline.transform.PatchedShader;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import net.irisshaders.iris.vulkan.VulkanPackResources;
import net.irisshaders.iris.vulkan.VulkanShaderBindings;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Comparator;
import java.util.List;

/**
 * Carries the shader's guest sets into the pipeline layouts Iris creates from its draw layout, including
 * asynchronous pipeline and library creation, and binds them after Iris's sets in set order: a later bind of a lower
 * set from another program's layout would disturb the higher ones.
 */
@Mixin(VulkanShaderBindings.class)
abstract class VkShaderBindingsMixin {
    @Shadow
    @Final
    private VulkanPackResources pack;
    @Unique
    private boolean flywheel$table;
    // 26.4: the engine storage blocks at GuestBindless.STORAGE_SET.
    @Unique
    private List<ShaderResourceLayout.Descriptor> flywheel$storage;

    // Iris's constructor does not run this mixin's field initializers.
    @ModifyExpressionValue(method = "<init>", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/vulkan/VulkanSamplerHeap;drawLayout(Ljava/util/List;)J"))
    private long flywheel$guestDrawLayout(long drawLayout, @Local(argsOnly = true) PatchedShader shader) {
        flywheel$table = GuestBindless.declaresTable(shader.layout());
        flywheel$storage = shader.layout().descriptors().stream()
                                 .filter(descriptor -> descriptor.set() == GuestBindless.STORAGE_SET).toList();
        if (!flywheel$table && flywheel$storage.isEmpty()) return drawLayout;
        return pack.getSamplerHeap().flywheel$guestDrawLayout(drawLayout, flywheel$table, flywheel$storage.stream()
                .map(descriptor -> new VulkanShaderBindings.LayoutBinding(descriptor.binding(),
                        VulkanShaderBindings.descriptorType(descriptor), descriptor.count(),
                        VulkanShaderBindings.stageFlags(descriptor)))
                .sorted(Comparator.comparingInt(VulkanShaderBindings.LayoutBinding::binding)).toList());
    }

    @Inject(method = "bind", at = @At("RETURN"))
    private void flywheel$bindGuestSets(VkCommandBuffer command, long layout, int bindPoint, DrawUniforms uniforms,
                                        CallbackInfo _) {
        if (flywheel$table) VkBindlessTable.bind(command, layout, GuestBindless.SET);
        if (flywheel$storage.isEmpty()) return;
        try (var stack = MemoryStack.stackPush()) {
            var writes = VkWriteDescriptorSet.calloc(flywheel$storage.size(), stack);
            for (int i = 0; i < flywheel$storage.size(); i++) {
                var descriptor = flywheel$storage.get(i);
                var slices = uniforms.uniformBuffers().get(descriptor.name());
                var info = VkDescriptorBufferInfo.calloc(slices.size(), stack);
                for (int j = 0; j < slices.size(); j++) {
                    var slice = slices.get(j);
                    info.get(j).buffer(((VulkanGpuBuffer) slice.buffer()).vkBuffer()).offset(slice.offset())
                        .range(slice.length());
                }
                writes.get(i).sType$Default().dstBinding(descriptor.binding())
                      .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(slices.size())
                      .pBufferInfo(info);
            }
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command, bindPoint, layout, GuestBindless.STORAGE_SET, writes);
        }
    }
}
