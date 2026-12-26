package dev.engine_room.flywheel.backend.vk.descriptor;

import dev.engine_room.flywheel.backend.BackendUnavailableException;
import dev.engine_room.flywheel.backend.compile.ProgramAvailability;
import dev.engine_room.flywheel.backend.vk.VkCaps;
import dev.engine_room.flywheel.backend.vk.VkContext;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.List;

public final class VkDescriptorLayout {
    public static final int TYPE_UNIFORM_BUFFER = VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
    public static final int TYPE_STORAGE_BUFFER = VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    public static final int TYPE_COMBINED_IMAGE_SAMPLER = VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    public static final int TYPE_STORAGE_IMAGE = VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
    public static final int TYPE_INPUT_ATTACHMENT = VK12.VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT;

    public static final int STAGE_VERTEX = VK12.VK_SHADER_STAGE_VERTEX_BIT;
    public static final int STAGE_FRAGMENT = VK12.VK_SHADER_STAGE_FRAGMENT_BIT;
    public static final int STAGE_COMPUTE = VK12.VK_SHADER_STAGE_COMPUTE_BIT;
    private static final long[] EMPTY = new long[0];
    // TODO: NV descriptor-buffer graphics/input sets MMU-fault (610.47/610.62/616.92); push pending driver evidence.
    private static final boolean DB_ROUTE_FAULTING_SETS = true;
    private final long setLayout;
    private final long pipelineLayout;
    private final boolean descriptorBuffer;
    private final boolean bindlessTextures;
    private final boolean pushFallbackAvailable;
    private final long[] bindingLayout;
    private final int pushConstantSize;
    private final int pushConstantStages;
    private long setSize;
    private long stagingPtr;
    private long[] bindingOffsets = EMPTY;
    private long[] stagedEpoch = EMPTY;
    private long[] stagedA = EMPTY;
    private long[] stagedB = EMPTY;
    private long[] stagedC = EMPTY;

    public VkDescriptorLayout(List<Binding> bindings, int pushConstantSize, int pushConstantStages) {
        this(bindings, pushConstantSize, pushConstantStages, false);
    }

    public VkDescriptorLayout(List<Binding> bindings, int pushConstantSize, int pushConstantStages,
                              boolean bindlessTextures) {
        this(bindings, pushConstantSize, pushConstantStages, bindlessTextures,
                ProgramAvailability.allows(ProgramAvailability.Feature.DESCRIPTOR_BUFFER));
    }

    public VkDescriptorLayout(List<Binding> bindings, int pushConstantSize, int pushConstantStages,
                              boolean bindlessTextures, boolean descriptorBufferAllowed) {
        this.bindlessTextures = bindlessTextures && VkCaps.BINDLESS_TEXTURES_NEGOTIATED;
        boolean descriptorBuffer = usesDescriptorBuffer(bindings, bindlessTextures, descriptorBufferAllowed);
        this.descriptorBuffer = descriptorBuffer;
        this.pushConstantSize = pushConstantSize;
        this.pushConstantStages = pushConstantStages;
        this.pushFallbackAvailable = bindings.size() <= VkCaps.MAX_PUSH_DESCRIPTORS;
        VkCaps.requireDescriptorLayout(bindings, pushConstantSize, pushConstantStages, descriptorBuffer);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer vkBindings = VkDescriptorSetLayoutBinding.calloc(bindings.size(),
                    stack);
            for (int i = 0; i < bindings.size(); i++) {
                Binding b = bindings.get(i);
                vkBindings.get(i)
                          .binding(b.binding())
                          .descriptorType(b.type())
                          .descriptorCount(1)
                          .stageFlags(b.stageFlags());
            }

            VkDescriptorSetLayoutCreateInfo layoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                                                                                        .sType$Default()
                                                                                        .flags(descriptorBuffer
                                                                                                ? EXTDescriptorBuffer.VK_DESCRIPTOR_SET_LAYOUT_CREATE_DESCRIPTOR_BUFFER_BIT_EXT
                                                                                                : KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
                                                                                        .pBindings(vkBindings);
            LongBuffer pSetLayout = stack.callocLong(1);
            VkCaps.checkPipelineResult(VK12.vkCreateDescriptorSetLayout(VkContext.vkDevice(), layoutInfo, null, pSetLayout),
                    "descriptor set layout");
            this.setLayout = pSetLayout.get(0);

            VkPipelineLayoutCreateInfo pipelineInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                                                                                .sType$Default()
                                                                                .pSetLayouts(this.bindlessTextures
                                                                                        ? stack.longs(this.setLayout,
                                                                                        VkBindlessTable.setLayoutHandle())
                                                                                        : stack.longs(this.setLayout));
            if (pushConstantSize > 0) {
                VkPushConstantRange.Buffer pcRange = VkPushConstantRange.calloc(1, stack)
                                                                        .stageFlags(pushConstantStages)
                                                                        .offset(0)
                                                                        .size(pushConstantSize);
                pipelineInfo.pPushConstantRanges(pcRange);
            }
            LongBuffer pPipelineLayout = stack.callocLong(1);
            try {
                VkCaps.checkPipelineResult(VK12.vkCreatePipelineLayout(VkContext.vkDevice(), pipelineInfo, null, pPipelineLayout),
                        "pipeline layout");
            } catch (BackendUnavailableException e) {
                VK12.vkDestroyDescriptorSetLayout(VkContext.vkDevice(), setLayout, null);
                throw e;
            }
            this.pipelineLayout = pPipelineLayout.get(0);

            int maxBinding = 0;
            for (Binding b : bindings) {
                maxBinding = Math.max(maxBinding, b.binding());
            }
            this.bindingLayout = new long[maxBinding + 1];
            Arrays.fill(bindingLayout, -1L);
            for (Binding b : bindings) {
                bindingLayout[b.binding()] = ((long) b.type() << 32) | Integer.toUnsignedLong(b.stageFlags());
            }
            this.stagedEpoch = new long[maxBinding + 1];
            Arrays.fill(stagedEpoch, Long.MIN_VALUE);
            this.stagedA = new long[maxBinding + 1];
            this.stagedB = new long[maxBinding + 1];
            this.stagedC = new long[maxBinding + 1];

            if (descriptorBuffer) {
                LongBuffer pValue = stack.callocLong(1);
                EXTDescriptorBuffer.vkGetDescriptorSetLayoutSizeEXT(VkContext.vkDevice(), setLayout, pValue);
                this.setSize = pValue.get(0);

                this.bindingOffsets = new long[maxBinding + 1];
                Arrays.fill(bindingOffsets, -1L);
                for (Binding b : bindings) {
                    EXTDescriptorBuffer.vkGetDescriptorSetLayoutBindingOffsetEXT(VkContext.vkDevice(), setLayout,
                            b.binding(), pValue);
                    bindingOffsets[b.binding()] = pValue.get(0);
                }
                this.stagingPtr = MemoryUtil.nmemCalloc(1, setSize);
            }
        } catch (BackendUnavailableException e) {
            if (descriptorBuffer && pushFallbackAvailable) {
                throw new ProgramAvailability.Failure(ProgramAvailability.Feature.DESCRIPTOR_BUFFER, e);
            }
            throw e;
        }
    }

    private static boolean usesDescriptorBuffer(List<Binding> bindings, boolean bindlessTextures, boolean allowed) {
        return allowed && VkCaps.DESCRIPTOR_BUFFER_NEGOTIATED
                && !(bindlessTextures && VkCaps.BINDLESS_TEXTURES_NEGOTIATED)
                && !(DB_ROUTE_FAULTING_SETS && hasFaultingDbBindings(bindings));
    }

    /**
     * The first device limit a layout of these bindings exceeds, or null.
     */
    public static @Nullable String limit(List<Binding> bindings, int pushConstantSize, int pushConstantStages,
                                         boolean bindlessTextures) {
        boolean descriptorBuffer = usesDescriptorBuffer(bindings, bindlessTextures,
                ProgramAvailability.allows(ProgramAvailability.Feature.DESCRIPTOR_BUFFER));
        return VkCaps.pipelineLayoutLimit(bindings, descriptorBuffer ? 0 : bindings.size(), pushConstantSize,
                pushConstantStages);
    }

    private static boolean hasFaultingDbBindings(List<Binding> bindings) {
        for (Binding b : bindings) {
            if (b.type() == TYPE_INPUT_ATTACHMENT
                    || b.type() == TYPE_COMBINED_IMAGE_SAMPLER && (b.stageFlags() & ~STAGE_COMPUTE) != 0) {
                return true;
            }
        }
        return false;
    }

    public boolean usesDescriptorBuffer() {
        return descriptorBuffer;
    }

    public boolean bindlessTextures() {
        return bindlessTextures;
    }

    public boolean declares(int binding) {
        return binding < bindingLayout.length && bindingLayout[binding] != -1L;
    }

    // Bindless pipelines all share set 1. Set 0 has one descriptor per binding and no immutable samplers.
    boolean compatibleBindless(VkDescriptorLayout other) {
        return bindlessTextures && other.bindlessTextures && (this == other
                || pushConstantSize == other.pushConstantSize && pushConstantStages == other.pushConstantStages
                && Arrays.equals(bindingLayout, other.bindingLayout));
    }

    public boolean pushFallbackAvailable() {
        return pushFallbackAvailable;
    }

    public long setLayout() {
        return setLayout;
    }

    public long pipelineLayout() {
        return pipelineLayout;
    }

    long setSize() {
        return setSize;
    }

    long stagingPtr() {
        return stagingPtr;
    }

    // Handle reuse => epoch invalidates staged descriptors.

    void stageBuffer(long epoch, int binding, int type, long vkBuffer, long offset, long range) {
        if (stagedEpoch[binding] == epoch && stagedA[binding] == vkBuffer && stagedB[binding] == offset
                && stagedC[binding] == range) {
            return;
        }
        VkDescriptorHeap.writeBufferDescriptor(type, vkBuffer, offset, range, stagingPtr + offsetOrThrow(binding));
        stagedEpoch[binding] = epoch;
        stagedA[binding] = vkBuffer;
        stagedB[binding] = offset;
        stagedC[binding] = range;
    }

    boolean pushStale(long token, int binding, long a, long b, long c) {
        if (binding >= bindingLayout.length || bindingLayout[binding] == -1L) {
            throw new IllegalStateException("Pushed binding " + binding + " is not declared by this layout");
        }
        if (stagedEpoch[binding] == token && stagedA[binding] == a && stagedB[binding] == b && stagedC[binding] == c) {
            return false;
        }
        stagedEpoch[binding] = token;
        stagedA[binding] = a;
        stagedB[binding] = b;
        stagedC[binding] = c;
        return true;
    }

    void stageImage(long epoch, int binding, int type, long view, long sampler) {
        if (stagedEpoch[binding] == epoch && stagedA[binding] == view && stagedB[binding] == sampler) {
            return;
        }
        VkDescriptorHeap.writeImageDescriptor(type, view, sampler, stagingPtr + offsetOrThrow(binding));
        stagedEpoch[binding] = epoch;
        stagedA[binding] = view;
        stagedB[binding] = sampler;
        stagedC[binding] = 0L;
    }

    private long offsetOrThrow(int binding) {
        long offset = bindingOffsets[binding];
        if (offset < 0) {
            throw new IllegalStateException(
                    "Staged descriptor binding " + binding + " is not declared by this pipeline's layout");
        }
        return offset;
    }

    public void delete() {
        if (stagingPtr != 0L) {
            MemoryUtil.nmemFree(stagingPtr);
            stagingPtr = 0L;
        }
        long pl = pipelineLayout;
        long sl = setLayout;
        VkContext.deferDestroy(() -> {
            VK12.vkDestroyPipelineLayout(VkContext.vkDevice(), pl, null);
            VK12.vkDestroyDescriptorSetLayout(VkContext.vkDevice(), sl, null);
        });
    }

    public record Binding(int binding, int type, int stageFlags) {
    }
}
