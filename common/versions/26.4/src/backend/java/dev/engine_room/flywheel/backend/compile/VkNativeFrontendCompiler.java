package dev.engine_room.flywheel.backend.compile;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.StencilTest;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import com.mojang.renderpearl.frontend.FrontendRenderPipeline;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import dev.engine_room.flywheel.backend.vk.VkPipelineCaches;
import dev.engine_room.flywheel.backend.vk.descriptor.VkDescriptorLayout;
import dev.engine_room.flywheel.backend.vk.shader.VkGraphicsPipeline;
import dev.engine_room.flywheel.backend.vk.shader.VkShaderCompiler;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntLists;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Publishes Vulkan pipelines through the native frontend for one render-pass subpass while retaining engine
 * storage/input descriptors. Native uniforms form set 0, allocated and written by the frontend pass; engine
 * descriptors form the push-descriptor set {@link VkNativePipelineCompiler#ENGINE_SET}, which the owner pushes after
 * binding. Returned pipelines own their GPU handles through Renderpearl's deferred destruction; engine set layouts are
 * shared per binding list until {@link #reset}. The compiler owns only CPU compilation state; owners close pipelines
 * and join compilation jobs before closing it.
 */
public final class VkNativeFrontendCompiler implements AutoCloseable {
    private static final Map<List<VkDescriptorLayout.Binding>, Long> ENGINE_SET_LAYOUTS = new ConcurrentHashMap<>();
    private final VkNativePipelineCompiler stages = new VkNativePipelineCompiler();

    /**
     * {@code subpass}: the color formats, depth format and render-pass compatibility the pipeline is built for;
     * {@code base}'s color target states fill its color attachments in order.
     */
    public CompiledPipeline compile(RenderPipeline base, ShaderSource source,
                                    Map<String, VkNativePipelineCompiler.EngineBinding> engineBindings,
                                    RenderPassLayout.Subpass subpass) {
        var device = VkContext.vkDevice();
        long setLayout = 0;
        long pipelineLayout = 0;
        long pipeline = 0;
        LongArrayList modules = new LongArrayList();
        try (var compiled = stages.compile(base, source, engineBindings);
             MemoryStack stack = MemoryStack.stackPush()) {
            // The native VulkanRenderPass pushes VK_SHADER_STAGE_ALL; retain its full payload contract.
            int pushStages = compiled.pushConstantSize() == 0 ? 0 : VK12.VK_SHADER_STAGE_ALL;
            var engineSet = compiled.engineDescriptorBindings();
            var allBindings = new ArrayList<>(compiled.descriptorBindings());
            allBindings.addAll(engineSet);
            VkCaps.requirePipelineLayout(allBindings, engineSet.size(), compiled.pushConstantSize(), pushStages);
            var pointer = stack.callocLong(1);
            setLayout = setLayout(stack, compiled.descriptorBindings(), 0, pointer);
            var setLayouts = engineSet.isEmpty() ? stack.longs(setLayout)
                    : stack.longs(setLayout, ENGINE_SET_LAYOUTS.computeIfAbsent(engineSet, key -> {
                        try (MemoryStack inner = MemoryStack.stackPush()) {
                            return setLayout(inner, key,
                                    KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR,
                                    inner.callocLong(1));
                        }
                    }));
            var layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(setLayouts);
            if (pushStages != 0) {
                layoutInfo.pPushConstantRanges(VkPushConstantRange.calloc(1, stack).stageFlags(pushStages).offset(0)
                                                                  .size(compiled.pushConstantSize()));
            }
            VkCaps.checkPipelineResult(VK12.vkCreatePipelineLayout(device, layoutInfo, null, pointer),
                    "native producer pipeline layout");
            pipelineLayout = pointer.get(0);
            var shaderStages = VkPipelineShaderStageCreateInfo.calloc(compiled.shaders().size(), stack);
            int shaderIndex = 0;
            for (var shader : compiled.shaders().entrySet()) {
                var moduleInfo = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(shader.getValue().spv());
                VkCaps.checkPipelineResult(VK12.vkCreateShaderModule(device, moduleInfo, null, pointer),
                        "native producer shader module");
                long module = pointer.get(0);
                modules.add(module);
                VkShaderCompiler.nameModule(module,
                        base.getLocation() + "/" + shader.getKey().name().toLowerCase(Locale.ROOT));
                shaderStages.get(shaderIndex++).sType$Default().stage(VulkanConst.toVk(shader.getKey()))
                            .module(module).pName(stack.UTF8("main"));
            }
            var vertexBindings = VkVertexInputBindingDescription.calloc(compiled.vertexBuffers().size(), stack);
            var divisors = VkVertexInputBindingDivisorDescriptionEXT.calloc(compiled.vertexBuffers().size(), stack);
            var vertexSlots = new IntArrayList(compiled.vertexBuffers().size());
            int divisorCount = 0;
            for (int i = 0; i < vertexBindings.capacity(); i++) {
                var vertex = compiled.vertexBuffers().get(i);
                vertexSlots.add(vertex.bufferSlot());
                vertexBindings.get(i).binding(vertex.bufferSlot()).stride(vertex.stride())
                              .inputRate(vertex.stepRate() > 0 ? VK12.VK_VERTEX_INPUT_RATE_INSTANCE
                                      : VK12.VK_VERTEX_INPUT_RATE_VERTEX);
                if (vertex.stepRate() > 0) {
                    divisors.get(divisorCount++).binding(vertex.bufferSlot()).divisor(vertex.stepRate());
                }
            }
            divisors.limit(divisorCount);
            var attributes = VkVertexInputAttributeDescription.calloc(compiled.attributes().size(), stack);
            for (int i = 0; i < attributes.capacity(); i++) {
                var attribute = compiled.attributes().get(i);
                attributes.get(i).location(attribute.location()).binding(attribute.bufferSlot())
                          .offset(attribute.offset())
                          .format(VulkanConst.toVk(attribute.format()));
            }
            var vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default()
                    .pVertexBindingDescriptions(vertexBindings).pVertexAttributeDescriptions(attributes);
            if (divisorCount != 0) vertexInput.pNext(VkPipelineVertexInputDivisorStateCreateInfoEXT.calloc(stack)
                    .sType$Default().pVertexBindingDivisors(divisors).address());
            VkCaps.requireVertexInput(vertexInput);
            var assembly = VkPipelineInputAssemblyStateCreateInfo.calloc(stack).sType$Default()
                    .topology(VulkanConst.toVk(base.getPrimitiveTopology()));
            var raster = VkPipelineRasterizationStateCreateInfo.calloc(stack).sType$Default()
                    .polygonMode(VulkanConst.toVk(base.getPolygonMode()))
                    .cullMode(base.isCull() ? VK12.VK_CULL_MODE_BACK_BIT : 0)
                    .frontFace(VK12.VK_FRONT_FACE_CLOCKWISE).lineWidth(1.0f);
            var depth = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default();
            var nativeDepth = base.getDepthStencilState();
            if (nativeDepth != null) {
                raster.depthBiasEnable(nativeDepth.depthBiasConstant() != 0 || nativeDepth.depthBiasScaleFactor() != 0)
                      .depthBiasConstantFactor(nativeDepth.depthBiasConstant())
                      .depthBiasSlopeFactor(nativeDepth.depthBiasScaleFactor());
                depth.depthTestEnable(true).depthWriteEnable(nativeDepth.writeDepth())
                     .depthCompareOp(VulkanConst.toVk(nativeDepth.depthTest()));
                StencilTest stencil = nativeDepth.stencilTest();
                if (stencil != null) {
                    depth.stencilTestEnable(true);
                    stencilFace(stencil.front(), depth.front());
                    stencilFace(stencil.back(), depth.back());
                }
            }
            var layout = subpass.renderPassLayout();
            List<@Nullable ColorTargetState> states = base.getColorTargetStates();
            int colorCount = subpass.colorAttachments().size();
            int[] formats = new int[colorCount];
            VkGraphicsPipeline.Blend[] blends = new VkGraphicsPipeline.Blend[colorCount];
            for (int i = 0; i < colorCount; i++) {
                int attachment = subpass.colorAttachments().getByte(i);
                formats[i] = attachment < 0 ? VK12.VK_FORMAT_UNDEFINED
                        : VulkanConst.toVk(layout.attachmentFormats().get(attachment));
                // Vanilla's rule: color attachments past the pipeline's states are not written.
                blends[i] = blend(i < states.size() ? states.get(i) : null);
            }
            int depthFormat = subpass.depthStencilAttachment() < 0 ? VK12.VK_FORMAT_UNDEFINED
                    : VulkanConst.toVk(layout.attachmentFormats().get(subpass.depthStencilAttachment()));
            VkGraphicsPipeline.requireAttachments(formats, blends, depthFormat);
            var create = VkGraphicsPipelineCreateInfo.calloc(1, stack);
            create.get(0).sType$Default().pStages(shaderStages).pVertexInputState(vertexInput)
                  .pInputAssemblyState(assembly)
                  .pRasterizationState(raster).pDepthStencilState(depth)
                  .pColorBlendState(VkGraphicsPipeline.colorBlendState(stack, blends))
                  .pViewportState(VkGraphicsPipeline.viewportState(stack))
                  .pMultisampleState(VkGraphicsPipeline.multisampleState(stack))
                  .pDynamicState(VkGraphicsPipeline.dynamicState(stack)).layout(pipelineLayout)
                  .renderPass(VkContext.vkRenderPass(layout)).subpass(subpass.index());
            pointer.put(0, 0);
            int result = VK12.vkCreateGraphicsPipelines(device, VkPipelineCaches.handle(), create, null, pointer);
            pipeline = pointer.get(0);
            VkCaps.checkPipelineResult(result, "native Vulkan producer pipeline " + base.getLocation());
            VkShaderCompiler.namePipeline(pipeline, base.getLocation().toString());
            var backend = new VulkanRenderPipeline(VkContext.device(), pipeline, pipelineLayout, setLayout, modules,
                    compiled.nativeUniforms());
            var frontend = new FrontendRenderPipeline(base.getLocation().toString(), backend,
                    IntLists.unmodifiable(vertexSlots), compiled.nativeUniformIndices(), compiled.nativeUniforms(),
                    states, nativeDepth != null, compiled.pushConstantSize(), subpass);
            return new CompiledPipeline(frontend, backend, pipelineLayout, compiled.engineResources());
        } catch (RuntimeException | Error failure) {
            if (pipeline != 0) VK12.vkDestroyPipeline(device, pipeline, null);
            for (long module : modules) VK12.vkDestroyShaderModule(device, module, null);
            if (pipelineLayout != 0) VK12.vkDestroyPipelineLayout(device, pipelineLayout, null);
            if (setLayout != 0) VK12.vkDestroyDescriptorSetLayout(device, setLayout, null);
            throw failure;
        }
    }

    private static long setLayout(MemoryStack stack, List<VkDescriptorLayout.Binding> bindings, int flags,
                                  LongBuffer pointer) {
        var vkBindings = VkDescriptorSetLayoutBinding.calloc(bindings.size(), stack);
        for (int i = 0; i < bindings.size(); i++) {
            var binding = bindings.get(i);
            vkBindings.get(i).binding(binding.binding()).descriptorType(binding.type()).descriptorCount(1)
                      .stageFlags(binding.stageFlags());
        }
        var info = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().flags(flags).pBindings(vkBindings);
        VkCaps.checkPipelineResult(VK12.vkCreateDescriptorSetLayout(VkContext.vkDevice(), info, null, pointer),
                "native producer descriptor set layout");
        return pointer.get(0);
    }

    /**
     * Render thread, after every pipeline using a shared engine set layout is closed.
     */
    static void reset() {
        for (long layout : ENGINE_SET_LAYOUTS.values()) {
            VkContext.deferDestroy(() -> VK12.vkDestroyDescriptorSetLayout(VkContext.vkDevice(), layout, null));
        }
        ENGINE_SET_LAYOUTS.clear();
    }

    private static void stencilFace(StencilTest.PerFace face, VkStencilOpState target) {
        target.failOp(VulkanConst.toVk(face.fail())).passOp(VulkanConst.toVk(face.pass()))
              .depthFailOp(VulkanConst.toVk(face.depthFail())).compareOp(VulkanConst.toVk(face.compare()))
              .compareMask(face.compareMask()).writeMask(face.writeMask()).reference(face.reference());
    }

    private static VkGraphicsPipeline.Blend blend(@Nullable ColorTargetState color) {
        if (color == null) return VkGraphicsPipeline.noColorWrite();
        int mask = VulkanConst.toVk(color);
        if (color.blendFunction().isEmpty()) return new VkGraphicsPipeline.Blend(false, 0, 0, 0, 0, 0, 0, mask);
        var function = color.blendFunction().get();
        return new VkGraphicsPipeline.Blend(true, VulkanConst.toVk(function.color().sourceFactor()),
                VulkanConst.toVk(function.color().destFactor()), VulkanConst.toVk(function.color().op()),
                VulkanConst.toVk(function.alpha().sourceFactor()), VulkanConst.toVk(function.alpha().destFactor()),
                VulkanConst.toVk(function.alpha().op()), mask);
    }

    @Override
    public void close() {
        stages.close();
    }

    public record CompiledPipeline(FrontendRenderPipeline frontend, VulkanRenderPipeline backend, long pipelineLayout,
                                   List<VkNativePipelineCompiler.EngineResource> engineResources)
            implements AutoCloseable {
        @Override
        public void close() {
            frontend.close();
        }
    }
}
